import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { takeAndroidSharedFiles } from '../src/android';

describe('Android APK wrapper bridge', () => {
	beforeEach(() => {
		vi.resetModules();
	});

	afterEach(() => {
		vi.unstubAllGlobals();
	});

	it('keepAwake delegates to AndroidUploader without requesting screen Wake Lock or creating video', async () => {
		const setUploading = vi.fn();
		const wakeLockRequest = vi.fn();
		const createElement = vi.fn();

		vi.stubGlobal('window', { AndroidUploader: { setUploading } });
		vi.stubGlobal('navigator', { wakeLock: { request: wakeLockRequest } });
		vi.stubGlobal('document', {
			hidden: false,
			createElement,
			addEventListener: vi.fn(),
		});

		const { keepAwake } = await import('../src/keepawake');
		keepAwake(true);
		keepAwake(false);

		expect(setUploading).toHaveBeenNthCalledWith(1, true);
		expect(setUploading).toHaveBeenNthCalledWith(2, false);
		expect(wakeLockRequest).not.toHaveBeenCalled();
		expect(createElement).not.toHaveBeenCalled();
	});

	it('takeAndroidSharedFiles fetches shared content URIs via the virtual same-origin path', async () => {
		const meta = JSON.stringify([
			{ token: 'tok-1', name: 'Batumi.jpg', type: 'image/jpeg', lastModified: 1752400000000 },
		]);
		vi.stubGlobal('window', {
			AndroidUploader: {
				setUploading: vi.fn(),
				takeSharedMeta: vi.fn(() => meta),
			},
		});
		const fetchMock = vi.fn(async () => new Response(new Uint8Array([1, 2, 3]), { status: 200 }));
		vi.stubGlobal('fetch', fetchMock);

		const files = await takeAndroidSharedFiles();
		expect(files).toHaveLength(1);
		expect(files[0].name).toBe('Batumi.jpg');
		expect(files[0].type).toBe('image/jpeg');
		expect(files[0].size).toBe(3);
		expect(files[0].lastModified).toBe(1752400000000);
		expect(fetchMock).toHaveBeenCalledWith(expect.stringContaining('__android_shared__/tok-1'));
	});
});
