import { fetchClosestCategories, formatDistance, type NearbyCategory } from '../geo';
import { buildFinalName, conversionOutputName, namifyBase, needsPrefix } from '../naming';
import { rerender } from './app';
import { getActiveAccount, getPrefs } from '../prefs';
import { NAMIFY_CATEGORY } from '../config';
import {
	addFiles,
	clearFinished,
	doneEntries,
	entries,
	isRunning,
	removeEntry,
	retryEntry,
	startUploads,
	updateOnCommons,
} from '../queue';
import type { Entry } from '../types';
import { LICENSES } from '../wikitext';
import { createCatInput, type CatInput } from './catinput';
import { clear, el } from './dom';
import { openNearby } from './nearby';

let prefix = '';
let globalCats: string[] = [];

// categories near the first new photo's EXIF position, proposed as one-tap chips
let exifSuggestions: NearbyCategory[] = [];
let exifSuggKey = '';
let suggRow: HTMLElement | null = null;
let catInputRef: { refresh(): void } | null = null;

function firstNewPhoto(): Entry | undefined {
	return entries.find((e) => e.status === 'new');
}

function addGlobalCat(c: string): void {
	if (!globalCats.some((x) => x.toLowerCase() === c.toLowerCase())) globalCats = [...globalCats, c];
	catInputRef?.refresh();
}

function renderSuggRow(): void {
	if (!suggRow) return;
	clear(suggRow);
	const items = exifSuggestions
		.filter((s) => !globalCats.some((c) => c.toLowerCase() === s.category.toLowerCase()))
		.slice(0, 6);
	suggRow.hidden = items.length === 0;
	if (!items.length) return;
	suggRow.append(el('span', { class: 'muted' }, 'Closest to photo: '));
	for (const s of items) {
		suggRow.append(
			el('button', { type: 'button', class: 'sugg', title: formatDistance(s.distanceM), onclick: () => {
				addGlobalCat(s.category);
				renderSuggRow();
			} }, s.category),
		);
	}
}

async function refreshExifSuggestions(): Promise<void> {
	const e = firstNewPhoto();
	if (!e || e.lat === undefined || e.lon === undefined) {
		exifSuggestions = [];
		exifSuggKey = '';
		renderSuggRow();
		return;
	}
	const key = `${e.lat.toFixed(5)},${e.lon.toFixed(5)}`;
	if (key === exifSuggKey) {
		renderSuggRow();
		return;
	}
	exifSuggKey = key;
	exifSuggestions = [];
	renderSuggRow();
	try {
		const items = await fetchClosestCategories(e.lat, e.lon);
		if (exifSuggKey !== key) return;
		exifSuggestions = items;
	} catch {
		if (exifSuggKey !== key) return;
		exifSuggestions = [];
	}
	renderSuggRow();
}

interface RowRefs {
	root: HTMLLIElement;
	status: HTMLElement;
	name: HTMLElement;
	nameWarning: HTMLElement;
	err: HTMLElement;
	edit: HTMLButtonElement;
	remove: HTMLButtonElement;
	cats: CatInput;
}

/** no editing or removing while the file is being sent */
function syncRowButtons(refs: RowRefs, e: Entry): void {
	refs.edit.hidden = e.status === 'uploading';
	refs.remove.hidden = e.status === 'uploading';
}

function syncNameWarning(refs: RowRefs, e: Entry): void {
	const show = (e.status === 'new' || e.status === 'error') && needsPrefix(prefix, e.customName, e.origName);
	refs.root.classList.toggle('needs-name', show);
	refs.nameWarning.hidden = !show;
}

const rowRefs = new Map<string, RowRefs>();
const thumbUrls = new Map<string, string>();
let copyBar: HTMLElement | null = null;
let uploadBtn: HTMLButtonElement | null = null;
let validation: HTMLElement | null = null;
let progressLine: HTMLElement | null = null;

const IMAGE_NAME = /\.(?:avif|bmp|gif|heic|heif|jpe?g|jxl|png|svg|tiff?|webp)$/i;

