package io.github.vitalyzdanevich.commonsuploader

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

class UploadForegroundService : Service() {
	private var wakeLock: PowerManager.WakeLock? = null
	private var wifiLock: WifiManager.WifiLock? = null

	override fun onBind(intent: Intent?): IBinder? = null

	override fun onCreate() {
		super.onCreate()
		ensureChannel()
	}

	override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
		return when (intent?.action) {
			ACTION_STOP -> {
				stopCleanly()
				START_NOT_STICKY
			}
			ACTION_UPDATE -> {
				if (running && canPostNotifications()) {
					val text = intent.getStringExtra(EXTRA_STATUS)
						?: getString(R.string.upload_notification_text)
					val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
					nm.notify(NOTIFICATION_ID, buildNotification(text))
				}
				START_NOT_STICKY
			}
			else -> {
				val text = intent?.getStringExtra(EXTRA_STATUS)
					?: getString(R.string.upload_notification_text)
				val notification = buildNotification(text)
				if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
					startForeground(
						NOTIFICATION_ID,
						notification,
						ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
					)
				} else {
					startForeground(NOTIFICATION_ID, notification)
				}
				running = true
				acquireLocks()
				START_STICKY
			}
		}
	}

	override fun onTimeout(startId: Int, fgsType: Int) {
		stopCleanly()
	}

	override fun onDestroy() {
		running = false
		releaseLocks()
		super.onDestroy()
	}

	private fun canPostNotifications(): Boolean {
		return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
			checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
			PackageManager.PERMISSION_GRANTED
	}

	private fun stopCleanly() {
		running = false
		releaseLocks()
		stopForeground(STOP_FOREGROUND_REMOVE)
		stopSelf()
	}

	private fun ensureChannel() {
		val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
		if (nm.getNotificationChannel(CHANNEL_ID) != null) return
		val channel = NotificationChannel(
			CHANNEL_ID,
			getString(R.string.upload_channel_name),
			NotificationManager.IMPORTANCE_LOW,
		).apply {
			setSound(null, null)
			enableVibration(false)
			setShowBadge(false)
		}
		nm.createNotificationChannel(channel)
	}

	private fun buildNotification(statusText: String): Notification {
		val openIntent = Intent(this, MainActivity::class.java).apply {
			flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
		}
		val pi = PendingIntent.getActivity(
			this,
			0,
			openIntent,
			PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
		)
		return Notification.Builder(this, CHANNEL_ID)
			.setSmallIcon(R.drawable.ic_upload)
			.setContentTitle(getString(R.string.upload_notification_title))
			.setContentText(statusText)
			.setOngoing(true)
			.setOnlyAlertOnce(true)
			.setCategory(Notification.CATEGORY_PROGRESS)
			.setContentIntent(pi)
			.build()
	}

	private fun acquireLocks() {
		try {
			if (wakeLock == null) {
				val pm = getSystemService(POWER_SERVICE) as PowerManager
				wakeLock = pm.newWakeLock(
					PowerManager.PARTIAL_WAKE_LOCK,
					"$packageName:UploadWakeLock",
				).apply {
					setReferenceCounted(false)
				}
			}
			if (wakeLock?.isHeld == false) {
				wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
			}
		} catch (_: SecurityException) {
			// Ignore if restricted by OEM
		} catch (_: IllegalStateException) {
			// Ignore if restricted by OEM
		}

		try {
			if (wifiLock == null) {
				val wm = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager
				@Suppress("DEPRECATION")
				val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
					WifiManager.WIFI_MODE_FULL_LOW_LATENCY
				} else {
					WifiManager.WIFI_MODE_FULL_HIGH_PERF
				}
				wifiLock = wm?.createWifiLock(mode, "$packageName:UploadWifiLock")?.apply {
					setReferenceCounted(false)
				}
			}
			if (wifiLock?.isHeld == false) {
				wifiLock?.acquire()
			}
		} catch (_: SecurityException) {
			// Ignore if restricted by OEM
		} catch (_: IllegalStateException) {
			// Ignore if restricted by OEM
		}
	}

	private fun releaseLocks() {
		try {
			if (wakeLock?.isHeld == true) wakeLock?.release()
		} catch (_: IllegalStateException) {
			// Already released
		}
		wakeLock = null

		try {
			if (wifiLock?.isHeld == true) wifiLock?.release()
		} catch (_: IllegalStateException) {
			// Already released
		}
		wifiLock = null
	}

	companion object {
		private const val CHANNEL_ID = "commons_uploads"
		private const val NOTIFICATION_ID = 1001
		private const val ACTION_START = "io.github.vitalyzdanevich.commonsuploader.START"
		private const val ACTION_UPDATE = "io.github.vitalyzdanevich.commonsuploader.UPDATE"
		private const val ACTION_STOP = "io.github.vitalyzdanevich.commonsuploader.STOP"
		private const val EXTRA_STATUS = "status"
		private const val WAKE_LOCK_TIMEOUT_MS = 6L * 60L * 60L * 1000L

		@Volatile
		private var running = false

		fun start(context: Context, status: String? = null) {
			val intent = Intent(context, UploadForegroundService::class.java).apply {
				action = ACTION_START
				if (status != null) putExtra(EXTRA_STATUS, status)
			}
			try {
				context.startForegroundService(intent)
			} catch (_: IllegalStateException) {
				// Ignore ForegroundServiceStartNotAllowedException if already backgrounded
			} catch (_: SecurityException) {
				// Ignore if foreground service permission is restricted
			}
		}

		fun updateStatus(context: Context, status: String) {
			if (!running) return
			val intent = Intent(context, UploadForegroundService::class.java).apply {
				action = ACTION_UPDATE
				putExtra(EXTRA_STATUS, status)
			}
			try {
				context.startService(intent)
			} catch (_: IllegalStateException) {
				// Ignore if app is in a restricted background state
			}
		}

		fun stop(context: Context) {
			if (!running) return
			val intent = Intent(context, UploadForegroundService::class.java).apply {
				action = ACTION_STOP
			}
			try {
				context.startService(intent)
			} catch (_: IllegalStateException) {
				context.stopService(Intent(context, UploadForegroundService::class.java))
			}
		}
	}
}
