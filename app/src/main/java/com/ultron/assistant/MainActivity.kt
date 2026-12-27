package com.ultron.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.ultron.assistant.bridge.UltronJsBridge
import com.ultron.assistant.core.UltronDatabase
import com.ultron.assistant.core.UltronEvents
import com.ultron.assistant.core.UltronLogger
import com.ultron.assistant.service.UltronListeningService
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    @Volatile
    private var settingsUnlocked = false

    private val eventListener: (String, JSONObject) -> Unit = { event, payload ->
        val safeEvent = JSONObject.quote(event)
        val safePayload = payload.toString()
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(
                    "window.UltronUI && window.UltronUI.onNativeEvent($safeEvent, $safePayload);",
                    null
                )
            }
        }
    }

    private val traceListener: (UltronLogger.TraceEntry) -> Unit = { entry ->
        val obj = JSONObject().apply {
            put("time", entry.time)
            put("level", entry.level)
            put("tag", entry.tag)
            put("message", entry.message)
        }
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(
                    "window.UltronUI && window.UltronUI.onTrace($obj);",
                    null
                )
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.ultron_webview)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            // Privacy hardening: block any unintended external loading
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(UltronJsBridge(this), "UltronBridge")
        webView.loadUrl("file:///android_asset/ultron.html")

        UltronEvents.addListener(eventListener)
        UltronLogger.addListener(traceListener)

        requestNeededPermissions()
    }

    override fun onDestroy() {
        UltronEvents.removeListener(eventListener)
        UltronLogger.removeListener(traceListener)
        super.onDestroy()
    }

    fun isSettingsUnlocked(): Boolean = settingsUnlocked

    fun lockSettings() {
        settingsUnlocked = false
        UltronEvents.emit("settings_lock", JSONObject().put("unlocked", false))
    }

    fun promptFingerprintForSettings() {
        val manager = BiometricManager.from(this)
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL

        val canAuth = manager.canAuthenticate(authenticators)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            // If device has no lock/fingerprint hardware enrolled, allow fallback gracefully with trace note
            settingsUnlocked = true
            UltronLogger.warn("AUTH", "No biometric lock enrolled on device; opening Settings.")
            UltronEvents.emit("settings_lock", JSONObject().put("unlocked", true))
            return
        }

        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    settingsUnlocked = true
                    UltronLogger.security("AUTH", "Settings unlocked with fingerprint.")
                    UltronEvents.emit("settings_lock", JSONObject().put("unlocked", true))
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    settingsUnlocked = false
                    UltronEvents.emit("settings_lock", JSONObject().put("unlocked", false))
                    Toast.makeText(this@MainActivity, errString, Toast.LENGTH_SHORT).show()
                }
            }
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Ultron Settings")
            .setSubtitle("Verify your fingerprint to view privacy, ADB, voice, and unlock settings.")
            .setAllowedAuthenticators(authenticators)
            .build()
        prompt.authenticate(info)
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        val candidates = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.SEND_SMS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            candidates.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        for (perm in candidates) {
            if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
                needed.add(perm)
            }
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 9001)
        } else {
            maybeStartListeningService()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 9001) {
            maybeStartListeningService()
        }
    }

    private fun maybeStartListeningService() {
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val enabled = UltronApp.instance.db.getSetting(UltronDatabase.KEY_LISTENING_ENABLED, "true") == "true"
        if (hasMic && enabled && !UltronListeningService.isRunning) {
            UltronListeningService.start(this)
        }
    }
}
