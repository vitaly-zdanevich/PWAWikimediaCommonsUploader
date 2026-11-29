import { ApiError, RateLimitError, filePageUrl } from './apierrors';
import { editPage, getCsrfToken, pageLastEdit, publishStash, titleExists, uploadChunk } from './api';
import { CHUNK_SIZE, CONVERSION_URL, PWA_CATEGORY, UPLOAD_COMMENT } from './config';
import { readJpegMeta } from './exif';
import { dbAll, dbDelete, dbPut } from './idb';
import { keepAwake } from './keepawake';
import { buildFinalName, normalizeJpegExtension, requiresConversion } from './naming';
import { ensureFresh, randomId } from './oauth';
import { getAccount, getPrefs, rememberCategories, rememberPrefix } from './prefs';
import type { Entry } from './types';
import { buildWikitext, dedupeCategories } from './wikitext';

export const entries: Entry[] = [];

let onUpdate: (e?: Entry) => void = () => {};
export function setOnUpdate(cb: (e?: Entry) => void): void {
	onUpdate = cb;
}

let seq = 0;
let running = false;
let swRunning = false;
let runPromise: Promise<void> | null = null;
let pageAbort: AbortController | null = null;

export function isRunning(): boolean {
	return running || swRunning;
}

export function setSwRunning(on: boolean): void {
	if (swRunning !== on) {
		swRunning = on;
		onUpdate();
	}
}

export function addFiles(files: ArrayLike<File>): void {
	for (let i = 0; i < files.length; i++) {
		const f = files[i];
		const entry: Entry = {
			id: `${Date.now().toString(36)}-${randomId(4)}`,
			seq: ++seq,
			file: f,
			origName: normalizeJpegExtension(f.name),
			size: f.size,
			lastModified: f.lastModified,
			customName: '',
			description: '',
			categories: [],
			license: '',
			username: '',
			prefix: '',
			globalCats: [],
			status: 'new',
			offset: 0,
			viaConversion: requiresConversion(f.name),
		};
		entries.push(entry);
		if (f.type === 'image/jpeg' || /\.jpe?g$/i.test(f.name)) {
			void readJpegMeta(f).then((meta) => {
				if (!meta) return;
				if (meta.gps) {
					entry.lat = meta.gps.lat;
					entry.lon = meta.gps.lon;
				}
				if (meta.model) entry.exifModel = meta.model;
				if (meta.takenAt) entry.exifTakenAt = meta.takenAt;
				if (meta.gps || meta.model || meta.takenAt) onUpdate();
			});
		}
	}
	onUpdate();
}

export function removeEntry(id: string): void {
	const i = entries.findIndex((e) => e.id === id);
	if (i < 0) return;
	entries.splice(i, 1);
	void dbDelete(id);
	onUpdate();
}

export function clearFinished(): void {
	for (const e of entries.filter((x) => x.status === 'done')) {
		void dbDelete(e.id);
	}
	const keep = entries.filter((x) => x.status !== 'done');
	entries.length = 0;
	entries.push(...keep);
	onUpdate();
}

export function doneEntries(): Entry[] {
	return entries.filter((e) => e.status === 'done');
}

export async function restoreFromDb(): Promise<void> {
	const stored = await dbAll();
	stored.sort((a, b) => a.seq - b.seq);
	for (const e of stored) {
		if (e.status === 'uploading') e.status = 'pending';
		e.viaConversion = e.viaConversion ?? e.viaLambda ?? requiresConversion(e.origName);
		delete e.viaLambda;
		e.seq = ++seq;
		entries.push(e);
	}
}

function persist(e: Entry): Promise<unknown> {
	// keep the blob only while it is still needed
	return dbPut(e.status === 'done' ? { ...e, file: null } : e);
}

/** Snapshots global settings into the selected entries and starts the queue. */
export function startUploads(username: string, prefix: string, globalCats: string[]): void {
	const defLicense = getPrefs().defaultLicense;
	for (const e of entries) {
		if (e.status !== 'new') continue;
		e.username = username;
		e.prefix = prefix;
		e.globalCats = dedupeCategories(globalCats);
		if (!e.license) e.license = defLicense;
		e.status = 'pending';
		e.error = undefined;
		e.errorLinks = undefined;
		void persist(e);
	}
	if (prefix.trim()) rememberPrefix(prefix);
	onUpdate();
	keepAwake(true); // still inside the tap gesture, so iOS allows it
	void run();
}

