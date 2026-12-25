package com.ultron.app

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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity(), UltronService.UiListener {

    private lateinit var webView: WebView
    private var pageReady = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micOk = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micOk) {
            UltronService.setBackgroundListeningEnabled(this, true)
            UltronService.start(this, UltronService.ACTION_START)
        } else {
            UltronService.updateStatus("Mic permission denied", listening = false)
        }
        pushEvent("snapshot", UltronService.buildStateSnapshot(this))
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#07070A")
        window.navigationBarColor = Color.parseColor("#07070A")

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#07070A"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

            addJavascriptInterface(Bridge(this@MainActivity), "UltronBridge")
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    return super.onConsoleMessage(consoleMessage)
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pageReady = true
                    pushEvent("snapshot", UltronService.buildStateSnapshot(this@MainActivity))
                }
            }
        }
        setContentView(webView)
        webView.loadUrl("file:///android_asset/ultron.html")

        UltronService.addListener(this)
        requestInitialPermissionsAndStart()
    }

    override fun onResume() {
        super.onResume()
        if (pageReady) {
            pushEvent("snapshot", UltronService.buildStateSnapshot(this))
        }
    }

    override fun onDestroy() {
        UltronService.removeListener(this)
        try {
            webView.removeJavascriptInterface("UltronBridge")
            webView.destroy()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (this::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    override fun onEvent(type: String, payload: JSONObject) {
        pushEvent(type, payload)
    }

    fun pushEvent(type: String, payload: JSONObject) {
        if (!pageReady || !this::webView.isInitialized) return
        val quotedType = JSONObject.quote(type)
        val payloadJson = payload.toString()
        runOnUiThread {
            try {
                webView.evaluateJavascript(
                    "if (window.onUltronEvent) { window.onUltronEvent($quotedType, $payloadJson); }",
                    null
                )
            } catch (_: Exception) {
            }
        }
    }

    fun ensureMicAndStartService() {
        val micGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            requestInitialPermissionsAndStart()
            return
        }
        UltronService.setBackgroundListeningEnabled(this, true)
        UltronService.start(this, UltronService.ACTION_START)
    }

    fun toggleListeningFromUi() {
        val micGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            requestInitialPermissionsAndStart()
            return
        }
        if (UltronService.instance == null) {
            UltronService.setBackgroundListeningEnabled(this, true)
            UltronService.start(this, UltronService.ACTION_START)
        } else {
            UltronService.start(this, UltronService.ACTION_TOGGLE_LISTEN)
        }
    }

    private fun requestInitialPermissionsAndStart() {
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
            permLauncher.launch(needed.toTypedArray())
        } else if (UltronService.isBackgroundListeningEnabled(this)) {
            UltronService.start(this, UltronService.ACTION_START)
        }
        promptIgnoreBatteryOptimizationOnce()
    }

    private fun promptIgnoreBatteryOptimizationOnce() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val sp = getSharedPreferences("ultron_ui_flags", MODE_PRIVATE)
                if (!sp.getBoolean("asked_battery_opt", false)) {
                    sp.edit().putBoolean("asked_battery_opt", true).apply()
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                }
            }
        } catch (_: Exception) {
        }
    }
}
