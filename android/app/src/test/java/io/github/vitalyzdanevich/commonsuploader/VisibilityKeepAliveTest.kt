package io.github.vitalyzdanevich.commonsuploader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VisibilityKeepAliveTest {
	@Test
	fun forwardsVisibilityNormallyWhenIdle() {
		val state = VisibilityKeepAlive()
		assertEquals(GONE, state.onVisibilityChanged(GONE))
		assertEquals(VisibilityKeepAlive.VISIBLE, state.onVisibilityChanged(VisibilityKeepAlive.VISIBLE))
		assertNull(state.visibilityToSyncOnIdle())
	}

	@Test
	fun suppressesBackgroundVisibilityWhileUploadingAndFlushesWhenFinished() {
		val state = VisibilityKeepAlive()
		state.keepAliveInBackground = true

		// Screen turns off while uploading: suppress GONE so Chromium keeps running JS
		assertNull(state.onVisibilityChanged(GONE))
		assertNull(state.visibilityToSyncOnIdle())

		// Uploads finish while screen is still off: flush deferred GONE to save battery
		state.keepAliveInBackground = false
		assertEquals(GONE, state.visibilityToSyncOnIdle())
	}

	@Test
	fun doesNotFlushGoneIfScreenTurnedBackOnBeforeUploadsFinished() {
		val state = VisibilityKeepAlive()
		state.keepAliveInBackground = true

		assertNull(state.onVisibilityChanged(GONE))
		assertEquals(VisibilityKeepAlive.VISIBLE, state.onVisibilityChanged(VisibilityKeepAlive.VISIBLE))

		state.keepAliveInBackground = false
		assertNull(state.visibilityToSyncOnIdle())
	}

	companion object {
		private const val GONE = 8
	}
}
