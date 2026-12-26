package com.ultron.assistant

import android.content.Intent
import android.os.Build
import android.webkit.JavascriptInterface
import org.json.JSONObject

/**
 * JavaScript bridge exposed to assets/ultron.html as `window.Ultron`.
 * Opening Settings from ANY button, menu, or chat command ALWAYS goes through
 * MainActivity's BIOMETRIC_STRONG fingerprint gate.
 */
class Bridge(private val activity: MainActivity) {

    @JavascriptInterface
    fun getSnapshot(): String = Events.snapshotJson()

    @JavascriptInterface
    fun getStatus(): String {
        val db = UltronDb.get(activity)
        val obj = JSONObject()
        obj.put("listening", UltronService.isListeningThreadAlive())
        obj.put("voiceEnrolled", db.hasOwnerProfile())
        obj.put("dictionaryCount", db.listWords().size)
        obj.put("hasApiKey", Prefs.getGeminiApiKey(activity).isNotEmpty())
        obj.put("phone1Set", Prefs.getPhone1AdbId(activity).isNotEmpty())
        obj.put("phone2Set", Prefs.getPhone2AdbId(activity).isNotEmpty())
        obj.put("preferredModel", Prefs.getPreferredModel(activity))
        obj.put("batteryExempt", activity.isIgnoringBatteryOptimizations())
        obj.put("accessibilityEnabled", UltronAccessibility.isEnabled())
        obj.put("fingerprintRequired", Prefs.isFingerprintRequiredForSettings(activity))
        obj.put("lowBattery", UltronService.isBatteryTooLow(activity))
        obj.put("mode", Events.currentMode.name)
        obj.put("modeLabel", Events.currentMode.label)
        obj.put("modeStatus", Events.currentMode.statusLine)
        obj.put("voicePitch", Prefs.getVoicePitch(activity).toDouble())
        obj.put("voiceRate", Prefs.getVoiceRate(activity).toDouble())
        obj.put("autoScroll", Prefs.isAutoScroll(activity))
        return obj.toString()
    }

    @JavascriptInterface
    fun toggleMode(modeName: String) {
        val requested = try {
            Events.Mode.valueOf(modeName.uppercase())
        } catch (_: Exception) {
            Events.Mode.NORMAL
        }
        val next = if (Events.currentMode == requested) Events.Mode.NORMAL else requested
        Prefs.setMode(activity, next)
        Events.setMode(next)
        Events.logStep("Action", "[${next.label}] Mode switched to ${next.label}", "ok")
    }

    @JavascriptInterface
    fun setVoicePitch(pitch: Float) {
        Prefs.setVoicePitch(activity, pitch)
        val intent = Intent(activity, UltronService::class.java).apply {
            action = UltronService.ACTION_APPLY_VOICE
        }
        activity.startService(intent)
        Events.logStep("Action", "Voice pitch set to ${"%.2f".format(Prefs.getVoicePitch(activity))}", "ok")
    }

    @JavascriptInterface
    fun setVoiceRate(rate: Float) {
        Prefs.setVoiceRate(activity, rate)
        val intent = Intent(activity, UltronService::class.java).apply {
            action = UltronService.ACTION_APPLY_VOICE
        }
        activity.startService(intent)
        Events.logStep("Action", "Voice speed set to ${"%.2f".format(Prefs.getVoiceRate(activity))}", "ok")
    }

    @JavascriptInterface
    fun testVoice() {
        val intent = Intent(activity, UltronService::class.java).apply {
            action = UltronService.ACTION_SPEAK
            putExtra("text", "Ultron online. Voice check complete.")
        }
        activity.startService(intent)
    }

    @JavascriptInterface
    fun setAutoScroll(enabled: Boolean) {
        Prefs.setAutoScroll(activity, enabled)
    }

    @JavascriptInterface
    fun startListening() {
        activity.runOnUiThread { activity.startUltronServiceFromUi() }
    }

    @JavascriptInterface
    fun stopListening() {
        val intent = Intent(activity, UltronService::class.java).apply {
            action = UltronService.ACTION_STOP
        }
        activity.startService(intent)
    }

    @JavascriptInterface
    fun toggleListening() {
        if (UltronService.isListeningThreadAlive()) {
            stopListening()
        } else {
            startListening()
        }
    }

    @JavascriptInterface
    fun sendText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val intent = Intent(activity, UltronService::class.java).apply {
            action = UltronService.ACTION_HANDLE_TEXT
            putExtra("text", clean)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            activity.startForegroundService(intent)
        } else {
            activity.startService(intent)
        }
    }

    /** Gear icon, menu icon, Settings tab, or voice command: ALWAYS enforces fingerprint check. */
    @JavascriptInterface
    fun openSettings() {
        activity.runOnUiThread { activity.openSettingsWithBiometric() }
    }

    @JavascriptInterface
    fun confirmPending(id: String) {
        val intent = Intent(activity, UltronService::class.java).apply {
            action = UltronService.ACTION_CONFIRM_PENDING
            putExtra("id", id)
        }
        activity.startService(intent)
    }

    @JavascriptInterface
    fun cancelPending() {
        Router.cancelPending(null)
    }

    @JavascriptInterface
    fun openBatterySettings() {
        activity.runOnUiThread { activity.openBatteryExemptionSettings() }
    }

    @JavascriptInterface
    fun getDictionary(): String = UltronDb.get(activity).dictionaryJson()

    @JavascriptInterface
    fun addWord(word: String): Boolean = UltronDb.get(activity).addWord(word)

    @JavascriptInterface
    fun removeWord(word: String): Boolean = UltronDb.get(activity).removeWord(word)

    @JavascriptInterface
    fun clearSteps() {
        Events.clearSteps()
    }
}
