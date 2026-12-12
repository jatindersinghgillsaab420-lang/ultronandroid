package com.ultron.assistant.service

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
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.ultron.assistant.MainActivity
import com.ultron.assistant.R

/**
 * Android 16 (API 36) compliant Foreground Service for ULTRON 2.0.
 *
 * Rules enforced:
 * - Uses FOREGROUND_SERVICE_TYPE_DATA_SYNC for active tasks, SSE/Firebase sync, and Whisper downloads.
 * - Uses FOREGROUND_SERVICE_TYPE_MICROPHONE ONLY when requested from an active foreground UI session
 *   and RECORD_AUDIO permission is already granted (never background always-on mic).
 * - Implements onTimeout(startId, fgsType) per Android 15/16 (API 35/36) dataSync 6-hour limit so the
 *   service shuts down gracefully via stopSelf() without triggering RemoteServiceException / ANR.
 */
class UltronForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "ultron_stability_channel"
        const val NOTIFICATION_ID = 2008

        const val ACTION_START_DATA_SYNC = "com.ultron.assistant.action.START_DATA_SYNC"
        const val ACTION_START_FOREGROUND_VOICE = "com.ultron.assistant.action.START_FOREGROUND_VOICE"
        const val ACTION_UPDATE_STATUS = "com.ultron.assistant.action.UPDATE_STATUS"
        const val ACTION_STOP_SERVICE = "com.ultron.assistant.action.STOP_SERVICE"

        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_DETAIL = "extra_detail"
        const val EXTRA_IS_FOREGROUND_APP = "extra_is_foreground_app"

        private const val WAKE_LOCK_TAG = "ULTRON::StabilityWakeLock"
        private const val MAX_WAKELOCK_MS = 10 * 60 * 1000L

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var currentMode: String = "none"
            private set

        @Volatile
        var stateListener: ((mode: String, active: Boolean, detail: String) -> Unit)? = null
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_DATA_SYNC
        if (action == ACTION_STOP_SERVICE) {
            shutdownGracefully("none", "ULTRON background service stopped by user", startId)
            return START_NOT_STICKY
        }

        val title = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }
            ?: "ULTRON 2.0 Active"
        val detail = intent?.getStringExtra(EXTRA_DETAIL)?.takeIf { it.isNotBlank() }
            ?: "Task sync and session stability active"
        val isForegroundApp = intent?.getBooleanExtra(EXTRA_IS_FOREGROUND_APP, false) == true

        val wantsMic = action == ACTION_START_FOREGROUND_VOICE &&
            isForegroundApp &&
            hasRecordAudioPermission()

        val notification = buildNotification(title, detail)

        if (action == ACTION_UPDATE_STATUS && isRunning) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, notification)
            stateListener?.invoke(currentMode, true, detail)
            return START_NOT_STICKY
        }

        val resolvedType = resolveForegroundServiceType(wantsMic)

        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, resolvedType)
            isRunning = true
            currentMode = if (wantsMic) "microphone" else "dataSync"
            acquireBoundedWakeLock()
            stateListener?.invoke(currentMode, true, detail)
        } catch (_: SecurityException) {
            // Fall back cleanly if OS denies microphone foreground elevation
            shutdownGracefully("none", "Foreground service restricted by system", startId)
            return START_NOT_STICKY
        } catch (_: IllegalStateException) {
            shutdownGracefully("none", "Foreground service start blocked from background", startId)
            return START_NOT_STICKY
        }

        return START_NOT_STICKY
    }

    /**
     * Required on Android 15 / Android 16 (API 35/36) for dataSync foreground services
     * once the system's 6-hour/24h window budget is exhausted.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        shutdownGracefully(
            "timeout_stopped",
            "Android dataSync time limit reached; safely paused via onTimeout()",
            startId
        )
    }

    @Deprecated("Compatibility override for Android 14 (API 34)")
    override fun onTimeout(startId: Int) {
        shutdownGracefully(
            "timeout_stopped",
            "Foreground service timeout reached; safely stopped",
            startId
        )
    }

    override fun onDestroy() {
        releaseWakeLock()
        isRunning = false
        if (currentMode != "timeout_stopped") {
            currentMode = "none"
        }
        stateListener?.invoke(currentMode, false, "Service destroyed")
        super.onDestroy()
    }

    private fun resolveForegroundServiceType(includeMicrophone: Boolean): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return 0
        }
        if (includeMicrophone && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.ultron_fgs_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = getString(R.string.ultron_fgs_channel_desc)
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(title: String, detail: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, UltronForegroundService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPendingIntent)
            .build()
    }

    private fun acquireBoundedWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
            }
        }
        try {
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(MAX_WAKELOCK_MS)
            }
        } catch (_: SecurityException) {
            // Wake lock optional; do not crash service
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: RuntimeException) {
            // Ignore double-release
        }
    }

    private fun shutdownGracefully(mode: String, reason: String, startId: Int) {
        releaseWakeLock()
        isRunning = false
        currentMode = mode
        stateListener?.invoke(mode, false, reason)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }
}
