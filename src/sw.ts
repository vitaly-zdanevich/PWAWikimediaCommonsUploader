import { APP_VERSION } from './config';
import { stashSharedFiles } from './idb';

export interface ExtendableEventLike {
	waitUntil(p: Promise<unknown>): void;
}

export interface FetchEventLike extends ExtendableEventLike {
	request: Request;
	respondWith(r: Promise<Response> | Response): void;
}

export interface SwGlobal {
	skipWaiting(): Promise<void>;
	clients: {
		claim(): Promise<void>;
	};
	addEventListener(type: 'install' | 'activate', listener: (e: ExtendableEventLike) => void): void;
	addEventListener(type: 'fetch', listener: (e: FetchEventLike) => void): void;
}

export function initSw(
	sw: SwGlobal = self as unknown as SwGlobal,
	precache: string[] = typeof __PRECACHE__ !== 'undefined' ? __PRECACHE__ : [],
): void {
	const cacheName = `cu-${APP_VERSION}`;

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
}

if (typeof self !== 'undefined' && 'skipWaiting' in self) {
	initSw();
}