function localImageUrl(e: Entry): string | undefined {
	if (!e.file || (!e.file.type.startsWith('image/') && !IMAGE_NAME.test(e.origName))) return undefined;
	let url = thumbUrls.get(e.id);
	if (!url) {
		url = URL.createObjectURL(e.file);
		thumbUrls.set(e.id, url);
	}
	return url;
}

function editImageUrl(e: Entry): string | undefined {
	const local = localImageUrl(e);
	if (local) return local;
	if (!IMAGE_NAME.test(e.origName)) return undefined;
	const stale = thumbUrls.get(e.id);
	if (stale) {
		URL.revokeObjectURL(stale);
		thumbUrls.delete(e.id);
	}
	return e.fileUrl;
}

function statusText(e: Entry): string {
	switch (e.status) {
		case 'new': return '·';
		case 'pending': return e.progressText ? `🕓 ${e.progressText}` : '🕓';
		case 'uploading': return `⏳ ${e.progressText ?? ''}`;
		case 'done': return '✅';
		case 'error': return '❌';
	}
}

function displayName(e: Entry): string {
	// error rows preview with the live prefix — that is what Retry will upload
	const name = e.status !== 'error' && e.finalName
		? e.finalName
		: buildFinalName(prefix, e.customName, e.origName);
	return e.viaConversion ? conversionOutputName(name) : name;
}

function setName(refs: RowRefs, e: Entry): void {
	clear(refs.name);
	if (e.pageUrl) refs.name.append(el('a', { href: e.pageUrl, target: '_blank', rel: 'noopener' }, displayName(e)));
	else refs.name.append(displayName(e));
}

function setError(refs: RowRefs, e: Entry): void {
	clear(refs.err);
	refs.err.hidden = !e.error;
	if (!e.error) return;
	refs.err.append(e.error);
	for (const l of e.errorLinks ?? []) refs.err.append(' ', el('a', { href: l.href, target: '_blank', rel: 'noopener' }, l.text));
	refs.err.append(' ', el('button', { type: 'button', class: 'btn small', onclick: () => {
		if (needsPrefix(prefix, e.customName, e.origName)) {
			if (validation) {
				validation.textContent = `Rename this file or add a file name prefix: ${e.origName}`;
				validation.hidden = false;
			}
			return;
		}
		if (validation) validation.hidden = true;
		retryEntry(e.id, { prefix, globalCats });
	} }, 'Retry'));
}

