import type { Entry } from './types';

const DB_NAME = 'commons-uploader';
const STORE = 'queue';

let dbPromise: Promise<IDBDatabase> | null = null;

function openDb(): Promise<IDBDatabase> {
	if (!dbPromise) {
		dbPromise = new Promise((resolve, reject) => {
			const req = indexedDB.open(DB_NAME, 1);
			req.onupgradeneeded = () => req.result.createObjectStore(STORE, { keyPath: 'id' });
			req.onsuccess = () => resolve(req.result);
			req.onerror = () => reject(req.error);
		});
	}
	return dbPromise;
}

function tx<T>(mode: IDBTransactionMode, run: (store: IDBObjectStore) => IDBRequest<T>): Promise<T> {
	return openDb().then(
		(db) =>
			new Promise<T>((resolve, reject) => {
				const req = run(db.transaction(STORE, mode).objectStore(STORE));
				req.onsuccess = () => resolve(req.result);
				req.onerror = () => reject(req.error);
			}),
	);
}

export function dbPut(entry: Entry): Promise<unknown> {
	return tx('readwrite', (s) => s.put(entry)).catch(() => undefined);
}

export function dbDelete(id: string): Promise<unknown> {
	return tx('readwrite', (s) => s.delete(id)).catch(() => undefined);
}

export function dbAll(): Promise<Entry[]> {
	return tx('readonly', (s) => s.getAll() as IDBRequest<Entry[]>).catch(() => [] as Entry[]);
}

/** Files stashed by the service worker when other apps share to us (Android). */
export function stashSharedFiles(files: File[]): Promise<void> {
	return new Promise<void>((resolve, reject) => {
		const open = indexedDB.open('commons-uploader-shared', 1);
		open.onupgradeneeded = () => open.result.createObjectStore('files', { autoIncrement: true });
		open.onsuccess = () => {
			const db = open.result;
			const txn = db.transaction('files', 'readwrite');
			const store = txn.objectStore('files');
			for (const f of files) store.add(f);
			txn.oncomplete = () => {
				db.close();
				resolve();
			};
			txn.onerror = () => {
				db.close();
				reject(txn.error);
			};
		};
		open.onerror = () => reject(open.error);
	});
}

export function takeSharedFiles(): Promise<File[]> {
	return new Promise<File[]>((resolve, reject) => {
		const open = indexedDB.open('commons-uploader-shared', 1);
		open.onupgradeneeded = () => open.result.createObjectStore('files', { autoIncrement: true });
		open.onsuccess = () => {
			const db = open.result;
			const txn = db.transaction('files', 'readwrite');
			const store = txn.objectStore('files');
			const req = store.getAll();
			req.onsuccess = () => {
				store.clear();
				txn.oncomplete = () => {
					db.close();
					resolve((req.result as File[]) ?? []);
				};
			};
			txn.onerror = () => {
				db.close();
				reject(txn.error);
			};
		};
		open.onerror = () => reject(open.error);
	}).catch(() => [] as File[]);
}

const STATE_DB = 'commons-uploader-state';
const STATE_STORE = 'kv';

function openStateDb(): Promise<IDBDatabase> {
	return new Promise((resolve, reject) => {
		const req = indexedDB.open(STATE_DB, 1);
		req.onupgradeneeded = () => req.result.createObjectStore(STATE_STORE);
		req.onsuccess = () => resolve(req.result);
		req.onerror = () => reject(req.error);
	});
}

/** Mirrors OAuth accounts and prefs to IndexedDB so the service worker can upload while the page is suspended. */
export function dbSaveState<T>(state: T): Promise<void> {
	if (typeof indexedDB === 'undefined') return Promise.resolve();
	return openStateDb()
		.then(
			(db) =>
				new Promise<void>((resolve, reject) => {
					const txn = db.transaction(STATE_STORE, 'readwrite');
					txn.objectStore(STATE_STORE).put(state, 'state');
					txn.oncomplete = () => {
						db.close();
						resolve();
					};
					txn.onerror = () => {
						db.close();
						reject(txn.error);
					};
				}),
		)
		.catch(() => undefined);
}

export function dbLoadState<T>(): Promise<T | null> {
	if (typeof indexedDB === 'undefined') return Promise.resolve(null);
	return openStateDb()
		.then(
			(db) =>
				new Promise<T | null>((resolve, reject) => {
					const txn = db.transaction(STATE_STORE, 'readonly');
					const req = txn.objectStore(STATE_STORE).get('state');
					req.onsuccess = () => {
						db.close();
						resolve((req.result as T) ?? null);
					};
					req.onerror = () => {
						db.close();
						reject(req.error);
					};
				}),
		)
		.catch(() => null);
}
