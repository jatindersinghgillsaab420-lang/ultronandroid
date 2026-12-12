package com.ultron.assistant.bridge

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.content.ContextCompat
import com.ultron.assistant.service.UltronForegroundService
import org.json.JSONObject

/**
 * Safe @JavascriptInterface bridge exposed to the ULTRON WebView as `window.UltronAndroidBridge`.
 * Enforces Android 16 permission and foreground-only microphone rules before delegating to the OS.
 */
class UltronNativeBridge(
    private val activity: com.ultron.assistant.MainActivity,
    private val webView: WebView
) {

    init {
        UltronForegroundService.stateListener = { mode, active, detail ->
            emitEventToWeb(
                JSONObject().apply {
                    put("type", "service_state")
                    put("mode", mode)
                    put("active", active)
                    put("detail", detail)
                }
            )
        }
    }

    @JavascriptInterface
    fun getCapabilitiesJson(): String {
        val recordAudioGranted = ContextCompat.checkSelfPermission(
            activity,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val notificationsGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                activity,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val pm = activity.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
        val ignoringBatteryOptimizations = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && pm != null) {
            pm.isIgnoringBatteryOptimizations(activity.packageName)
        } else {
            true
        }

        val json = JSONObject().apply {
            put("bridgeVersion", "1.1.0-phase8")
            put("packageName", activity.packageName)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("targetSdk", 36)
            put("isAndroid16OrHigher", Build.VERSION.SDK_INT >= 36)
            put("recordAudioGranted", recordAudioGranted)
            put("notificationsGranted", notificationsGranted)
            put("foregroundServiceActive", UltronForegroundService.isRunning)
            put("foregroundServiceMode", UltronForegroundService.currentMode)
            put("dataSyncTimeoutHandled", true)
            put("ignoringBatteryOptimizations", ignoringBatteryOptimizations)
        }
        return json.toString()
    }

    @JavascriptInterface
    fun startSyncForegroundService(reason: String?): Boolean {
        val detail = reason?.take(120)?.takeIf { it.isNotBlank() }
            ?: "ULTRON Task & Sync Stability"
        // Prevent redundant foreground service restarts if already active in dataSync/microphone mode
        if (UltronForegroundService.isRunning &&
            (UltronForegroundService.currentMode == "dataSync" || UltronForegroundService.currentMode == "microphone")
        ) {
            return updateForegroundStatus("ULTRON 2.0 Sync Active", detail)
        }
        val intent = Intent(activity, UltronForegroundService::class.java).apply {
            action = UltronForegroundService.ACTION_START_DATA_SYNC
            putExtra(UltronForegroundService.EXTRA_TITLE, "ULTRON 2.0 Sync Active")
            putExtra(UltronForegroundService.EXTRA_DETAIL, detail)
            putExtra(UltronForegroundService.EXTRA_IS_FOREGROUND_APP, activity.isAppInForeground)
        }
        return try {
            ContextCompat.startForegroundService(activity, intent)
            true
        } catch (ex: RuntimeException) {
            emitEventToWeb(
                JSONObject().apply {
                    put("type", "service_error")
                    put("mode", "dataSync")
                    put("error", ex.message ?: "Foreground service start blocked")
                }
            )
            false
        }
    }

    @JavascriptInterface
    fun updateForegroundStatus(title: String?, detail: String?): Boolean {
        if (!UltronForegroundService.isRunning) {
            return false
        }
        val intent = Intent(activity, UltronForegroundService::class.java).apply {
            action = UltronForegroundService.ACTION_UPDATE_STATUS
            putExtra(UltronForegroundService.EXTRA_TITLE, title?.take(80) ?: "ULTRON 2.0 Active")
            putExtra(UltronForegroundService.EXTRA_DETAIL, detail?.take(140) ?: "Running")
            putExtra(UltronForegroundService.EXTRA_IS_FOREGROUND_APP, activity.isAppInForeground)
        }
        return try {
            ContextCompat.startForegroundService(activity, intent)
            true
        } catch (ex: RuntimeException) {
            emitEventToWeb(
                JSONObject().apply {
                    put("type", "service_error")
                    put("mode", UltronForegroundService.currentMode)
                    put("error", ex.message ?: "Status update failed")
                }
            )
            false
        }
    }

    @JavascriptInterface
    fun requestMicForegroundSession(): Boolean {
        // Android 14-16 forbids starting microphone foreground service from background
        if (!activity.isAppInForeground) {
            return false
        }
        val micGranted = ContextCompat.checkSelfPermission(
            activity,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            activity.requestUltronRuntimePermissions()
            return false
        }
        val intent = Intent(activity, UltronForegroundService::class.java).apply {
            action = UltronForegroundService.ACTION_START_FOREGROUND_VOICE
            putExtra(UltronForegroundService.EXTRA_TITLE, "ULTRON Voice Active")
            putExtra(UltronForegroundService.EXTRA_DETAIL, "Foreground microphone session")
            putExtra(UltronForegroundService.EXTRA_IS_FOREGROUND_APP, true)
        }
        return try {
            ContextCompat.startForegroundService(activity, intent)
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    @JavascriptInterface
    fun stopForegroundService(): Boolean {
        val intent = Intent(activity, UltronForegroundService::class.java).apply {
            action = UltronForegroundService.ACTION_STOP_SERVICE
        }
        return try {
            activity.startService(intent)
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    @JavascriptInterface
    fun requestRuntimePermissions(): Boolean {
        activity.requestUltronRuntimePermissions()
        return true
    }

    @JavascriptInterface
    fun openAppBatterySettings(): Boolean {
        return try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", activity.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    fun emitEventToWeb(payload: JSONObject) {
        val script = "window.dispatchEvent(new CustomEvent('ultron:native-event', { detail: $payload }));"
        webView.post {
            webView.evaluateJavascript(script, null)
        }
    }
}
