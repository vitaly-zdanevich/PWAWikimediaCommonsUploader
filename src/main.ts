import './style.css';
import { androidBridge, takeAndroidSharedFiles } from './android';
import { dbSaveState, takeSharedFiles } from './idb';
import { handleRedirect } from './oauth';
import {
	exportStorageSnapshot,
	importStorageSnapshot,
	setOnStorageChange,
	type StorageSnapshot,
} from './prefs';
import {
	addFiles,
	applySwEntry,
	entries,
	isRunning,
	pauseForSw,
	restoreFromDb,
	resume,
	setSwRunning,
	syncFromDb,
} from './queue';
import { SYNC_TAG } from './sw';
import type { Entry } from './types';
import { initUi, setStartupError } from './ui/app';

async function pickupShared(): Promise<void> {
	const [pwaFiles, androidFiles] = await Promise.all([takeSharedFiles(), takeAndroidSharedFiles()]);
	const files = pwaFiles.concat(androidFiles);
	if (files.length) addFiles(files);
}

let swReg: ServiceWorkerRegistration | null = null;

function postSw(msg: unknown): void {
	if ('serviceWorker' in navigator) {
		(navigator.serviceWorker.controller ?? swReg?.active)?.postMessage(msg);
	}
}

function handOffToSw(): void {
	// Inside the Android APK wrapper, the Foreground Service keeps the WebView alive directly.
	if (androidBridge() || !('serviceWorker' in navigator)) return;
	const hasPending = entries.some((e) => e.status === 'pending' || e.status === 'uploading');
	if (!hasPending) return;
	const state = exportStorageSnapshot();
	// Abort page fetch, persist edits, and wake the SW synchronously inside
	// visibilitychange/pagehide before the mobile OS freezes the tab.
	void pauseForSw();
	void dbSaveState(state);
	setSwRunning(true);
	const target = navigator.serviceWorker.controller ?? swReg?.active;
	target?.postMessage({ type: 'sw-run', state });
	const sync = (
		swReg as (ServiceWorkerRegistration & { sync?: { register(tag: string): Promise<void> } }) | null
	)?.sync;
	if (sync) void sync.register(SYNC_TAG).catch(() => undefined);
}

async function returnFromSw(): Promise<void> {
	if (androidBridge()) {
		resume();
		return;
	}
	await syncFromDb();
	if (!('serviceWorker' in navigator) || !navigator.serviceWorker.controller) {
		setSwRunning(false);
		resume();
		return;
	}
	postSw({ type: 'sw-yield' });
	setTimeout(() => {
		if (!document.hidden && !isRunning()) resume();
	}, 300);
}

// If input-focus zoom ever returns on iOS despite 16px fields, the fallback is
// setting maximum-scale=1 in the viewport meta for iOS only (it costs pinch zoom).
async function init(): Promise<void> {
	try {
		await handleRedirect();
	} catch (e) {
		setStartupError(e instanceof Error ? e.message : String(e));
	}
	const initialSnap = exportStorageSnapshot();
	void dbSaveState(initialSnap);
	setOnStorageChange((snap) => {
		void dbSaveState(snap);
		postSw({ type: 'sw-state', state: snap });
	});
	await restoreFromDb();
	await pickupShared();
	initUi();
	(window as Window & { __onAndroidShared?: () => void }).__onAndroidShared = () => {
		void pickupShared();
	};
	if ('serviceWorker' in navigator) {
		void navigator.serviceWorker.ready
			.then((r) => {
				swReg = r;
			})
			.catch(() => undefined);
		navigator.serviceWorker.addEventListener('message', (ev) => {
			const data = ev.data as {
				type?: string;
				entry?: Partial<Entry> & { id: string };
				state?: StorageSnapshot;
				running?: boolean;
			} | null;
			if (!data || typeof data.type !== 'string') return;
			if (data.type === 'sw-entry' && data.entry) {
				applySwEntry(data.entry);
			} else if (data.type === 'sw-storage' && data.state) {
				importStorageSnapshot(data.state);
			} else if (data.type === 'sw-status') {
				setSwRunning(Boolean(data.running));
			} else if (data.type === 'sw-idle') {
				setSwRunning(false);
				void syncFromDb().then(() => {
					if (!document.hidden) resume();
				});
			}
		});
	}
	// uploads interrupted by an app or device restart continue automatically
	if (document.hidden) {
		handOffToSw();
	} else if ('serviceWorker' in navigator && navigator.serviceWorker.controller) {
		void returnFromSw();
	} else {
		resume();
	}
	addEventListener('online', () => {
		if (document.hidden) handOffToSw();
		else resume();
	});
	document.addEventListener('visibilitychange', () => {
		if (document.hidden) {
			handOffToSw();
		} else {
			void returnFromSw();
			void pickupShared();
		}
	});
	addEventListener('pagehide', () => {
		handOffToSw();
	});
	// desktop convenience: Ctrl/Cmd+V with an image in the clipboard
	addEventListener('paste', (ev) => {
		const files = (ev as ClipboardEvent).clipboardData?.files;
		if (files?.length) addFiles(files);
	});
	if (navigator.storage?.persist) void navigator.storage.persist().catch(() => undefined);
	if (import.meta.env.PROD && 'serviceWorker' in navigator) {
		if (androidBridge()) {
			// The Android APK serves bundled local assets directly; remove any stale SW.
			void navigator.serviceWorker
				.getRegistrations()
				.then((regs) => Promise.all(regs.map((r) => r.unregister())))
				.catch(() => undefined);
		} else {
			// reload once when an update takes over, but never mid-work
			let hadController = Boolean(navigator.serviceWorker.controller);
			navigator.serviceWorker.addEventListener('controllerchange', () => {
				postSw({ type: 'sw-state', state: exportStorageSnapshot() });
				const busy = isRunning() || entries.some((e) => e.status !== 'done' && e.status !== 'error');
				if (hadController && !busy) location.reload();
				hadController = true;
			});
			navigator.serviceWorker.register(import.meta.env.BASE_URL + 'sw.js').catch(() => undefined);
		}
	}
}

void init();
