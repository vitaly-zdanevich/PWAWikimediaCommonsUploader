package io.github.vitalyzdanevich.commonsuploader

import android.content.res.AssetManager
import android.webkit.WebResourceResponse
import java.io.IOException

/**
 * Serves the web app strictly from APK-bundled assets under the app's canonical
 * HTTPS origin so Wikimedia OAuth redirect_uri matches without fetching remote
 * HTML/CSS/JS over the network (required for offline use and F-Droid builds).
 */
class LocalAssetServer(private val assets: AssetManager) {
	fun intercept(host: String?, path: String?): WebResourceResponse? {
		if (!AppRouting.isAppAssetUrl(host, path)) return null
		val assetPath = AppRouting.resolveLocalAssetPath(host, path)
			?: return notFoundResponse()
		return try {
			val stream = assets.open(assetPath)
			val mime = AppRouting.mimeTypeForAsset(assetPath)
			val encoding = if (isTextMime(mime)) "utf-8" else null
			WebResourceResponse(mime, encoding, HTTP_OK, "OK", emptyMap(), stream)
		} catch (_: IOException) {
			notFoundResponse()
		}
	}

	private fun isTextMime(mime: String): Boolean {
		return mime.startsWith("text/") ||
			mime.contains("javascript") ||
			mime.contains("json") ||
			mime.contains("xml")
	}

	private fun notFoundResponse(): WebResourceResponse {
		return WebResourceResponse(
			"text/plain",
			"utf-8",
			HTTP_NOT_FOUND,
			"Not Found",
			emptyMap(),
			"".byteInputStream(),
		)
	}

	companion object {
		private const val HTTP_OK = 200
		private const val HTTP_NOT_FOUND = 404
	}
}
