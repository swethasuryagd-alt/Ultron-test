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
        return obj.toString()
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

    /** Gear icon, menu icon, or chat button: ALWAYS enforces fingerprint check. */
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
