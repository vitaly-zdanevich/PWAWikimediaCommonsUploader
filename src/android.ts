export interface AndroidSharedMeta {
	token: string;
	name: string;
	type: string;
	lastModified: number;
}

export interface AndroidUploaderBridge {
	setUploading(on: boolean): void;
	setStatus?(text: string): void;
	takeSharedMeta?(): string;
}

export function androidBridge(): AndroidUploaderBridge | undefined {
	if (typeof window === 'undefined') return undefined;
	return (window as Window & { AndroidUploader?: AndroidUploaderBridge }).AndroidUploader;
}

/** Reads files shared to the Android APK wrapper via the native ContentResolver bridge. */
export async function takeAndroidSharedFiles(): Promise<File[]> {
	const raw = androidBridge()?.takeSharedMeta?.();
	if (!raw) return [];
	let items: AndroidSharedMeta[];
	try {
		items = JSON.parse(raw) as AndroidSharedMeta[];
	} catch {
		return [];
	}
	if (!Array.isArray(items) || !items.length) return [];
	const files: File[] = [];
	for (const item of items) {
		try {
			const res = await fetch(
				`${import.meta.env.BASE_URL}__android_shared__/${encodeURIComponent(item.token)}`,
			);
			if (!res.ok) continue;
			const blob = await res.blob();
			files.push(
				new File([blob], item.name, {
					type: item.type || blob.type || 'application/octet-stream',
					lastModified: item.lastModified || Date.now(),
				}),
			);
		} catch {
			// skip unreadable shared item
		}
	}
	return files;
}