/** Retry honors the CURRENT form values (e.g. a corrected prefix), not the old snapshot. */
export function retryEntry(id: string, snap: { prefix: string; globalCats: string[] }): void {
	const e = entries.find((x) => x.id === id);
	if (!e || e.status !== 'error') return;
	e.prefix = snap.prefix;
	e.globalCats = dedupeCategories(snap.globalCats);
	e.finalName = undefined;
	e.status = 'pending';
	e.error = undefined;
	e.errorLinks = undefined;
	void persist(e);
	onUpdate(e);
	keepAwake(true);
	void run();
}

export function resume(): void {
	if (entries.some((e) => e.status === 'pending')) {
		keepAwake(true);
		void run();
	}
}

async function run(): Promise<void> {
	if (running || swRunning) return;
	running = true;
	const ctrl =
		typeof AbortController !== 'undefined' && typeof navigator !== 'undefined' && 'serviceWorker' in navigator
			? new AbortController()
			: null;
	pageAbort = ctrl;
	runPromise = (async () => {
		try {
			for (;;) {
				if (ctrl?.signal.aborted) break;
				const e = entries.find((x) => x.status === 'pending');
				if (!e) break;
				const halt = await processEntry(e, ctrl?.signal);
				if (halt) break; // offline/suspended: online + visibility events resume
			}
		} finally {
			running = false;
			pageAbort = null;
			runPromise = null;
			keepAwake(false);
			onUpdate();
		}
	})();
	return runPromise;
}

/** Aborts any in-flight page upload and flushes pending entries to IndexedDB before the SW takes over. */
export async function pauseForSw(): Promise<boolean> {
	const pending = entries.filter((e) => e.status === 'pending' || e.status === 'uploading');
	if (pageAbort) pageAbort.abort();
	// Queue IndexedDB writes synchronously before any await so edits on pending
	// entries flush ahead of the SW's dbAll(), and never overwrite SW progress later.
	const writes: Promise<unknown>[] = [];
	for (const e of pending) {
		if (e.status === 'uploading') e.status = 'pending';
		writes.push(persist(e));
	}
	if (runPromise) await runPromise;
	await Promise.all(writes);
	return pending.length > 0;
}

function patchInMemory(target: Entry, src: Partial<Entry>): void {
	if (src.status !== undefined) target.status = src.status;
	if (src.offset !== undefined) target.offset = src.offset;
	target.filekey = src.filekey;
	if (src.finalName !== undefined) target.finalName = src.finalName;
	target.error = src.error;
	target.errorLinks = src.errorLinks;
	target.progressText = src.progressText;
	if (src.pageUrl !== undefined) target.pageUrl = src.pageUrl;
	if (src.fileUrl !== undefined) target.fileUrl = src.fileUrl;
	if (src.status === 'done') target.file = null;
}

export function applySwEntry(patch: Partial<Entry> & { id: string }): void {
	const e = entries.find((x) => x.id === patch.id);
	if (!e) return;
	patchInMemory(e, patch);
	onUpdate(e);
}

export async function syncFromDb(): Promise<void> {
	const stored = await dbAll();
	let changed = false;
	for (const s of stored) {
		const e = entries.find((x) => x.id === s.id);
		if (!e) continue;
		if (!swRunning && s.status === 'uploading') s.status = 'pending';
		patchInMemory(e, s);
		changed = true;
	}
	if (changed) onUpdate();
}

export interface SwQueueResult {
	haltedOnNetwork: boolean;
	hasPending: boolean;
}

/** Runs pending uploads from IndexedDB inside the service worker. */
export async function runSwQueue(
	shouldYield: () => boolean,
	onEntry: (e: Entry) => void,
): Promise<SwQueueResult> {
	const stored = await dbAll();
	stored.sort((a, b) => a.seq - b.seq);
	for (const e of stored) {
		if (e.status === 'uploading') e.status = 'pending';
		e.viaConversion = e.viaConversion ?? e.viaLambda ?? requiresConversion(e.origName);
		delete e.viaLambda;
	}
	const notify = (e?: Entry) => {
		if (e) onEntry(e);
	};
	let haltedOnNetwork = false;
	for (;;) {
		if (shouldYield()) break;
		const e = stored.find((x) => x.status === 'pending');
		if (!e) break;
		const halt = await processEntry(e, undefined, shouldYield, notify);
		if (halt) {
			haltedOnNetwork = !shouldYield();
			break;
		}
	}
	return {
		haltedOnNetwork,
		hasPending: stored.some((x) => x.status === 'pending'),
	};
}

