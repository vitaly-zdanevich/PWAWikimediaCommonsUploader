import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

interface FakeAudio {
	src: string;
	loop: boolean;
	muted: boolean;
	preload: string;
	paused: boolean;
	currentTime: number;
	attrs: Record<string, string>;
	listeners: Map<string, () => void>;
	setAttribute(name: string, value: string): void;
	addEventListener(type: string, cb: () => void): void;
	play: ReturnType<typeof vi.fn>;
	pause: ReturnType<typeof vi.fn>;
}

function createFakeAudio(): FakeAudio {
	const el: FakeAudio = {
		src: '',
		loop: false,
		muted: false,
		preload: '',
		paused: true,
		currentTime: 0,
		attrs: {},
		listeners: new Map(),
		setAttribute(name, value) {
			this.attrs[name] = value;
		},
		addEventListener(type, cb) {
			this.listeners.set(type, cb);
		},
		play: vi.fn(async () => {
			el.paused = false;
		}),
		pause: vi.fn(() => {
			el.paused = true;
		}),
	};
	return el;
}

describe('keepAwake', () => {
	let audioEl: FakeAudio;
	let releaseWakeLock: ReturnType<typeof vi.fn>;
	let requestWakeLock: ReturnType<typeof vi.fn>;
	let mediaSession: {
		metadata: unknown;
		playbackState: string;
		setActionHandler: ReturnType<typeof vi.fn>;
	};
	let visibilityCb: (() => void) | undefined;
	let docHidden: boolean;

	beforeEach(() => {
		vi.resetModules();
		audioEl = createFakeAudio();
		releaseWakeLock = vi.fn(async () => undefined);
		requestWakeLock = vi.fn(async () => ({ release: releaseWakeLock }));
		mediaSession = {
			metadata: null,
			playbackState: 'none',
			setActionHandler: vi.fn(),
		};
		docHidden = false;
		visibilityCb = undefined;

		vi.stubGlobal('document', {
			get hidden() {
				return docHidden;
			},
			createElement: vi.fn((tag: string) => {
				expect(tag).toBe('audio');
				return audioEl;
			}),
			body: { append: vi.fn() },
			addEventListener: vi.fn((type: string, cb: () => void) => {
				if (type === 'visibilitychange') visibilityCb = cb;
			}),
		});
		vi.stubGlobal('navigator', {
			wakeLock: { request: requestWakeLock },
			mediaSession,
		});
		vi.stubGlobal(
			'MediaMetadata',
			class {
				constructor(public init: Record<string, unknown>) {}
			},
		);
	});

	afterEach(() => {
		vi.unstubAllGlobals();
	});

	it('starts unmuted looping <audio> synchronously and requests Wake Lock in parallel', async () => {
		const { keepAwake } = await import('../src/keepawake');
		keepAwake(true);

		// play() must run synchronously inside the tap gesture before wakeLock resolves
		expect(audioEl.play).toHaveBeenCalledTimes(1);
		expect(audioEl.src).toContain('keepawake.m4a');
		expect(audioEl.loop).toBe(true);
		expect(audioEl.muted).toBe(false);
		expect(requestWakeLock).toHaveBeenCalledWith('screen');

		await vi.waitFor(() => expect(mediaSession.playbackState).toBe('playing'));
		expect((mediaSession.metadata as { init: { title: string } }).init.title).toBe(
			'Uploading to Wikimedia Commons',
		);
	});

	it('pauses audio, clears MediaSession, and releases Wake Lock when turned off', async () => {
		const { keepAwake } = await import('../src/keepawake');
		keepAwake(true);
		await vi.waitFor(() => expect(mediaSession.playbackState).toBe('playing'));

		keepAwake(false);
		expect(audioEl.pause).toHaveBeenCalledTimes(1);
		expect(releaseWakeLock).toHaveBeenCalledTimes(1);
		expect(mediaSession.metadata).toBeNull();
		expect(mediaSession.playbackState).toBe('none');
	});

	it('re-arms Wake Lock on visibility return without restarting already-playing audio', async () => {
		const { keepAwake } = await import('../src/keepawake');
		keepAwake(true);
		await vi.waitFor(() => expect(mediaSession.playbackState).toBe('playing'));

		docHidden = false;
		visibilityCb?.();
		expect(audioEl.play).toHaveBeenCalledTimes(1);
		expect(requestWakeLock).toHaveBeenCalledTimes(2);
	});
});
