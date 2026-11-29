package io.github.vitalyzdanevich.commonsuploader

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.webkit.WebResourceResponse
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Holds files shared to the APK via Android's Share Sheet and streams them
 * back to the WebView through a virtual same-origin URL without Base64 copies.
 */
class ShareBridge(private val contentResolver: ContentResolver) {
	private data class SharedItem(
		val meta: SharedMeta,
		val uri: Uri,
	)

	private val sharedItems = ConcurrentHashMap<String, SharedItem>()
	private val pendingTokens = Collections.synchronizedList(mutableListOf<String>())

	fun handleIntent(intent: Intent?): Boolean {
		val uris = extractUris(intent)
		if (uris.isEmpty()) return false

		val now = System.currentTimeMillis()
		for (uri in uris) {
			val token = UUID.randomUUID().toString()
			val mimeType = contentResolver.getType(uri) ?: intent?.type ?: "application/octet-stream"
			val name = queryDisplayName(uri) ?: AppRouting.defaultSharedName(mimeType, now)
			val meta = SharedMeta(token = token, name = name, type = mimeType, lastModified = now)
			sharedItems[token] = SharedItem(meta = meta, uri = uri)
			pendingTokens.add(token)
		}
		return true
	}

	fun takeMetaJson(): String {
		val tokens = synchronized(pendingTokens) {
			val copy = pendingTokens.toList()
			pendingTokens.clear()
			copy
		}
		val metas = tokens.mapNotNull { sharedItems[it]?.meta }
		return AppRouting.serializeSharedMeta(metas)
	}

	fun intercept(host: String?, path: String?): WebResourceResponse? {
		val token = AppRouting.extractSharedToken(host, path) ?: return null
		val item = sharedItems.remove(token)
			?: return plainErrorResponse(HTTP_NOT_FOUND, "Not Found")
		return openResponse(item)
	}

	private fun openResponse(item: SharedItem): WebResourceResponse {
		return try {
			val stream = contentResolver.openInputStream(item.uri)
			if (stream == null) {
				plainErrorResponse(HTTP_NOT_FOUND, "Not Found")
			} else {
				WebResourceResponse(
					item.meta.type,
					null,
					HTTP_OK,
					"OK",
					NO_STORE_HEADERS,
					stream,
				)
			}
		} catch (_: IOException) {
			plainErrorResponse(HTTP_INTERNAL_ERROR, "Read Error")
		} catch (_: SecurityException) {
			plainErrorResponse(HTTP_INTERNAL_ERROR, "Permission Error")
		}
	}

	private fun plainErrorResponse(status: Int, reason: String): WebResourceResponse {
		return WebResourceResponse(
			"text/plain",
			"utf-8",
			status,
			reason,
			NO_STORE_HEADERS,
			"".byteInputStream(),
		)
	}

	private fun extractUris(intent: Intent?): List<Uri> {
		if (intent == null) return emptyList()
		return when (intent.action) {
			Intent.ACTION_SEND -> listOfNotNull(readSingleStreamUri(intent))
			Intent.ACTION_SEND_MULTIPLE -> readMultipleStreamUris(intent)
			else -> emptyList()
		}
	}

	private fun readSingleStreamUri(intent: Intent): Uri? {
		return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
			intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
		} else {
			@Suppress("DEPRECATION")
			intent.getParcelableExtra(Intent.EXTRA_STREAM)
		}
	}

	private fun readMultipleStreamUris(intent: Intent): List<Uri> {
		val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
			intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
		} else {
			@Suppress("DEPRECATION")
			intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
		}
		return list.orEmpty()
	}

	private fun queryDisplayName(uri: Uri): String? {
		val cursor = try {
			contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
		} catch (_: SecurityException) {
			return null
		} catch (_: IllegalArgumentException) {
			return null
		} ?: return null

		return cursor.use { c ->
			if (!c.moveToFirst()) return@use null
			val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
			if (idx >= 0) c.getString(idx) else null
		}
	}

	companion object {
		private const val HTTP_OK = 200
		private const val HTTP_NOT_FOUND = 404
		private const val HTTP_INTERNAL_ERROR = 500
		private val NO_STORE_HEADERS = mapOf("Cache-Control" to "no-store")
	}
}