const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));
const rateLimitWaits = new Map<string, number>();

function fail(
	e: Entry,
	message: string,
	links?: Entry['errorLinks'],
	notify: (e?: Entry) => void = onUpdate,
): Promise<unknown> {
	e.status = 'error';
	e.error = message;
	e.errorLinks = links;
	rateLimitWaits.delete(e.id);
	const p = persist(e);
	notify(e);
	return p;
}

/** Returns true when the queue should halt and wait for network/visibility events. */
async function processEntry(
	e: Entry,
	signal?: AbortSignal,
	shouldYield?: () => boolean,
	notify: (e?: Entry) => void = onUpdate,
): Promise<boolean> {
	e.status = 'uploading';
	e.progressText = e.viaConversion ? 'converting…' : '0%';
	notify(e);
	try {
		if (e.viaConversion) {
			await conversionUpload(e, signal);
		} else {
			await commonsUpload(e, signal, shouldYield, notify);
		}
		e.status = 'done';
		e.progressText = undefined;
		rateLimitWaits.delete(e.id);
		await persist(e);
		rememberCategories([...e.globalCats, ...e.categories]);
		notify(e);
	} catch (err) {
		if (err instanceof SkipError) return false; // entry already marked failed with a rich message
		if (signal?.aborted) {
			// Page aborted to hand off to the SW: do NOT write back to IndexedDB here,
			// because a delayed wake-up could overwrite newer progress saved by the SW.
			if (e.status === 'uploading') e.status = 'pending';
			notify(e);
			return true;
		}
		if (err instanceof YieldError) {
			e.status = 'pending';
			await persist(e);
			notify(e);
			return true;
		}
		if (err instanceof TypeError && /load failed|failed to fetch|network/i.test(err.message)) {
			// connection lost or iOS suspended us mid-request: keep the entry
			// pending so it continues from the persisted offset on resume
			e.status = 'pending';
			e.progressText = 'waiting for network…';
			await persist(e);
			notify(e);
			return true;
		}
		if (err instanceof RateLimitError) {
			// quota window is long (380 upload hits / 72 min): wait, then the run loop retries
			const waits = (rateLimitWaits.get(e.id) ?? 0) + 1;
			rateLimitWaits.set(e.id, waits);
			if (waits <= 6) {
				const waitSec = Math.min(Math.max(err.retryAfterSec, 60), 600);
				e.status = 'pending';
				e.progressText = `rate-limited, retry in ~${Math.ceil(waitSec / 60)} min`;
				await persist(e);
				notify(e);
				await sleep(waitSec * 1000);
				return false;
			}
			await fail(
				e,
				'Wikimedia Commons rate limit reached (regular users: 380 upload requests per 72 minutes). Retry later.',
				undefined,
				notify,
			);
			return false;
		}
		if (err instanceof ApiError && ['stashfailed', 'invalidsessiondata', 'stasherror'].includes(err.code)) {
			// the stashed chunks are gone (e.g. expired after a long pause): restart this file
			e.offset = 0;
			e.filekey = undefined;
		}
		await fail(e, err instanceof Error ? err.message : String(err), undefined, notify);
	}
	return false;
}

function entryWikitext(e: Entry): string {
	return buildWikitext({
		description: e.description,
		dateIso: new Date(e.lastModified || Date.now()).toISOString().slice(0, 10),
		username: e.username,
		licenseId: e.license || getPrefs().defaultLicense,
		categories: [...e.globalCats, ...e.categories],
		pwaCategory: PWA_CATEGORY,
	});
}