function fmtSize(bytes: number): string {
	return bytes < 1024 * 1024 ? `${Math.max(1, Math.round(bytes / 1024))} KB` : `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function refreshCopyBar(): void {
	if (copyBar) copyBar.hidden = doneEntries().length === 0;
}

function refreshProgress(): void {
	if (!progressLine) return;
	const total = entries.length;
	progressLine.hidden = total === 0;
	if (!total) return;
	const done = entries.filter((e) => e.status === 'done').length;
	const failed = entries.filter((e) => e.status === 'error').length;
	progressLine.textContent = failed ? `${done}/${total} (${failed} failed)` : `${done}/${total}`;
}

function refreshUploadBtn(): void {
	if (!uploadBtn) return;
	const n = entries.filter((e) => e.status === 'new').length;
	uploadBtn.disabled = n === 0;
	if (isRunning() && n === 0) {
		const done = entries.filter((e) => e.status === 'done').length;
		uploadBtn.textContent = `Uploading ${done}/${entries.length}…`;
	} else {
		uploadBtn.textContent = `⬆️ Upload ${n} file${n === 1 ? '' : 's'}`;
	}
}

/** Patches one row in place (status/name/error), so typing elsewhere is not disturbed. */
export function patchEntry(e: Entry): void {
	const refs = rowRefs.get(e.id);
	if (!refs) return;
	refs.status.textContent = statusText(e);
	setName(refs, e);
	setError(refs, e);
	syncRowButtons(refs, e);
	syncNameWarning(refs, e);
	refreshProgress();
	refreshCopyBar();
	refreshUploadBtn();
}

function copyButton(label: string, getText: () => string): HTMLButtonElement {
	const b = el('button', { type: 'button', class: 'btn' }, label);
	b.addEventListener('click', () => {
		void navigator.clipboard.writeText(getText()).then(() => {
			b.textContent = '✓ Copied';
			setTimeout(() => (b.textContent = label), 1500);
		});
	});
	return b;
}

function renderRow(e: Entry): HTMLElement {
	const prefs = getPrefs();
	const root = el('li', { class: 'file-row' });
	const status = el('span', { class: 'st' }, statusText(e));
	const name = el('span', { class: 'fname' });
	const nameWarning = el('div', { class: 'name-warning', hidden: true }, 'You need to rename this file or use a prefix.');
	const err = el('div', { class: 'err', hidden: true });
	const editBtn = el('button', { type: 'button', class: 'btn small', 'aria-label': 'Edit details' }, '✎');
	const removeBtn = el('button', { type: 'button', class: 'btn small', 'aria-label': 'Remove' }, '×');
	const perFileCats = createCatInput({
		get: () => e.categories,
		set: (n) => (e.categories = n),
		placeholder: 'Extra category for this file…',
	});
	const refs: RowRefs = { root, status, name, nameWarning, err, edit: editBtn, remove: removeBtn, cats: perFileCats };
	rowRefs.set(e.id, refs);
	setName(refs, e);
	setError(refs, e);
	syncRowButtons(refs, e);
	syncNameWarning(refs, e);

	const details = el('div', { class: 'details', hidden: true });
	const editPreviewUrl = editImageUrl(e);
	if (editPreviewUrl) {
		details.append(el('img', {
			class: 'edit-preview',
			src: editPreviewUrl,
			alt: `Preview of ${e.origName}`,
			loading: 'lazy',
			decoding: 'async',
		}));
	}
	editBtn.addEventListener('click', () => (details.hidden = !details.hidden));
	removeBtn.addEventListener('click', () => {
		const u = thumbUrls.get(e.id);
		if (u) {
			URL.revokeObjectURL(u);
			thumbUrls.delete(e.id);
		}
		removeEntry(e.id);
	});
	const licSel = el('select', { onchange: () => (e.license = licSel.value as Entry['license']) });
	licSel.append(el('option', { value: '' }, `Default license (${LICENSES.find((l) => l.id === prefs.defaultLicense)?.label})`));
	for (const l of LICENSES) licSel.append(el('option', { value: l.id, selected: l.id === e.license }, l.label));
	// renaming an uploaded file needs the filemover right, so no name field after upload
	if (e.status !== 'done') {
		details.append(
			el('input', {
				type: 'text',
				value: e.customName,
				placeholder: 'File name (extension is kept)',
				oninput: (ev: Event) => {
					e.customName = (ev.target as HTMLInputElement).value;
					setName(refs, e);
					syncNameWarning(refs, e);
				},
			}),
		);
	}
	details.append(
		el('textarea', {
			rows: '3',
			placeholder: 'Description…',
			oninput: (ev: Event) => (e.description = (ev.target as HTMLTextAreaElement).value),
		}, e.description),
		licSel,
		perFileCats.root,
	);
	if (e.status === 'done') {
		const updMsg = el('span', { class: 'muted' });
		const updBtn = el('button', { type: 'button', class: 'btn small' }, 'Update on Commons');
		updBtn.addEventListener('click', () => {
			updBtn.disabled = true;
			updMsg.className = 'muted';
			updMsg.textContent = ' updating…';
			updateOnCommons(e.id)
				.then(() => (updMsg.textContent = ' ✓ updated'))
				.catch((err: Error) => {
					updMsg.className = 'err';
					updMsg.textContent = ' ' + err.message;
				})
				.finally(() => (updBtn.disabled = false));
		});
		details.append(el('div', {}, updBtn, updMsg));
	}

	let thumb: HTMLElement | null = null;
	if (prefs.showThumbs && e.file && e.file.type.startsWith('image/')) {
		const url = localImageUrl(e);
		if (url) thumb = el('img', { class: 'thumb', src: url, alt: '', loading: 'lazy' });
	}

	if (thumb) root.append(thumb);
	root.append(
		el(
			'div',
			{ class: 'rowline' },
			status,
			name,
			el('span', { class: 'muted size' }, fmtSize(e.size)),
			e.viaConversion ? el('span', { class: 'badge', title: 'Not supported by Commons; sent via conversion endpoint' }, 'convert') : null,
			editBtn,
			removeBtn,
		),
		nameWarning,
		err,
		details,
	);
	return root;
}

export function renderFiles(): HTMLElement {
	rowRefs.clear();
	const prefs = getPrefs();

	const onPick = (ev: Event) => {
		const t = ev.target as HTMLInputElement;
		if (t.files?.length) addFiles(t.files);
		t.value = '';
	};
	const filesInput = el('input', { type: 'file', multiple: true, accept: 'image/*,video/*', hidden: true, onchange: onPick });
	const photoInput = el('input', { type: 'file', accept: 'image/*', capture: 'environment', hidden: true, onchange: onPick });
	const videoInput = el('input', { type: 'file', accept: 'video/*', capture: 'environment', hidden: true, onchange: onPick });

	const prefixInput = el('input', {
		type: 'text',
		value: prefix,
		list: 'cu-prefixes',
		placeholder: 'File name prefix (required for IMG_*)…',
		autocapitalize: 'off',
		oninput: () => {
			prefix = prefixInput.value;
			for (const e of entries) {
				const refs = rowRefs.get(e.id);
				if (refs && (e.status === 'new' || e.status === 'pending' || e.status === 'error')) {
					setName(refs, e);
					syncNameWarning(refs, e);
				}
			}
		},
	});

	const catInput = createCatInput({
		get: () => globalCats,
		set: (n) => {
			globalCats = n;
			renderSuggRow();
		},
		placeholder: 'Category for all files…',
	});
	catInputRef = catInput;
	suggRow = el('div', { class: 'suggrow', hidden: true });
	renderSuggRow();
	void refreshExifSuggestions();

	validation = el('p', { class: 'err', hidden: true });

	// iOS PWAs cannot be share-sheet targets, so Photos → Copy → Paste is the route there
	const pasteFromClipboard = async () => {
		try {
			const items = await navigator.clipboard.read();
			const files: File[] = [];
			for (const it of items) {
				const type = it.types.find((t) => t.startsWith('image/') || t.startsWith('video/'));
				if (!type) continue;
				const blob = await it.getType(type);
				const ext = type.split('/')[1].replace('jpeg', 'jpg').replace('quicktime', 'mov');
				const stamp = new Date().toISOString().slice(0, 19).replace('T', ' ').replace(/:/g, '-');
				files.push(new File([blob], `Pasted ${stamp}.${ext}`, { type }));
			}
			if (files.length) {
				addFiles(files);
			} else if (validation) {
				validation.textContent = 'No image or video in the clipboard.';
				validation.hidden = false;
			}
		} catch {
			if (validation) {
				validation.textContent = 'Clipboard access was not allowed.';
				validation.hidden = false;
			}
		}
	};

	// name every GPS-tagged file as <year><month>_<lat>_to_<lon>_<device>
	const NAMIFY_NOTE = 'Feel free to rename to something more descriptive.';
	const namify = () => {
		const withGps = entries.filter((e) => e.status === 'new' && e.lat !== undefined && e.lon !== undefined);
		if (!withGps.length) {
			if (validation) {
				validation.textContent = 'No files with GPS coordinates to rename.';
				validation.hidden = false;
			}
			return;
		}
		const used = new Map<string, number>();
		for (const e of withGps) {
			let base = namifyBase(e.lat ?? 0, e.lon ?? 0, e.exifTakenAt ?? e.lastModified, e.exifModel);
			const n = (used.get(base) ?? 0) + 1;
			used.set(base, n);
			if (n > 1) base = `${base}_${n}`;
			e.customName = base;
			if (!e.description.includes(NAMIFY_NOTE)) {
				e.description = e.description ? `${e.description}\n${NAMIFY_NOTE}` : NAMIFY_NOTE;
			}
			if (!e.categories.some((c) => c.toLowerCase() === NAMIFY_CATEGORY.toLowerCase())) {
				e.categories = [...e.categories, NAMIFY_CATEGORY];
			}
		}
		rerender(); // rebuild rows so the per-file name/description fields show the new values
		const skipped = entries.filter((e) => e.status === 'new' && e.lat === undefined).length;
		if (validation && skipped) {
			validation.textContent = `${skipped} file${skipped === 1 ? ' has' : 's have'} no GPS coordinates and kept the original name.`;
			validation.hidden = false;
		}
	};

	const onUpload = () => {
		if (!validation) return;
		catInput.commit();
		for (const e of entries) {
			if (e.status === 'new') rowRefs.get(e.id)?.cats.commit();
		}
		const fresh = entries.filter((e) => e.status === 'new');
		const missing = fresh.filter((e) => needsPrefix(prefix, e.customName, e.origName));
		if (missing.length) {
			validation.textContent = `Rename ${missing.length === 1 ? 'this file' : 'these files'} or add a file name prefix: ${missing.map((m) => m.origName).join(', ')}`;
			validation.hidden = false;
			return;
		}
		const acc = getActiveAccount();
		if (!acc) {
			validation.textContent = 'Please sign in first.';
			validation.hidden = false;
			return;
		}
		validation.hidden = true;
		startUploads(acc.username, prefix, globalCats);
	};

	uploadBtn = el('button', { type: 'button', class: 'btn primary wide' }, '');
	uploadBtn.addEventListener('click', onUpload);

	copyBar = el(
		'div',
		{ class: 'copybar' },
		copyButton('Copy direct URLs', () => doneEntries().map((e) => e.fileUrl).filter(Boolean).join('\n')),
		copyButton('Copy page URLs', () => doneEntries().map((e) => e.pageUrl).filter(Boolean).join('\n')),
		el('button', { type: 'button', class: 'btn', onclick: () => {
			for (const e of doneEntries()) {
				const url = thumbUrls.get(e.id);
				if (url) URL.revokeObjectURL(url);
				thumbUrls.delete(e.id);
			}
			clearFinished();
		} }, 'Clear finished'),
	);
	progressLine = el('div', { class: 'queue-count muted' });
	refreshProgress();
	refreshCopyBar();
	refreshUploadBtn();

	return el(
		'section',
		{},
		el(
			'div',
			{ class: 'pickers' },
			el('button', { type: 'button', class: 'btn', onclick: () => filesInput.click() }, '📁 Select files'),
			el('button', { type: 'button', class: 'btn', onclick: () => photoInput.click() }, '📷 Photo'),
			el('button', { type: 'button', class: 'btn', onclick: () => videoInput.click() }, '🎥 Video'),
			el('button', { type: 'button', class: 'btn', onclick: () => void pasteFromClipboard() }, '📋 Paste'),
			el('button', { type: 'button', class: 'btn', title: 'Name GPS-tagged files by date, coordinates and camera', onclick: namify }, '✨ Namify'),
			filesInput,
			photoInput,
			videoInput,
		),
		el('label', { class: 'field' }, 'Prefix', prefixInput),
		el('datalist', { id: 'cu-prefixes' }, ...prefs.prefixes.map((p) => el('option', { value: p }))),
		el(
			'label',
			{ class: 'field' },
			'Categories',
			catInput.root,
			el('button', { type: 'button', class: 'btn small', onclick: () => {
				const gps = firstNewPhoto();
				openNearby({
					has: (c) => globalCats.some((x) => x.toLowerCase() === c.toLowerCase()),
					add: (c) => {
						addGlobalCat(c);
						renderSuggRow();
					},
					remove: (c) => {
						globalCats = globalCats.filter((x) => x.toLowerCase() !== c.toLowerCase());
						catInputRef?.refresh();
						renderSuggRow();
					},
					coords: gps && gps.lat !== undefined && gps.lon !== undefined ? { lat: gps.lat, lon: gps.lon } : undefined,
				});
			} }, '📍 Nearby'),
		),
		suggRow,
		validation,
		progressLine,
		el('ul', { class: 'filelist' }, ...entries.map(renderRow)),
		uploadBtn,
		copyBar,
	);
}
