package com.ultron.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.ultron.assistant.bridge.UltronNativeBridge
import org.json.JSONObject

class MainActivity : ComponentActivity() {

    companion object {
        // Default ULTRON web entry; override cleanly via BuildConfig or intent if self-hosted
        private const val DEFAULT_APP_URL =
            "http://127.0.0.1:3000"
    }

    private lateinit var webView: WebView
    private var nativeBridge: UltronNativeBridge? = null

    @Volatile
    var isAppInForeground: Boolean = false
        private set

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        nativeBridge?.emitEventToWeb(
            JSONObject().apply {
                put("type", "permissions_result")
                put("recordAudio", results[Manifest.permission.RECORD_AUDIO] == true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    put("notifications", results[Manifest.permission.POST_NOTIFICATIONS] == true)
                }
            }
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
        }

        val bridge = UltronNativeBridge(this, webView)
        nativeBridge = bridge
        webView.addJavascriptInterface(bridge, "UltronAndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return true
                return scheme != "https" && scheme != "http"
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                val req = request ?: return
                val origin = req.origin?.toString().orEmpty()
                val trustedOrigin = origin.startsWith("https://") ||
                    origin.startsWith("http://localhost") ||
                    origin.startsWith("http://10.0.2.2")
                if (!trustedOrigin) {
                    req.deny()
                    return
                }

                val hasAudioPermission = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED

                val audioRequested = req.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                if (audioRequested && hasAudioPermission) {
                    req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else {
                    req.deny()
                }
            }
        }

        webView.loadUrl(DEFAULT_APP_URL)
    }

    override fun onResume() {
        super.onResume()
        isAppInForeground = true
        webView.onResume()
    }

    override fun onPause() {
        isAppInForeground = false
        webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        webView.removeJavascriptInterface("UltronAndroidBridge")
        webView.destroy()
        super.onDestroy()
    }

    fun requestUltronRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (needed.isNotEmpty()) {
            permissionsLauncher.launch(needed.toTypedArray())
        }
    }
}
