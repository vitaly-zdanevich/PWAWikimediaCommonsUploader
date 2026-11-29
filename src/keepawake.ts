// Keeps uploads running both while the screen is on (Screen Wake Lock API) and
// when the screen is turned off or the app is backgrounded (unmuted looping
// <audio> with a 10 Hz infrasound track above Chromium's -60 dBFS audibility
// threshold + MediaSession metadata). Unlike <video>, browsers allow <audio>
// playback to continue when the screen locks, keeping JS and fetch() alive.

interface WakeLockSentinelLike {
	release(): Promise<void>;
}

let wanted = false;
let sentinel: WakeLockSentinelLike | null = null;
let audio: HTMLAudioElement | null = null;

async function tryWakeLock(): Promise<void> {
	const wl = (navigator as Navigator & { wakeLock?: { request(type: 'screen'): Promise<WakeLockSentinelLike> } })
		.wakeLock;
	if (!wl || sentinel) return;
	try {
		sentinel = await wl.request('screen');
		if (!wanted) {
			void sentinel.release().catch(() => undefined);
			sentinel = null;
		}
	} catch {
		// Wake Lock is optional; <audio> still keeps uploads alive
	}
}

function updateMediaSession(playing: boolean): void {
	if (!('mediaSession' in navigator)) return;
	const ms = navigator.mediaSession;
	if (!playing) {
		ms.metadata = null;
		ms.playbackState = 'none';
		try {
			ms.setActionHandler('play', null);
			ms.setActionHandler('pause', null);
		} catch {
			// ignore unsupported action handlers
		}
		return;
	}
	if (typeof MediaMetadata !== 'undefined') {
		ms.metadata = new MediaMetadata({
			title: 'Uploading to Wikimedia Commons',
			artist: 'PWA Uploader',
			artwork: [
				{ src: import.meta.env.BASE_URL + 'icons/icon-192.png', sizes: '192x192', type: 'image/png' },
				{ src: import.meta.env.BASE_URL + 'icons/icon-512.png', sizes: '512x512', type: 'image/png' },
			],
		});
	}
	ms.playbackState = 'playing';
	try {
		ms.setActionHandler('play', () => {
			if (wanted) void audio?.play().catch(() => undefined);
		});
		ms.setActionHandler('pause', () => {
			audio?.pause();
			ms.playbackState = 'paused';
		});
	} catch {
		// ignore unsupported action handlers
	}
}

function playAudio(): void {
	if (typeof document === 'undefined') return;
	if (!audio) {
		audio = document.createElement('audio');
		audio.src = import.meta.env.BASE_URL + 'keepawake.m4a';
		audio.loop = true;
		audio.preload = 'auto';
		audio.setAttribute('title', 'Uploading to Wikimedia Commons');
		audio.addEventListener('ended', () => {
			if (wanted) void audio?.play().catch(() => undefined);
		});
		document.body.append(audio);
	}
	// Must run synchronously inside the Upload/Retry tap gesture so mobile
	// browsers allow unmuted background playback.
	if (audio.paused) {
		void audio
			.play()
			.then(() => {
				if (wanted) updateMediaSession(true);
			})
			.catch(() => undefined);
	}
}

export function keepAwake(on: boolean): void {
	wanted = on;
	if (!on) {
		if (sentinel) {
			void sentinel.release().catch(() => undefined);
			sentinel = null;
		}
		if (audio) {
			audio.pause();
			audio.currentTime = 0;
		}
		updateMediaSession(false);
		return;
	}
	playAudio();
	void tryWakeLock();
}

// Wake locks auto-release when hidden; re-arm both when returning while uploads run.
if (typeof document !== 'undefined') {
	document.addEventListener('visibilitychange', () => {
		if (!document.hidden && wanted) {
			sentinel = null;
			keepAwake(true);
		}
	});
}
