package com.ultron.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject

/**
 * Main host activity displaying assets/ultron.html inside a WebView.
 * - Starts UltronService foreground microphone listener when permitted.
 * - Prompts for battery optimization exemption on first run.
 * - Enforces BIOMETRIC_STRONG fingerprint lock before opening Settings from ANY entry point.
 */
class MainActivity : AppCompatActivity(), Events.Listener {

    private lateinit var webView: WebView
    private var pageReady = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true || hasMicPermission()
        if (micGranted) {
            startUltronServiceFromUi()
        } else {
            Events.logStep("Permissions", "Microphone permission denied. Grant it to listen.", "error")
            Events.addChat("system", "Microphone permission is required for Ultron to listen.")
        }
        maybeAskBatteryExemptionOnFirstRun()
        pushStatusToWeb()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.mediaPlaybackRequiresUserGesture = false
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pageReady = true
                    pushSnapshotToWeb()
                    pushStatusToWeb()
                }
            }
            addJavascriptInterface(Bridge(this@MainActivity), "Ultron")
        }
        setContentView(webView)
        webView.loadUrl("file:///android_asset/ultron.html")

        Events.addListener(this)
        requestInitialPermissions()
    }

    override fun onResume() {
        super.onResume()
        Events.isAppInForeground = true
        if (pageReady) {
            pushSnapshotToWeb()
            pushStatusToWeb()
        }
        if (hasMicPermission() && !Prefs.isListeningStoppedByUser(this) && !UltronService.isBatteryTooLow(this)) {
            BootReceiver.scheduleWatchdog(this)
            if (!UltronService.isListeningThreadAlive()) {
                startUltronServiceFromUi()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        Events.isAppInForeground = false
    }

    override fun onDestroy() {
        Events.removeListener(this)
        webView.destroy()
        super.onDestroy()
    }

    private fun requestInitialPermissions() {
        val needed = mutableListOf<String>()
        if (!hasMicPermission()) needed.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (!hasPerm(Manifest.permission.POST_NOTIFICATIONS)) needed.add(Manifest.permission.POST_NOTIFICATIONS)
            if (!hasPerm(Manifest.permission.READ_MEDIA_IMAGES)) needed.add(Manifest.permission.READ_MEDIA_IMAGES)
            if (!hasPerm(Manifest.permission.READ_MEDIA_VIDEO)) needed.add(Manifest.permission.READ_MEDIA_VIDEO)
            if (!hasPerm(Manifest.permission.READ_MEDIA_AUDIO)) needed.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            if (!hasPerm(Manifest.permission.READ_EXTERNAL_STORAGE)) needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (!hasPerm(Manifest.permission.READ_CONTACTS)) needed.add(Manifest.permission.READ_CONTACTS)
        if (!hasPerm(Manifest.permission.READ_PHONE_STATE)) needed.add(Manifest.permission.READ_PHONE_STATE)
        if (!hasPerm(Manifest.permission.ANSWER_PHONE_CALLS)) needed.add(Manifest.permission.ANSWER_PHONE_CALLS)
        if (!hasPerm(Manifest.permission.CALL_PHONE)) needed.add(Manifest.permission.CALL_PHONE)

        if (needed.isNotEmpty()) {
            permLauncher.launch(needed.toTypedArray())
        } else {
            startUltronServiceFromUi()
            maybeAskBatteryExemptionOnFirstRun()
        }
    }

    private fun maybeAskBatteryExemptionOnFirstRun() {
        if (!Prefs.isFirstRunDone(this)) {
            Prefs.setFirstRunDone(this, true)
            if (!isIgnoringBatteryOptimizations()) {
                openBatteryExemptionSettings()
            }
        }
    }

    fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    fun openBatteryExemptionSettings() {
        try {
            val intent = if (!isIgnoringBatteryOptimizations()) {
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "Open Android Battery Settings for Ultron.", Toast.LENGTH_LONG).show()
            }
        }
    }

    fun startUltronServiceFromUi() {
        if (!hasMicPermission()) {
            permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            return
        }
        BootReceiver.scheduleWatchdog(this)
        BootReceiver.startUltronService(this, "main_activity")
        pushStatusToWeb()
    }

    /** Single gated entry point for opening SettingsActivity. */
    fun openSettingsWithBiometric() {
        BiometricGate.promptToOpenSettings(
            activity = this,
            onAuthorized = {
                startActivity(Intent(this, SettingsActivity::class.java))
            },
            onDenied = { message ->
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                Events.logStep("Security", message, "warn")
                Events.addChat("system", message)
            }
        )
    }

    private fun hasMicPermission(): Boolean = hasPerm(Manifest.permission.RECORD_AUDIO)

    private fun hasPerm(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    // ----- Events.Listener forwarding to WebView -----

    override fun onState(state: Events.UiState, detail: String) {
        val payload = JSONObject()
            .put("state", state.name)
            .put("label", state.label)
            .put("detail", detail)
        evalJs("window.UltronUI && window.UltronUI.onState(${payload})")
    }

    override fun onMode(mode: Events.Mode) {
        val payload = JSONObject()
            .put("mode", mode.name)
            .put("modeLabel", mode.label)
            .put("modeStatus", mode.statusLine)
        evalJs("window.UltronUI && window.UltronUI.onMode(${payload})")
    }

    override fun onLevel(level: Float) {
        evalJs("window.UltronUI && window.UltronUI.onLevel($level)")
    }

    override fun onStep(step: Events.PipelineStep) {
        val payload = JSONObject()
            .put("stage", step.stage)
            .put("detail", step.detail)
            .put("status", step.status)
            .put("time", step.time)
        evalJs("window.UltronUI && window.UltronUI.onStep(${payload})")
    }

    override fun onChat(msg: Events.ChatMessage) {
        val payload = JSONObject()
            .put("role", msg.role)
            .put("text", msg.text)
            .put("time", msg.time)
        evalJs("window.UltronUI && window.UltronUI.onChat(${payload})")
    }

    override fun onAssistantStream(chunk: String, reset: Boolean) {
        val payload = JSONObject()
            .put("chunk", chunk)
            .put("reset", reset)
        evalJs("window.UltronUI && window.UltronUI.onStream(${payload})")
    }

    override fun onPending(pending: Events.PendingConfirmation?) {
        if (pending == null) {
            evalJs("window.UltronUI && window.UltronUI.onPending(null)")
        } else {
            val payload = JSONObject()
                .put("id", pending.id)
                .put("title", pending.title)
                .put("detail", pending.detail)
                .put("kind", pending.kind)
            evalJs("window.UltronUI && window.UltronUI.onPending(${payload})")
        }
    }

    override fun onOpenSettingsRequest() {
        runOnUiThread { openSettingsWithBiometric() }
    }

    private fun pushSnapshotToWeb() {
        evalJs("window.UltronUI && window.UltronUI.onSnapshot(${Events.snapshotJson()})")
    }

    private fun pushStatusToWeb() {
        val statusJson = Bridge(this).getStatus()
        evalJs("window.UltronUI && window.UltronUI.onStatus($statusJson)")
    }

    private fun evalJs(js: String) {
        if (!pageReady) return
        runOnUiThread {
            try {
                webView.evaluateJavascript(js, null)
            } catch (_: Exception) {
            }
        }
    }
}
