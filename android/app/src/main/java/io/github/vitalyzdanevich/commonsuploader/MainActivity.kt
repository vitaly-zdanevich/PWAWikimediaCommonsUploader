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

class MainActivity : Activity() {
	private lateinit var webView: UploadingWebView
	private lateinit var shareBridge: ShareBridge
	private lateinit var localAssetServer: LocalAssetServer
	private var isUploading = false
	private var isResumed = false
	private var notificationPermissionAsked = false

	private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
	private var pendingCaptureUri: Uri? = null

	private var pendingGeoOrigin: String? = null
	private var pendingGeoCallback: GeolocationPermissions.Callback? = null

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)

		shareBridge = ShareBridge(contentResolver)
		localAssetServer = LocalAssetServer(assets)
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
		shareBridge.handleIntent(intent)
		webView.loadUrl(AppRouting.APP_URL)
	}

	override fun onNewIntent(intent: Intent) {
		super.onNewIntent(intent)
		setIntent(intent)
		if (shareBridge.handleIntent(intent)) {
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

	private fun createRootContainer(): FrameLayout {
		return FrameLayout(this).apply {
			setBackgroundColor(android.graphics.Color.BLACK)
			// API 35+ enforces edge-to-edge; apply system/cutout/IME insets once and
			// consume them so WebView's env(safe-area-inset-*) does not double-pad.
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
				setOnApplyWindowInsetsListener { view, insets ->
					val bars = insets.getInsets(
						WindowInsets.Type.systemBars() or
							WindowInsets.Type.displayCutout() or
							WindowInsets.Type.ime(),
					)
					view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
					WindowInsets.CONSUMED
				}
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
			return shareBridge.intercept(uri.host, uri.path)
				?: localAssetServer.intercept(uri.host, uri.path)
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
				webView.setRendererPriorityPolicy(
					WebView.RENDERER_PRIORITY_IMPORTANT,
					!on,
				)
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
		fun takeSharedMeta(): String = shareBridge.takeMetaJson()
	}

	companion object {
		private const val REQ_FILE_CHOOSER = 1001
		private const val REQ_NOTIFICATIONS = 1002
		private const val REQ_LOCATION = 1003
	}
}
