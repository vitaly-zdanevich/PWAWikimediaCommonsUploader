package io.github.vitalyzdanevich.commonsuploader

import android.content.Context
import android.view.View
import android.webkit.WebView

/**
 * WebView subclass that keeps Chromium's renderer active while uploads run with
 * the screen off, then forwards the real visibility once uploads finish so idle
 * battery usage drops back to zero.
 */
class UploadingWebView(context: Context) : WebView(context) {
	@Volatile
	var keepAliveInBackground: Boolean = false

	private var realVisibility: Int = View.VISIBLE

	override fun onWindowVisibilityChanged(visibility: Int) {
		realVisibility = visibility
		if (keepAliveInBackground && visibility != View.VISIBLE) {
			return
		}
		super.onWindowVisibilityChanged(visibility)
	}

	fun syncVisibilityIfIdle() {
		if (!keepAliveInBackground && realVisibility != View.VISIBLE) {
			super.onWindowVisibilityChanged(realVisibility)
		}
	}
}
