package com.ultron.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.lang.ref.WeakReference

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var prefs: UltronPrefs
    private lateinit var biometricGate: BiometricGate
    private var missingKeySpoken = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            UltronService.start(this)
            UltronService.scheduleWatchdog(this)
            maybePromptBatteryOptimization()
        } else {
            PipelineTraceBus.log(
                TraceCategory.SECURITY,
                "Microphone permission denied; listening paused",
                prefs.currentMode
            )
            pushToJs("window.ultronToast && window.ultronToast('Allow microphone permission so Ultron can listen.');")
        }
    }

    private val traceListener: (TraceEvent) -> Unit = { event ->
        val json = event.toJson().toString()
        pushToJs("window.onUltronTrace && window.onUltronTrace($json);")
    }

    private val chatListener: (String, String, String, Long) -> Unit = { role, text, mode, ts ->
        val json = JSONObject()
            .put("role", role)
            .put("text", text)
            .put("mode", mode)
            .put("timestamp", ts)
            .toString()
        pushToJs("window.onUltronChat && window.onUltronChat($json);")
    }

    private val stateListener: (String, String, Float) -> Unit = { state, status, amp ->
        val json = JSONObject()
            .put("state", state)
            .put("status", status)
            .put("amplitude", amp.toDouble())
            .toString()
        pushToJs("window.onUltronState && window.onUltronState($json);")
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        currentRef = WeakReference(this)
        prefs = UltronPrefs(this)
        biometricGate = BiometricGate(this)

        window.statusBarColor = Color.parseColor("#050507")
        window.navigationBarColor = Color.parseColor("#050507")

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#050507"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pushToJs("window.onUltronReady && window.onUltronReady();")
                    if (!missingKeySpoken && prefs.geminiApiKey.isBlank()) {
                        missingKeySpoken = true
                        TtsManager.getInstance(this@MainActivity)
                            .speak("Add your Gemini key in Ultron Settings.", flush = true)
                        PipelineTraceBus.log(
                            TraceCategory.SECURITY,
                            "Add your Gemini key in Ultron Settings.",
                            prefs.currentMode
                        )
                    }
                }
            }
            addJavascriptInterface(
                UltronBridge(
                    activity = this@MainActivity,
                    onRequestOpenSettings = { openSettingsWithBiometricCheck() },
                    onStartListeningService = { requestPermissionsAndStartService() },
                    onStopListeningService = { stopService(Intent(this@MainActivity, UltronService::class.java)) },
                    onRequestBatteryExemption = { openBatteryExemption() },
                    onOpenAccessibilitySettings = {
                        try {
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        } catch (_: Exception) {
                        }
                    },
                    onOpenSecuritySettings = {
                        try {
                            startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                        } catch (_: Exception) {
                        }
                    }
                ),
                "UltronAndroid"
            )
        }

        setContentView(webView)
        webView.loadUrl("file:///android_asset/ultron.html")

        PipelineTraceBus.addTraceListener(traceListener)
        PipelineTraceBus.addChatListener(chatListener)
        PipelineTraceBus.addStateListener(stateListener)

        requestPermissionsAndStartService()
    }

    override fun onResume() {
        super.onResume()
        isInForeground = true
        currentRef = WeakReference(this)
        pushModeUpdate(prefs.currentMode)
    }

    override fun onPause() {
        isInForeground = false
        super.onPause()
    }

    override fun onDestroy() {
        PipelineTraceBus.removeTraceListener(traceListener)
        PipelineTraceBus.removeChatListener(chatListener)
        PipelineTraceBus.removeStateListener(stateListener)
        webView.removeJavascriptInterface("UltronAndroid")
        webView.destroy()
        if (currentRef?.get() === this) currentRef = null
        super.onDestroy()
    }

    private fun openSettingsWithBiometricCheck() {
        biometricGate.verifyAndOpenSettings(
            onSuccess = {
                pushToJs("window.onUltronOpenSettings && window.onUltronOpenSettings();")
            },
            onError = { message ->
                val safe = JSONObject.quote(message)
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                pushToJs("window.ultronToast && window.ultronToast($safe);")
            }
        )
    }

    private fun requestPermissionsAndStartService() {
        val needed = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            UltronService.start(this)
            UltronService.scheduleWatchdog(this)
            maybePromptBatteryOptimization()
        }
    }

    private fun maybePromptBatteryOptimization() {
        if (prefs.batteryPromptShown) return
        prefs.batteryPromptShown = true
        openBatteryExemption()
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryExemption() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
                PipelineTraceBus.log(
                    TraceCategory.BATTERY,
                    "Opened battery optimisation exemption screen",
                    prefs.currentMode
                )
            } else {
                val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                startActivity(intent)
            }
        } catch (_: Exception) {
            try {
                val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
                startActivity(fallback)
            } catch (_: Exception) {
            }
        }
    }

    private fun pushToJs(script: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    companion object {
        @Volatile
        var isInForeground: Boolean = false
            private set

        private var currentRef: WeakReference<MainActivity>? = null

        fun requestBiometricSettingsOpen() {
            currentRef?.get()?.runOnUiThread {
                currentRef?.get()?.openSettingsWithBiometricCheck()
            }
        }

        fun pushModeUpdate(mode: UltronMode) {
            val json = JSONObject()
                .put("mode", mode.id)
                .put("label", mode.label)
                .put("status", mode.statusText)
                .toString()
            currentRef?.get()?.pushToJs("window.onUltronMode && window.onUltronMode($json);")
        }

        fun pushEnrollmentStatus(count: Int, done: Boolean, summary: String) {
            val json = JSONObject()
                .put("count", count)
                .put("required", VoiceProfileManager.REQUIRED_ENROLLMENT_SAMPLES)
                .put("done", done)
                .put("summary", summary)
                .toString()
            currentRef?.get()?.pushToJs("window.onUltronEnroll && window.onUltronEnroll($json);")
        }
    }
}
