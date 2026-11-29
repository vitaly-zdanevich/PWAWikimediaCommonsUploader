package io.github.vitalyzdanevich.commonsuploader

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class MainActivity : Activity() {
	private data class SharedItem(
		val token: String,
		val uri: Uri,
		val name: String,
		val mimeType: String,
		val lastModified: Long,
	)

	private lateinit var webView: UploadingWebView
	private var isUploading = false
	private var isResumed = false
	private var notificationPermissionAsked = false

	private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
	private var pendingCaptureUri: Uri? = null

	private var pendingGeoOrigin: String? = null
	private var pendingGeoCallback: GeolocationPermissions.Callback? = null

	private val sharedItems = ConcurrentHashMap<String, SharedItem>()
	private val pendingShareTokens = Collections.synchronizedList(mutableListOf<String>())

	@SuppressLint("SetJavaScriptEnabled")
	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)

		val root = FrameLayout(this).apply {
			setBackgroundColor(android.graphics.Color.BLACK)
			setOnApplyWindowInsetsListener { view, insets ->
				if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
					val bars = insets.getInsets(
						WindowInsets.Type.systemBars() or WindowInsets.Type.ime(),
					)
					view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
				} else {
					@Suppress("DEPRECATION")
					view.setPadding(
						insets.systemWindowInsetLeft,
						insets.systemWindowInsetTop,
						insets.systemWindowInsetRight,
						insets.systemWindowInsetBottom,
					)
				}
				insets
			}
		}

		webView = UploadingWebView(this).apply {
			setBackgroundColor(android.graphics.Color.BLACK)
		}
		root.addView(
			webView,
			FrameLayout.LayoutParams(
				ViewGroup.LayoutParams.MATCH_PARENT,
				ViewGroup.LayoutParams.MATCH_PARENT,
			),
		)

		with(webView.settings) {
			javaScriptEnabled = true
			domStorageEnabled = true
			databaseEnabled = true
			allowFileAccess = true
			allowContentAccess = true
			mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
			setSupportMultipleWindows(true)
			setGeolocationEnabled(true)
		}

		val cookies = CookieManager.getInstance()
		cookies.setAcceptCookie(true)
		cookies.setAcceptThirdPartyCookies(webView, true)

		webView.addJavascriptInterface(AndroidBridge(), "AndroidUploader")
		webView.webViewClient = createWebViewClient()
		webView.webChromeClient = createWebChromeClient()

		setContentView(root)
		handleShareIntent(intent)
		webView.loadUrl(APP_URL)
	}

	override fun onNewIntent(intent: Intent) {
		super.onNewIntent(intent)
		setIntent(intent)
		if (handleShareIntent(intent)) {
			webView.evaluateJavascript(
				"window.__onAndroidShared && window.__onAndroidShared()",
				null,
			)
		}
	}

	override fun onResume() {
		super.onResume()
		isResumed = true
		webView.onResume()
	}

	override fun onPause() {
		isResumed = false
		if (!isUploading) {
			webView.onPause()
		}
		super.onPause()
	}

	@Deprecated("Deprecated in Java")
	override fun onBackPressed() {
		when {
			webView.canGoBack() -> webView.goBack()
			isUploading -> moveTaskToBack(true)
			else -> @Suppress("DEPRECATION") super.onBackPressed()
		}
	}

	override fun onDestroy() {
		UploadForegroundService.stop(this)
		clearPendingFileCallback()
		webView.destroy()
		super.onDestroy()
	}

	@Deprecated("Deprecated in Java")
	override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
		@Suppress("DEPRECATION")
		super.onActivityResult(requestCode, resultCode, data)
		if (requestCode != REQ_FILE_CHOOSER) return

		val cb = pendingFileCallback
		val captureUri = pendingCaptureUri
		pendingFileCallback = null
		pendingCaptureUri = null
		if (cb == null) return

		if (resultCode != RESULT_OK) {
			cb.onReceiveValue(null)
			return
		}

		val uris = mutableListOf<Uri>()
		val clip = data?.clipData
		if (clip != null) {
			for (i in 0 until clip.itemCount) {
				clip.getItemAt(i)?.uri?.let(uris::add)
			}
		} else if (data?.data != null) {
			data.data?.let(uris::add)
		} else if (captureUri != null) {
			uris.add(captureUri)
		}
		cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
	}

	override fun onRequestPermissionsResult(
		requestCode: Int,
		permissions: Array<out String>,
		grantResults: IntArray,
	) {
		super.onRequestPermissionsResult(requestCode, permissions, grantResults)
		if (requestCode == REQ_LOCATION) {
			val granted = grantResults.any { it == PackageManager.PERMISSION_GRANTED }
			val origin = pendingGeoOrigin
			val cb = pendingGeoCallback
			pendingGeoOrigin = null
			pendingGeoCallback = null
			if (origin != null && cb != null) {
				cb.invoke(origin, granted, false)
			}
		}
	}

	private fun createWebViewClient(): WebViewClient = object : WebViewClient() {
		override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
			val uri = request?.url ?: return false
			val host = uri.host.orEmpty()
			val stayInWebView =
				(host == APP_HOST && uri.path.orEmpty().startsWith(APP_PATH_PREFIX)) ||
					host in OAUTH_HOSTS
			if (stayInWebView) return false
			openExternal(uri)
			return true
		}

		override fun shouldInterceptRequest(
			view: WebView?,
			request: WebResourceRequest?,
		): WebResourceResponse? {
			val uri = request?.url ?: return null
			val path = uri.path.orEmpty()
			val idx = path.indexOf(SHARED_PATH_MARKER)
			if (uri.host != APP_HOST || idx < 0) return null

			val token = path.substring(idx + SHARED_PATH_MARKER.length).trim('/')
			val item = sharedItems.remove(token) ?: return WebResourceResponse(
				"text/plain",
				"utf-8",
				404,
				"Not Found",
				mapOf("Cache-Control" to "no-store"),
				"".byteInputStream(),
			)
			return try {
				val stream = contentResolver.openInputStream(item.uri)
				if (stream == null) {
					WebResourceResponse(
						"text/plain",
						"utf-8",
						404,
						"Not Found",
						mapOf("Cache-Control" to "no-store"),
						"".byteInputStream(),
					)
				} else {
					WebResourceResponse(
						item.mimeType,
						null,
						200,
						"OK",
						mapOf("Cache-Control" to "no-store"),
						stream,
					)
				}
			} catch (_: Throwable) {
				WebResourceResponse(
					"text/plain",
					"utf-8",
					500,
					"Read Error",
					mapOf("Cache-Control" to "no-store"),
					"".byteInputStream(),
				)
			}
		}
	}

	private fun createWebChromeClient(): WebChromeClient = object : WebChromeClient() {
		override fun onCreateWindow(
			view: WebView?,
			isDialog: Boolean,
			isUserGesture: Boolean,
			resultMsg: Message?,
		): Boolean {
			val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
			val popup = WebView(this@MainActivity).apply {
				webViewClient = object : WebViewClient() {
					override fun shouldOverrideUrlLoading(
						v: WebView?,
						request: WebResourceRequest?,
					): Boolean {
						request?.url?.let(::openExternal)
						v?.destroy()
						return true
					}
				}
			}
			transport.webView = popup
			resultMsg.sendToTarget()
			return true
		}

		override fun onShowFileChooser(
			webView: WebView?,
			filePathCallback: ValueCallback<Array<Uri>>?,
			fileChooserParams: FileChooserParams?,
		): Boolean {
			if (filePathCallback == null || fileChooserParams == null) return false
			clearPendingFileCallback()
			pendingFileCallback = filePathCallback

			val accept = fileChooserParams.acceptTypes
				?.flatMap { it.split(',') }
				?.map { it.trim() }
				?.filter { it.isNotEmpty() }
				.orEmpty()

			val intent = if (fileChooserParams.isCaptureEnabled) {
				createCaptureIntent(accept)
			} else {
				Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
					addCategory(Intent.CATEGORY_OPENABLE)
					type = "*/*"
					val mimes = accept.ifEmpty { listOf("image/*", "video/*") }
					putExtra(Intent.EXTRA_MIME_TYPES, mimes.toTypedArray())
					putExtra(
						Intent.EXTRA_ALLOW_MULTIPLE,
						fileChooserParams.mode == FileChooserParams.MODE_OPEN_MULTIPLE,
					)
				}
			}

			return try {
				@Suppress("DEPRECATION")
				startActivityForResult(intent, REQ_FILE_CHOOSER)
				true
			} catch (_: ActivityNotFoundException) {
				clearPendingFileCallback()
				false
			}
		}

		override fun onGeolocationPermissionsShowPrompt(
			origin: String?,
			callback: GeolocationPermissions.Callback?,
		) {
			if (origin == null || callback == null) return
			if (!origin.startsWith("https://$APP_HOST")) {
				callback.invoke(origin, false, false)
				return
			}
			val hasFine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
				PackageManager.PERMISSION_GRANTED
			val hasCoarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
				PackageManager.PERMISSION_GRANTED
			if (hasFine || hasCoarse) {
				callback.invoke(origin, true, false)
			} else {
				pendingGeoOrigin = origin
				pendingGeoCallback = callback
				requestPermissions(
					arrayOf(
						Manifest.permission.ACCESS_FINE_LOCATION,
						Manifest.permission.ACCESS_COARSE_LOCATION,
					),
					REQ_LOCATION,
				)
			}
		}
	}

	private fun createCaptureIntent(accept: List<String>): Intent {
		val isVideo = accept.any { it.startsWith("video/") }
		val capturesDir = File(cacheDir, "captures").apply { mkdirs() }
		val ext = if (isVideo) "mp4" else "jpg"
		val outFile = File(capturesDir, "capture_${System.currentTimeMillis()}.$ext")
		val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", outFile)
		pendingCaptureUri = uri
		return Intent(
			if (isVideo) MediaStore.ACTION_VIDEO_CAPTURE else MediaStore.ACTION_IMAGE_CAPTURE,
		).apply {
			putExtra(MediaStore.EXTRA_OUTPUT, uri)
			addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
		}
	}

	private fun handleShareIntent(intent: Intent?): Boolean {
		if (intent == null) return false
		val uris = mutableListOf<Uri>()
		when (intent.action) {
			Intent.ACTION_SEND -> {
				val u = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
					intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
				} else {
					@Suppress("DEPRECATION")
					intent.getParcelableExtra(Intent.EXTRA_STREAM)
				}
				if (u != null) uris.add(u)
			}
			Intent.ACTION_SEND_MULTIPLE -> {
				val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
					intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
				} else {
					@Suppress("DEPRECATION")
					intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
				}
				if (list != null) uris.addAll(list)
			}
			else -> return false
		}
		if (uris.isEmpty()) return false

		for (uri in uris) {
			val token = UUID.randomUUID().toString()
			val mimeType = contentResolver.getType(uri) ?: intent.type ?: "application/octet-stream"
			val name = queryDisplayName(uri) ?: defaultSharedName(mimeType)
			val item = SharedItem(
				token = token,
				uri = uri,
				name = name,
				mimeType = mimeType,
				lastModified = System.currentTimeMillis(),
			)
			sharedItems[token] = item
			pendingShareTokens.add(token)
		}
		return true
	}

	private fun queryDisplayName(uri: Uri): String? {
		return try {
			contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
				?.use { cursor ->
					if (cursor.moveToFirst()) {
						val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
						if (idx >= 0) cursor.getString(idx) else null
					} else {
						null
					}
				}
		} catch (_: Throwable) {
			null
		}
	}

	private fun defaultSharedName(mimeType: String): String {
		val ext = mimeType.substringAfter('/', "bin")
			.replace("jpeg", "jpg")
			.replace("quicktime", "mov")
		return "Shared_${System.currentTimeMillis()}.$ext"
	}

	private fun openExternal(uri: Uri) {
		try {
			startActivity(Intent(Intent.ACTION_VIEW, uri))
		} catch (_: ActivityNotFoundException) {
			// Ignore when no handler is installed
		}
	}

	private fun clearPendingFileCallback() {
		pendingFileCallback?.onReceiveValue(null)
		pendingFileCallback = null
		pendingCaptureUri = null
	}

	private fun maybeRequestNotificationPermission() {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
		if (notificationPermissionAsked) return
		if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
			PackageManager.PERMISSION_GRANTED
		) {
			return
		}
		notificationPermissionAsked = true
		requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
	}

	private inner class AndroidBridge {
		@JavascriptInterface
		fun setUploading(on: Boolean) {
			runOnUiThread {
				isUploading = on
				webView.keepAliveInBackground = on
				if (on) {
					maybeRequestNotificationPermission()
					UploadForegroundService.start(this@MainActivity)
				} else {
					UploadForegroundService.stop(this@MainActivity)
					webView.syncVisibilityIfIdle()
					if (!isResumed) webView.onPause()
				}
			}
		}

		@JavascriptInterface
		fun setStatus(text: String) {
			if (isUploading && text.isNotBlank()) {
				UploadForegroundService.updateStatus(this@MainActivity, text)
			}
		}

		@JavascriptInterface
		fun takeSharedMeta(): String {
			val tokens = synchronized(pendingShareTokens) {
				val copy = pendingShareTokens.toList()
				pendingShareTokens.clear()
				copy
			}
			val arr = JSONArray()
			for (token in tokens) {
				val item = sharedItems[token] ?: continue
				arr.put(
					JSONObject().apply {
						put("token", item.token)
						put("name", item.name)
						put("type", item.mimeType)
						put("lastModified", item.lastModified)
					},
				)
			}
			return arr.toString()
		}
	}

	companion object {
		private const val APP_HOST = "vitaly-zdanevich.github.io"
		private const val APP_PATH_PREFIX = "/PWAWikimediaCommonsUploader"
		private const val APP_URL = "https://$APP_HOST$APP_PATH_PREFIX/"
		private const val SHARED_PATH_MARKER = "/__android_shared__/"
		private val OAUTH_HOSTS = setOf(
			"meta.wikimedia.org",
			"login.wikimedia.org",
			"auth.wikimedia.org",
		)
		private const val REQ_FILE_CHOOSER = 1001
		private const val REQ_NOTIFICATIONS = 1002
		private const val REQ_LOCATION = 1003
	}
}
