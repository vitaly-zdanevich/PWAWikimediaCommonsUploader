import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Entry } from '../src/types';

vi.mock('../src/idb', () => ({
	dbLoadState: vi.fn(async () => null),
	dbSaveState: vi.fn(async () => undefined),
	stashSharedFiles: vi.fn(async () => undefined),
}));
vi.mock('../src/queue', () => ({
	runSwQueue: vi.fn(async () => ({ haltedOnNetwork: false, hasPending: false })),
}));

import { dbLoadState, dbSaveState } from '../src/idb';
import { exportStorageSnapshot, getAccount, upsertAccount } from '../src/prefs';
import { runSwQueue } from '../src/queue';
import {
	SYNC_TAG,
	initSw,
	type ExtendableEventLike,
	type FetchEventLike,
	type MessageEventLike,
	type SwClient,
	type SwGlobal,
	type SyncEventLike,
} from '../src/sw';

function createMockSw(clientsList: SwClient[] = []) {
	const listeners = new Map<string, (e: unknown) => void>();
	const sw: SwGlobal = {
		skipWaiting: vi.fn(async () => undefined),
		clients: {
			claim: vi.fn(async () => undefined),
			matchAll: vi.fn(async () => clientsList),
		},
		addEventListener: ((type: string, listener: (e: unknown) => void) => {
			listeners.set(type, listener);
		}) as SwGlobal['addEventListener'],
	};
	return {
		sw,
		dispatchMessage(data: unknown): Promise<unknown>[] {
			const waits: Promise<unknown>[] = [];
			const ev: MessageEventLike = { data, waitUntil: (p) => waits.push(p) };
			listeners.get('message')?.(ev);
			return waits;
		},
		dispatchSync(tag = SYNC_TAG): Promise<unknown>[] {
			const waits: Promise<unknown>[] = [];
			const ev: SyncEventLike = { tag, waitUntil: (p) => waits.push(p) };
			listeners.get('sync')?.(ev);
			return waits;
		},
		dispatchInstall(): Promise<unknown>[] {
			const waits: Promise<unknown>[] = [];
			const ev: ExtendableEventLike = { waitUntil: (p) => waits.push(p) };
			listeners.get('install')?.(ev);
			return waits;
		},
		dispatchFetch(request: Request): Promise<Response> | Response | undefined {
			let resp: Promise<Response> | Response | undefined;
			const ev: FetchEventLike = {
				request,
				waitUntil: () => undefined,
				respondWith: (r) => {
					resp = r;
				},
			};
			listeners.get('fetch')?.(ev);
			return resp;
		},
	};
}

beforeEach(() => {
	vi.clearAllMocks();
	// Simulate service worker environment without localStorage
	vi.stubGlobal('localStorage', undefined);
});

afterEach(() => {
	vi.unstubAllGlobals();
});

