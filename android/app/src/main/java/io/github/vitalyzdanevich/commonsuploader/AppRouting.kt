package io.github.vitalyzdanevich.commonsuploader

import java.net.URI
import java.net.URISyntaxException

data class SharedMeta(
	val token: String,
	val name: String,
	val type: String,
	val lastModified: Long,
)

object AppRouting {
	const val APP_HOST = "vitaly-zdanevich.github.io"
	const val APP_PATH_PREFIX = "/PWAWikimediaCommonsUploader"
	const val APP_URL = "https://$APP_HOST$APP_PATH_PREFIX/"
	const val SHARED_PATH_MARKER = "/__android_shared__/"
	private const val ASSETS_ROOT = "www"

	private val OAUTH_HOSTS = setOf(
		"meta.wikimedia.org",
		"login.wikimedia.org",
		"auth.wikimedia.org",
	)

	fun shouldStayInWebView(host: String?, path: String?): Boolean {
		if (host.isNullOrEmpty()) return false
		if (host in OAUTH_HOSTS) return true
		if (host != APP_HOST) return false
		val p = path.orEmpty()
		return p == APP_PATH_PREFIX || p.startsWith("$APP_PATH_PREFIX/")
	}

	fun isAppAssetUrl(host: String?, path: String?): Boolean {
		if (host != APP_HOST || path.isNullOrEmpty()) return false
		if (path.contains(SHARED_PATH_MARKER)) return false
		return path == APP_PATH_PREFIX || path.startsWith("$APP_PATH_PREFIX/")
	}

	fun resolveLocalAssetPath(host: String?, path: String?): String? {
		if (!isAppAssetUrl(host, path)) return null
		val suffix = path.orEmpty().removePrefix(APP_PATH_PREFIX).trimStart('/')
		if (suffix.isEmpty()) return "$ASSETS_ROOT/index.html"
		if (suffix.contains('\\')) return null
		val segments = suffix.split('/')
		if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
		return "$ASSETS_ROOT/$suffix"
	}

	fun mimeTypeForAsset(assetPath: String): String {
		return when (assetPath.substringAfterLast('.', "").lowercase()) {
			"html" -> "text/html"
			"js", "mjs" -> "application/javascript"
			"css" -> "text/css"
			"webmanifest" -> "application/manifest+json"
			"json" -> "application/json"
			"svg" -> "image/svg+xml"
			"png" -> "image/png"
			"ico" -> "image/x-icon"
			"mp4" -> "video/mp4"
			"m4a" -> "audio/mp4"
			else -> "application/octet-stream"
		}
	}

	fun extractSharedToken(host: String?, path: String?): String? {
		if (host != APP_HOST || path.isNullOrEmpty()) return null
		val idx = path.indexOf(SHARED_PATH_MARKER)
		if (idx < 0) return null
		val token = path.substring(idx + SHARED_PATH_MARKER.length).trim('/')
		if (token.isEmpty() || token.contains('/') || token.contains("..")) return null
		return token
	}

	fun isAllowedGeolocationOrigin(origin: String?): Boolean {
		if (origin.isNullOrBlank()) return false
		return try {
			val uri = URI(origin)
			uri.scheme.equals("https", ignoreCase = true) && uri.host == APP_HOST
		} catch (_: URISyntaxException) {
			false
		}
	}

	fun defaultSharedName(mimeType: String, nowMs: Long): String {
		val ext = mimeType
			.substringAfter('/', "bin")
			.substringBefore(';')
			.trim()
			.ifEmpty { "bin" }
			.replace("jpeg", "jpg")
			.replace("quicktime", "mov")
		return "Shared_$nowMs.$ext"
	}

	fun shouldUseVideoCapture(acceptTypes: List<String>): Boolean {
		return acceptTypes.any { it.startsWith("video/") }
	}

	fun serializeSharedMeta(items: List<SharedMeta>): String {
		val sb = StringBuilder("[")
		items.forEachIndexed { index, item ->
			if (index > 0) sb.append(',')
			sb.append("{\"token\":")
			appendJsonString(sb, item.token)
			sb.append(",\"name\":")
			appendJsonString(sb, item.name)
			sb.append(",\"type\":")
			appendJsonString(sb, item.type)
			sb.append(",\"lastModified\":")
			sb.append(item.lastModified)
			sb.append('}')
		}
		sb.append(']')
		return sb.toString()
	}

	private fun appendJsonString(sb: StringBuilder, value: String) {
		sb.append('"')
		for (ch in value) {
			when (ch) {
				'"' -> sb.append("\\\"")
				'\\' -> sb.append("\\\\")
				'\b' -> sb.append("\\b")
				'\u000C' -> sb.append("\\f")
				'\n' -> sb.append("\\n")
				'\r' -> sb.append("\\r")
				'\t' -> sb.append("\\t")
				else -> {
					if (ch.code < JSON_CONTROL_LIMIT) {
						sb.append("\\u%04x".format(ch.code))
					} else {
						sb.append(ch)
					}
				}
			}
		}
		sb.append('"')
	}

	private const val JSON_CONTROL_LIMIT = 0x20
}
