package com.ultron.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import com.ultron.assistant.bridge.UltronJsBridge
import com.ultron.assistant.voice.VoiceListeningService

class MainActivity : AppCompatActivity(), UltronApp.UiCallback {

    private lateinit var webView: WebView
    private lateinit var app: UltronApp

    @Volatile
    var isSettingsUnlocked: Boolean = false
        private set

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micOk = grants[Manifest.permission.RECORD_AUDIO] == true
        if (micOk) {
            VoiceListeningService.start(this)
            callJs("window.onUltronListenerState && window.onUltronListenerState('Listening (owner protected)');")
        } else {
            Toast.makeText(this, "Microphone permission is needed for listening.", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = UltronApp.instance
        app.uiCallback = this

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            mediaPlaybackRequiresUserGesture = false
        }

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    openUrlSafely(url)
                    return true
                }
                return false
            }
        }

        webView.addJavascriptInterface(UltronJsBridge(this, app), "UltronBridge")
        webView.loadUrl("file:///android_asset/ultron.html")

        requestStartupPermissions()
    }

    private fun requestStartupPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            micPermLauncher.launch(needed.toTypedArray())
        }
    }

    fun startListeningWithPermissionCheck() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            VoiceListeningService.start(this)
            callJs("window.onUltronListenerState && window.onUltronListenerState('Listening (owner protected)');")
        } else {
            micPermLauncher.launch(missing.toTypedArray())
        }
    }

    fun promptBiometricForSettings() {
        val bm = BiometricManager.from(this)
        val canAuth = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            // Do NOT bypass biometric lock silently; report clear reason.
            app.traceLogger.log("Security", "Settings blocked: BIOMETRIC_STRONG unavailable (code=$canAuth)")
            Toast.makeText(
                this,
                "Fingerprint (BIOMETRIC_STRONG) is required to open Ultron Settings. Enroll a fingerprint in Android Settings first.",
                Toast.LENGTH_LONG
            ).show()
            callJs("window.onSettingsAuthFailed && window.onSettingsAuthFailed('Enroll a strong fingerprint in Android Settings to unlock Ultron Settings.');")
            return
        }

        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    isSettingsUnlocked = true
                    app.traceLogger.log("Security", "Settings unlocked via BIOMETRIC_STRONG")
                    callJs("window.onSettingsUnlocked && window.onSettingsUnlocked();")
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    isSettingsUnlocked = false
                    app.traceLogger.log("Security", "Settings auth cancelled/failed (code=$errorCode)")
                    callJs("window.onSettingsAuthFailed && window.onSettingsAuthFailed('Authentication required for Settings.');")
                }

                override fun onAuthenticationFailed() {
                    super.onAuthenticationFailed()
                    app.traceLogger.log("Security", "Settings fingerprint mismatch")
                }
            }
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Ultron Settings")
            .setSubtitle("Fingerprint required to access owner settings")
            .setNegativeButtonText("Cancel")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()

        prompt.authenticate(info)
    }

    fun lockSettings() {
        isSettingsUnlocked = false
        callJs("window.onSettingsLocked && window.onSettingsLocked();")
    }

    fun openUrlSafely(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            Toast.makeText(this, "Could not open link.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun callJs(script: String) {
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    override fun onChatRefresh() = callJs("window.refreshChat && window.refreshChat();")
    override fun onTasksRefresh() = callJs("window.refreshTasks && window.refreshTasks();")
    override fun onTraceRefresh() = callJs("window.refreshTrace && window.refreshTrace();")
    override fun onDataChanged(section: String) =
        callJs("window.onUltronDataChanged && window.onUltronDataChanged('$section');")

    override fun onListenerState(status: String) {
        val safe = status.replace("'", "\\'")
        callJs("window.onUltronListenerState && window.onUltronListenerState('$safe');")
    }

    override fun onPendingConfirmation(prompt: String?) {
        if (prompt == null) {
            callJs("window.onPendingConfirmation && window.onPendingConfirmation('');")
        } else {
            val safe = prompt.replace("'", "\\'").replace("\n", " ")
            callJs("window.onPendingConfirmation && window.onPendingConfirmation('$safe');")
        }
    }

    override fun onRequestBiometricSettings() = runOnUiThread { promptBiometricForSettings() }
    override fun onOpenUrl(url: String) = runOnUiThread { openUrlSafely(url) }

    override fun onPause() {
        super.onPause()
        // Re-lock Settings whenever user leaves Ultron for owner privacy
        isSettingsUnlocked = false
    }

    override fun onDestroy() {
        if (app.uiCallback === this) app.uiCallback = null
        webView.destroy()
        super.onDestroy()
    }
}