describe('Service Worker background upload queue', () => {
	it('hydrates auth state on sw-run, broadcasts entry progress, and signals sw-idle when done', async () => {
		const posted: unknown[] = [];
		const client: SwClient = {
			visibilityState: 'hidden',
			postMessage: (msg) => posted.push(msg),
		};
		const { sw, dispatchMessage } = createMockSw([client]);
		initSw(sw, ['./']);

		vi.mocked(runSwQueue).mockImplementationOnce(async (_shouldYield, onEntry) => {
			expect(getAccount('Vitaly')?.accessToken).toBe('TOK-1');
			onEntry({
				id: 'e1',
				status: 'done',
				offset: 100,
				size: 100,
				file: new File(['x'], 'a.jpg'),
			} as unknown as Entry);
			return { haltedOnNetwork: false, hasPending: false };
		});

		const accountsJson = JSON.stringify({
			list: [{ username: 'Vitaly', accessToken: 'TOK-1', refreshToken: 'R1', expiresAt: 9999999999999 }],
			active: 'Vitaly',
		});
		const waits = dispatchMessage({
			type: 'sw-run',
			state: { prefs: null, accounts: accountsJson },
		});
		await Promise.all(waits);

		expect(dbSaveState).toHaveBeenCalled();
		expect(posted).toEqual([
			{ type: 'sw-entry', entry: expect.objectContaining({ id: 'e1', status: 'done', file: null }) },
			{ type: 'sw-idle' },
		]);
	});

	it('requests yield when sw-yield arrives mid-upload and replies sw-idle immediately when idle', async () => {
		const posted: unknown[] = [];
		const client: SwClient = {
			visibilityState: 'visible',
			postMessage: (msg) => posted.push(msg),
		};
		const { sw, dispatchMessage } = createMockSw([client]);
		initSw(sw, ['./']);

		// When idle, sw-yield immediately broadcasts sw-idle
		dispatchMessage({ type: 'sw-yield' });
		await vi.waitFor(() => expect(posted).toEqual([{ type: 'sw-idle' }]));
		posted.length = 0;

		let checkYield: (() => boolean) | undefined;
		let finishQueue!: () => void;
		vi.mocked(runSwQueue).mockImplementationOnce(
			(shouldYield) =>
				new Promise((resolve) => {
					checkYield = shouldYield;
					finishQueue = () => resolve({ haltedOnNetwork: false, hasPending: true });
				}),
		);

		const waits = dispatchMessage({ type: 'sw-run' });
		await vi.waitFor(() => expect(checkYield).toBeDefined());
		expect(checkYield?.()).toBe(false);

		dispatchMessage({ type: 'sw-yield' });
		expect(checkYield?.()).toBe(true);
		await vi.waitFor(() => expect(posted).toContainEqual({ type: 'sw-status', running: true }));

		finishQueue();
		await Promise.all(waits);
		expect(posted[posted.length - 1]).toEqual({ type: 'sw-idle' });
	});

	it('runs on Background Sync when hidden and rejects waitUntil on network drop so the browser retries', async () => {
		const client: SwClient = {
			visibilityState: 'hidden',
			postMessage: vi.fn(),
		};
		const { sw, dispatchSync } = createMockSw([client]);
		initSw(sw, ['./']);

		vi.mocked(dbLoadState).mockResolvedValueOnce({
			prefs: null,
			accounts: JSON.stringify({
				list: [{ username: 'U', accessToken: 'AT', refreshToken: 'RT', expiresAt: 9999999999999 }],
				active: 'U',
			}),
		});
		vi.mocked(runSwQueue).mockResolvedValueOnce({ haltedOnNetwork: true, hasPending: true });

		const waits = dispatchSync(SYNC_TAG);
		await expect(Promise.all(waits)).rejects.toThrow('Network unavailable during background sync');
		expect(getAccount('U')?.accessToken).toBe('AT');
	});

	it('skips Background Sync when a window client is already visible in the foreground', async () => {
		const client: SwClient = {
			visibilityState: 'visible',
			postMessage: vi.fn(),
		};
		const { sw, dispatchSync } = createMockSw([client]);
		initSw(sw, ['./']);

		const waits = dispatchSync(SYNC_TAG);
		await Promise.all(waits);
		expect(runSwQueue).not.toHaveBeenCalled();
	});

	it('broadcasts rotated OAuth tokens back to clients when refreshed in the service worker', async () => {
		const posted: unknown[] = [];
		const client: SwClient = {
			visibilityState: 'hidden',
			postMessage: (msg) => posted.push(msg),
		};
		const { sw } = createMockSw([client]);
		initSw(sw, ['./']);

		upsertAccount({
			username: 'Vitaly',
			accessToken: 'ROTATED',
			refreshToken: 'RT-NEW',
			expiresAt: 123456,
		});

		await vi.waitFor(() =>
			expect(posted).toContainEqual({
				type: 'sw-storage',
				state: exportStorageSnapshot(),
			}),
		);
		expect(dbSaveState).toHaveBeenCalledWith(exportStorageSnapshot());
	});
});
