package io.github.vitalyzdanevich.commonsuploader

import android.content.Context
import android.webkit.WebView

/**
 * WebView subclass that keeps Chromium's renderer active while uploads run with
 * the screen off, then forwards the real visibility once uploads finish so idle
 * battery usage drops back to zero.
 */
class UploadingWebView(context: Context) : WebView(context) {
	private val state = VisibilityKeepAlive()

	var keepAliveInBackground: Boolean
		get() = state.keepAliveInBackground
		set(value) {
			state.keepAliveInBackground = value
		}

	override fun onWindowVisibilityChanged(visibility: Int) {
		val forwarded = state.onVisibilityChanged(visibility)
		if (forwarded != null) {
			super.onWindowVisibilityChanged(forwarded)
		}
	}

	fun syncVisibilityIfIdle() {
		val deferred = state.visibilityToSyncOnIdle()
		if (deferred != null) {
			super.onWindowVisibilityChanged(deferred)
		}
	}
}
