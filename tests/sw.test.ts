import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('../src/idb', () => ({
	stashSharedFiles: vi.fn(async () => undefined),
}));

import { stashSharedFiles } from '../src/idb';
import { initSw, type ExtendableEventLike, type FetchEventLike, type SwGlobal } from '../src/sw';

function createMockSw() {
	const listeners = new Map<string, (e: unknown) => void>();
	const sw: SwGlobal = {
		skipWaiting: vi.fn(async () => undefined),
		clients: {
			claim: vi.fn(async () => undefined),
		},
		addEventListener: ((type: string, listener: (e: unknown) => void) => {
			listeners.set(type, listener);
		}) as SwGlobal['addEventListener'],
	};
	return {
		sw,
		dispatchLifecycle(type: 'install' | 'activate'): Promise<unknown>[] {
			const waits: Promise<unknown>[] = [];
			const ev: ExtendableEventLike = { waitUntil: (p) => waits.push(p) };
			listeners.get(type)?.(ev);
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
	vi.stubGlobal('location', { origin: 'https://vitaly-zdanevich.github.io' });
});

afterEach(() => {
	vi.unstubAllGlobals();
});

describe('Service Worker offline cache and share target', () => {
	it('precaches app assets on install and deletes old caches on activate', async () => {
		const addAll = vi.fn(async () => undefined);
		const del = vi.fn(async () => true);
		vi.stubGlobal('caches', {
			open: vi.fn(async () => ({ addAll })),
			keys: vi.fn(async () => ['cu-old', 'cu-dev']),
			delete: del,
		});

		const { sw, dispatchLifecycle } = createMockSw();
		initSw(sw, ['./', './index.html']);

		await Promise.all(dispatchLifecycle('install'));
		expect(addAll).toHaveBeenCalledWith(['./', './index.html']);
		expect(sw.skipWaiting).toHaveBeenCalled();

		await Promise.all(dispatchLifecycle('activate'));
		expect(del).toHaveBeenCalledWith('cu-old');
		expect(sw.clients.claim).toHaveBeenCalled();
	});

	it('stashes shared media files on POST /share-target/ and redirects to ./', async () => {
		const { sw, dispatchFetch } = createMockSw();
		initSw(sw, ['./']);

		const fd = new FormData();
		const photo = new File(['abc'], 'shared.jpg', { type: 'image/jpeg' });
		fd.append('media', photo);
		const req = new Request('https://vitaly-zdanevich.github.io/PWAWikimediaCommonsUploader/share-target/', {
			method: 'POST',
			body: fd,
		});

		const res = await dispatchFetch(req);
		expect(stashSharedFiles).toHaveBeenCalledWith([expect.any(File)]);
		expect(res?.status).toBe(303);
		expect(res?.headers.get('Location')).toBe('./');
	});

	it('does not intercept Android native shared content requests', () => {
		const { sw, dispatchFetch } = createMockSw();
		initSw(sw, ['./']);

		const req = new Request('https://vitaly-zdanevich.github.io/PWAWikimediaCommonsUploader/__android_shared__/tok1');
		expect(dispatchFetch(req)).toBeUndefined();
	});
});