async function commonsUpload(
	e: Entry,
	signal?: AbortSignal,
	shouldYield?: () => boolean,
	notify: (e?: Entry) => void = onUpdate,
): Promise<void> {
	e.finalName = buildFinalName(e.prefix, e.customName, e.origName);
	const stashed = e.filekey !== undefined && e.offset >= e.size;

	if (!stashed) {
		if (!e.file) throw new Error('The file data is no longer available; remove and select it again');
		if (!e.filekey && (await titleExists(e.finalName))) {
			await fail(
				e,
				'A file with this name already exists. Please rename your file and retry.',
				[{ text: e.finalName, href: filePageUrl(e.finalName) }],
				notify,
			);
			throw new SkipError();
		}
		await getCsrfToken(e.username);
		while (e.offset < e.size) {
			if (shouldYield?.() || signal?.aborted) throw new YieldError();
			const chunk = e.file.slice(e.offset, e.offset + CHUNK_SIZE);
			const up = await uploadChunk({
				username: e.username,
				fileName: e.finalName,
				fileSize: e.size,
				offset: e.offset,
				chunk,
				filekey: e.filekey,
				...(signal ? { signal } : {}),
			});
			if (up.filekey) e.filekey = up.filekey;
			if (up.result === 'Continue' && typeof up.offset === 'number') {
				e.offset = up.offset;
			} else if (up.result === 'Success' || up.result === 'Warning') {
				e.offset = e.size;
			} else {
				throw new Error(`Chunk upload returned "${up.result ?? 'nothing'}"`);
			}
			e.progressText = `${Math.floor((e.offset / e.size) * 100)}%`;
			await persist(e);
			notify(e);
		}
		if (!e.filekey) throw new Error('Upload finished without a file key');
	}

	if (shouldYield?.() || signal?.aborted) throw new YieldError();
	const res = await publishStash({
		username: e.username,
		filekey: e.filekey as string,
		fileName: e.finalName,
		text: entryWikitext(e),
		comment: UPLOAD_COMMENT,
		...(signal ? { signal } : {}),
	});
	if (!res.ok) {
		// keep filekey + offset: after a rename, retry republishes without re-uploading
		await fail(e, res.warning?.message ?? 'Upload warning', res.warning?.links, notify);
		throw new SkipError();
	}
	e.pageUrl = res.pageUrl;
	e.fileUrl = res.fileUrl;
	e.file = null;
}

/**
 * Pushes edited description/categories/license of an uploaded file back to its
 * Commons page. Refuses when someone else edited the page since — regenerating
 * the wikitext would silently erase their work.
 */
export async function updateOnCommons(id: string): Promise<void> {
	const e = entries.find((x) => x.id === id);
	if (!e || e.status !== 'done' || !e.finalName) throw new Error('This file is not uploaded yet');
	const title = 'File:' + e.finalName;
	const last = await pageLastEdit(title);
	if (!last) throw new Error('The file page was not found on Commons (renamed or deleted?)');
	if (last.user !== e.username) {
		throw new Error(
			`The page was edited on Commons by ${last.user} — update it there instead, to not overwrite their changes.`,
		);
	}
	await editPage({
		username: e.username,
		title,
		text: entryWikitext(e),
		summary: 'Update description/categories via [[Commons:Upload tools#Progressive Web Apps|PWA Uploader]]',
		baseTimestamp: last.timestamp,
	});
	await persist(e);
}

/** Thrown after fail() already recorded a detailed error, so processEntry keeps it. */
class SkipError extends Error {}

/** Thrown when the service worker or page yields between steps to hand off cleanly. */
class YieldError extends Error {}

async function conversionUpload(e: Entry, signal?: AbortSignal): Promise<void> {
	if (!e.file) throw new Error('The file data is no longer available; remove and select it again');
	const acc = getAccount(e.username);
	if (!acc) throw new Error(`Not signed in as ${e.username}`);
	const fresh = await ensureFresh(acc);
	e.finalName = buildFinalName(e.prefix, e.customName, e.origName);
	const fd = new FormData();
	// The converter authenticates before accepting a potentially large file, so
	// metadata must precede the final file field.
	fd.set('token', fresh.accessToken);
	fd.set('filename', e.finalName);
	fd.set('text', entryWikitext(e));
	fd.set('comment', UPLOAD_COMMENT);
	fd.set('file', e.file, e.origName);
	const init: RequestInit = { method: 'POST', body: fd };
	if (signal) init.signal = signal;
	const res = await fetch(CONVERSION_URL, init);
	const json = (await res.json().catch(() => ({}))) as {
		error?: string;
		pageUrl?: string;
		fileUrl?: string;
		fileName?: string;
	};
	if (res.status === 429) {
		const retryAfter = Number(res.headers.get('retry-after'));
		throw new RateLimitError(Number.isFinite(retryAfter) && retryAfter > 0 ? retryAfter : 300);
	}
	if (!res.ok || json.error) throw new Error(json.error || `Conversion endpoint failed (HTTP ${res.status})`);
	if (!json.fileName) throw new Error('Conversion endpoint did not return the uploaded filename');
	e.finalName = json.fileName;
	e.pageUrl = json.pageUrl;
	e.fileUrl = json.fileUrl;
	e.file = null;
}
