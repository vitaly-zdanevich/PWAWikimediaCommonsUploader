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
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class MainActivity : Activity() {
	private data class SharedItem(
		val meta: SharedMeta,
		val uri: Uri,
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

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)

		val root = createRootContainer()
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
		configureWebView()

		setContentView(root)
		handleShareIntent(intent)
		webView.loadUrl(AppRouting.APP_URL)
	}

	private fun createRootContainer(): FrameLayout {
		return FrameLayout(this).apply {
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
	}

	@SuppressLint("SetJavaScriptEnabled")
	private fun configureWebView() {
		with(webView.settings) {
			javaScriptEnabled = true
			domStorageEnabled = true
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

	@Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
	override fun onBackPressed() {
		when {
			webView.canGoBack() -> webView.goBack()
			isUploading -> moveTaskToBack(true)
			else -> super.onBackPressed()
		}
	}

	override fun onDestroy() {
		UploadForegroundService.stop(this)
		clearPendingFileCallback()
		webView.destroy()
		super.onDestroy()
	}

	@Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
	override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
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

		val uris = collectPickerUris(data, captureUri)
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

	private fun collectPickerUris(data: Intent?, captureUri: Uri?): List<Uri> {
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
		return uris
	}

	private fun createWebViewClient(): WebViewClient = object : WebViewClient() {
		override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
			val uri = request?.url ?: return false
			if (AppRouting.shouldStayInWebView(uri.host, uri.path)) return false
			openExternal(uri)
			return true
		}

		override fun shouldInterceptRequest(
			view: WebView?,
			request: WebResourceRequest?,
		): WebResourceResponse? {
			val uri = request?.url ?: return null
			val token = AppRouting.extractSharedToken(uri.host, uri.path) ?: return null
			val item = sharedItems.remove(token)
				?: return plainErrorResponse(HTTP_NOT_FOUND, "Not Found")
			return openSharedResponse(item)
		}
	}

	private fun openSharedResponse(item: SharedItem): WebResourceResponse {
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
				createOpenDocumentIntent(accept, fileChooserParams.mode)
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
			if (!AppRouting.isAllowedGeolocationOrigin(origin)) {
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

	private fun createOpenDocumentIntent(accept: List<String>, mode: Int): Intent {
		return Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
			addCategory(Intent.CATEGORY_OPENABLE)
			type = "*/*"
			val mimes = accept.ifEmpty { listOf("image/*", "video/*") }
			putExtra(Intent.EXTRA_MIME_TYPES, mimes.toTypedArray())
			putExtra(
				Intent.EXTRA_ALLOW_MULTIPLE,
				mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE,
			)
		}
	}

	private fun createCaptureIntent(accept: List<String>): Intent {
		val isVideo = AppRouting.shouldUseVideoCapture(accept)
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
		val uris = extractSharedUris(intent)
		if (uris.isEmpty()) return false

		val now = System.currentTimeMillis()
		for (uri in uris) {
			val token = UUID.randomUUID().toString()
			val mimeType = contentResolver.getType(uri) ?: intent?.type ?: "application/octet-stream"
			val name = queryDisplayName(uri) ?: AppRouting.defaultSharedName(mimeType, now)
			val meta = SharedMeta(token = token, name = name, type = mimeType, lastModified = now)
			sharedItems[token] = SharedItem(meta = meta, uri = uri)
			pendingShareTokens.add(token)
		}
		return true
	}

	private fun extractSharedUris(intent: Intent?): List<Uri> {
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
		} catch (_: SecurityException) {
			null
		} catch (_: IllegalArgumentException) {
			null
		}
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
		val granted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
			PackageManager.PERMISSION_GRANTED
		if (granted) return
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
			val metas = tokens.mapNotNull { sharedItems[it]?.meta }
			return AppRouting.serializeSharedMeta(metas)
		}
	}

	companion object {
		private const val REQ_FILE_CHOOSER = 1001
		private const val REQ_NOTIFICATIONS = 1002
		private const val REQ_LOCATION = 1003
		private const val HTTP_OK = 200
		private const val HTTP_NOT_FOUND = 404
		private const val HTTP_INTERNAL_ERROR = 500
		private val NO_STORE_HEADERS = mapOf("Cache-Control" to "no-store")
	}
}
