import { APP_VERSION } from './config';
import { dbLoadState, dbSaveState, stashSharedFiles } from './idb';
import {
	importStorageSnapshot,
	setOnStorageChange,
	type StorageSnapshot,
} from './prefs';
import { runSwQueue, type SwQueueResult } from './queue';
import type { Entry } from './types';

export const SYNC_TAG = 'cu-upload';

export interface SwClient {
	visibilityState?: string;
	postMessage(message: unknown): void;
}

export interface ExtendableEventLike {
	waitUntil(p: Promise<unknown>): void;
}

export interface FetchEventLike extends ExtendableEventLike {
	request: Request;
	respondWith(r: Promise<Response> | Response): void;
}

export interface MessageEventLike extends ExtendableEventLike {
	data: unknown;
}

export interface SyncEventLike extends ExtendableEventLike {
	tag: string;
}

export interface SwGlobal {
	skipWaiting(): Promise<void>;
	clients: {
		claim(): Promise<void>;
		matchAll(options?: { type?: 'window'; includeUncontrolled?: boolean }): Promise<SwClient[]>;
	};
	addEventListener(type: 'install' | 'activate', listener: (e: ExtendableEventLike) => void): void;
	addEventListener(type: 'fetch', listener: (e: FetchEventLike) => void): void;
	addEventListener(type: 'message', listener: (e: MessageEventLike) => void): void;
	addEventListener(type: 'sync', listener: (e: SyncEventLike) => void): void;
}

export function initSw(
	sw: SwGlobal = self as unknown as SwGlobal,
	precache: string[] = typeof __PRECACHE__ !== 'undefined' ? __PRECACHE__ : [],
): void {
	const cacheName = `cu-${APP_VERSION}`;

	async function broadcast(msg: unknown): Promise<void> {
		const list = await sw.clients.matchAll({ type: 'window', includeUncontrolled: true });
		for (const c of list) c.postMessage(msg);
	}

	setOnStorageChange((snap) => {
		void dbSaveState(snap);
		void broadcast({ type: 'sw-storage', state: snap });
	});

	let runningPromise: Promise<SwQueueResult> | null = null;
	let yieldRequested = false;

	function ensureQueueRunning(initialState?: Partial<StorageSnapshot>): Promise<SwQueueResult> {
		if (initialState) {
			importStorageSnapshot(initialState);
			void dbSaveState(initialState);
		}
		if (!runningPromise) {
			runningPromise = (async () => {
				if (!initialState) {
					const storedState = await dbLoadState<StorageSnapshot>();
					if (storedState) importStorageSnapshot(storedState);
				}
				return runSwQueue(
					() => yieldRequested,
					(e: Entry) => {
						void broadcast({ type: 'sw-entry', entry: { ...e, file: null } });
					},
				);
			})().finally(() => {
				runningPromise = null;
				yieldRequested = false;
				void broadcast({ type: 'sw-idle' });
			});
		}
		return runningPromise;
	}

	sw.addEventListener('install', (e) => {
		e.waitUntil(
			caches
				.open(cacheName)
				.then((c) => c.addAll(precache))
				.then(() => sw.skipWaiting()),
		);
	});

	sw.addEventListener('activate', (e) => {
		e.waitUntil(
			caches
				.keys()
				.then((keys) => Promise.all(keys.filter((k) => k !== cacheName).map((k) => caches.delete(k))))
				.then(() => sw.clients.claim()),
		);
	});

	sw.addEventListener('fetch', (e) => {
		const req = e.request;
		const url = new URL(req.url);
		// Let the Android APK wrapper's WebViewClient intercept native shared content URIs directly.
		if (url.pathname.includes('/__android_shared__/')) return;
		if (req.method === 'POST' && url.origin === location.origin && url.pathname.endsWith('/share-target/')) {
			e.respondWith(
				(async () => {
					const fd = await req.formData();
					const files = fd.getAll('media').filter((f): f is File => typeof f !== 'string');
					if (files.length) await stashSharedFiles(files).catch(() => undefined);
					return new Response(null, { status: 303, headers: { Location: './' } });
				})(),
			);
			return;
		}
		if (req.method !== 'GET' || url.origin !== location.origin) return;
		if (req.mode === 'navigate') {
			e.respondWith(fetch(req).catch(() => caches.match('./') as Promise<Response>));
			return;
		}
		e.respondWith(
			caches.match(req).then(
				(hit) =>
					hit ||
					fetch(req).then((res) => {
						if (res.ok) {
							const copy = res.clone();
							void caches.open(cacheName).then((c) => c.put(req, copy));
						}
						return res;
					}),
			),
		);
	});

	sw.addEventListener('message', (e) => {
		const data = e.data as { type?: string; state?: StorageSnapshot } | null;
		if (!data || typeof data.type !== 'string') return;
		if (data.type === 'sw-state' && data.state) {
			importStorageSnapshot(data.state);
			e.waitUntil(dbSaveState(data.state));
			return;
		}
		if (data.type === 'sw-run') {
			yieldRequested = false;
			e.waitUntil(ensureQueueRunning(data.state).then(() => undefined));
			return;
		}
		if (data.type === 'sw-yield') {
			if (runningPromise) {
				yieldRequested = true;
				void broadcast({ type: 'sw-status', running: true });
			} else {
				void broadcast({ type: 'sw-idle' });
			}
		}
	});

	sw.addEventListener('sync', (e) => {
		if (e.tag !== SYNC_TAG) return;
		e.waitUntil(
			(async () => {
				if (!runningPromise) {
					const clients = await sw.clients.matchAll({ type: 'window', includeUncontrolled: true });
					if (clients.some((c) => c.visibilityState === 'visible')) return;
					yieldRequested = false;
				}
				const res = await ensureQueueRunning();
				if (res.haltedOnNetwork && res.hasPending) {
					throw new Error('Network unavailable during background sync');
				}
			})(),
		);
	});
}

if (typeof self !== 'undefined' && 'skipWaiting' in self) {
	initSw();
}
