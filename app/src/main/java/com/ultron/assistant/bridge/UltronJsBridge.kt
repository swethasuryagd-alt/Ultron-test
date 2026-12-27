package com.ultron.assistant.bridge

import android.content.Intent
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import com.ultron.assistant.MainActivity
import com.ultron.assistant.UltronApp
import com.ultron.assistant.camera.CameraActivity
import com.ultron.assistant.core.UltronDatabase
import com.ultron.assistant.core.UltronEvents
import com.ultron.assistant.core.UltronLogger
import com.ultron.assistant.service.UltronAccessibilityService
import com.ultron.assistant.service.UltronListeningService
import com.ultron.assistant.service.UltronNotificationListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Typed JavaScript interface exposed as window.UltronBridge in assets/ultron.html.
 * Sensitive Settings operations require fingerprint unlock in MainActivity.
 */
class UltronJsBridge(private val activity: MainActivity) {

    private val db: UltronDatabase get() = UltronApp.instance.db

    @JavascriptInterface
    fun getStatusJson(): String {
        val svc = UltronListeningService.instance
        val shizukuRunning = svc?.shell?.isShizukuRunning() ?: false
        val shizukuPerm = svc?.shell?.hasShizukuPermission() ?: false
        val obj = JSONObject().apply {
            put("listening", UltronListeningService.isRunning)
            put("voiceEnrolled", db.isVoiceEnrolled())
            put("voiceSamples", db.getVoiceSamples().size)
            put("settingsUnlocked", activity.isSettingsUnlocked())
            put("shizukuRunning", shizukuRunning)
            put("shizukuPermission", shizukuPerm)
            put("accessibilityEnabled", UltronAccessibilityService.instance != null)
            put("notificationEnabled", UltronNotificationListener.instance != null)
            put("hasApiKey", db.getGeminiApiKey().isNotEmpty())
            put("allowMediaToGemini", db.isMediaToGeminiAllowed())
            put("hasUnlockPattern", db.hasUnlockPattern())
            put("ownerName", db.getSetting(UltronDatabase.KEY_OWNER_NAME, "Surya"))
            put("voiceThreshold", db.getSetting(UltronDatabase.KEY_VOICE_THRESHOLD, "0.78").toDoubleOrNull() ?: 0.78)
            put("adbPhone1", db.getAdbSlot(1))
            put("adbPhone2", db.getAdbSlot(2))
            put("adbPhone3", db.getAdbSlot(3))
            put("unlockBounds", db.getSetting(UltronDatabase.KEY_UNLOCK_BOUNDS, "{}"))
        }
        return obj.toString()
    }

    @JavascriptInterface
    fun requestSettingsUnlock() {
        activity.runOnUiThread { activity.promptFingerprintForSettings() }
    }

    @JavascriptInterface
    fun lockSettings() {
        activity.runOnUiThread { activity.lockSettings() }
    }

    @JavascriptInterface
    fun sendTextCommand(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        UltronEvents.emitChat("owner", clean)
        val svc = UltronListeningService.instance
        if (svc == null) {
            UltronListeningService.start(activity)
            UltronEvents.emitChat("ultron", "Starting background service now. Please send that again in a moment.")
            return
        }
        svc.commands.processCommandAsync(clean, fromVoice = false) { outcome ->
            activity.runOnUiThread {
                if (outcome.openCamera) CameraActivity.launch(activity, forQuestion = false)
                else if (outcome.capturePhotoForQuestion) CameraActivity.launch(activity, forQuestion = true)
                if (outcome.stopListening) UltronListeningService.stop(activity)
            }
        }
    }

    @JavascriptInterface
    fun cancelPending() {
        val msg = UltronListeningService.instance?.commands?.cancelPending() ?: "Cancelled."
        UltronEvents.emitChat("ultron", msg)
    }

    @JavascriptInterface
    fun toggleListening(enable: Boolean) {
        if (enable) UltronListeningService.start(activity)
        else UltronListeningService.stop(activity)
    }

    @JavascriptInterface
    fun startEnrolment() {
        if (!activity.isSettingsUnlocked()) return
        val svc = UltronListeningService.instance
        if (svc == null) {
            UltronListeningService.start(activity)
            UltronEvents.emitEnrolProgress(0, 5, "Starting microphone service... tap Re-enrol again.")
            return
        }
        svc.startEnrolment()
    }

    @JavascriptInterface
    fun cancelEnrolment() {
        UltronListeningService.instance?.cancelEnrolment()
    }

    @JavascriptInterface
    fun setAllowMediaToGemini(allowed: Boolean) {
        if (!activity.isSettingsUnlocked()) return
        db.setMediaToGeminiAllowed(allowed)
        UltronLogger.log("PRIV", "Allow photos/screen text to Gemini set to $allowed.")
    }

    @JavascriptInterface
    fun saveGeminiApiKey(key: String) {
        if (!activity.isSettingsUnlocked()) return
        db.setGeminiApiKey(key)
        UltronLogger.security("CFG", "Gemini API key updated locally (encrypted).")
    }

    @JavascriptInterface
    fun saveOwnerName(name: String) {
        if (!activity.isSettingsUnlocked()) return
        db.setSetting(UltronDatabase.KEY_OWNER_NAME, name.trim().ifEmpty { "Surya" })
    }

    @JavascriptInterface
    fun saveVoiceThreshold(threshold: Double) {
        if (!activity.isSettingsUnlocked()) return
        val clamped = threshold.coerceIn(0.60, 0.92)
        db.setSetting(UltronDatabase.KEY_VOICE_THRESHOLD, "%.2f".format(clamped))
        UltronLogger.log("VOICE", "Sensitivity threshold updated to ${"%.2f".format(clamped)}.")
    }

    @JavascriptInterface
    fun saveAdbSlots(phone1: String, phone2: String, phone3: String) {
        if (!activity.isSettingsUnlocked()) return
        db.setAdbSlot(1, phone1)
        db.setAdbSlot(2, phone2)
        db.setAdbSlot(3, phone3)
        UltronLogger.log("ADB", "Saved Phone 1/2/3 ADB slot IDs.")
    }

    @JavascriptInterface
    fun checkAdbStatusesJson(): String {
        val svc = UltronListeningService.instance
        val obj = JSONObject().apply {
            put("phone1", svc?.shell?.checkSlotStatus(1) ?: false)
            put("phone2", svc?.shell?.checkSlotStatus(2) ?: false)
            put("phone3", svc?.shell?.checkSlotStatus(3) ?: false)
            put("shizukuRunning", svc?.shell?.isShizukuRunning() ?: false)
            put("shizukuPermission", svc?.shell?.hasShizukuPermission() ?: false)
        }
        return obj.toString()
    }

    @JavascriptInterface
    fun requestShizukuPermission() {
        UltronListeningService.instance?.shell?.requestShizukuPermission()
    }

    // ---- 9-dot pattern unlock storage (fingerprint-gated, encrypted via Keystore, never logged) ----
    @JavascriptInterface
    fun saveUnlockPattern(dotsCsv: String): Boolean {
        if (!activity.isSettingsUnlocked()) return false
        val dots = dotsCsv.split(",")
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1..9 }
            .distinct()
        if (dots.size < 4) return false
        db.saveUnlockPattern(dots)
        UltronLogger.security("UNLOCK", "9-dot unlock pattern saved locally (encrypted).")
        return true
    }

    @JavascriptInterface
    fun clearUnlockPattern() {
        if (!activity.isSettingsUnlocked()) return
        db.clearUnlockPattern()
        UltronLogger.security("UNLOCK", "9-dot unlock pattern cleared.")
    }

    @JavascriptInterface
    fun saveUnlockBoundsJson(boundsJson: String) {
        if (!activity.isSettingsUnlocked()) return
        db.setSetting(UltronDatabase.KEY_UNLOCK_BOUNDS, boundsJson)
    }

    // ---- Memory (rule 31) ----
    @JavascriptInterface
    fun getMemoriesJson(query: String): String {
        val arr = JSONArray()
        for (m in db.getMemories(query, limit = 150)) {
            arr.put(JSONObject().apply {
                put("id", m.id)
                put("role", m.role)
                put("text", m.text)
                put("dateLabel", m.dateLabel)
            })
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun clearMemories() {
        if (!activity.isSettingsUnlocked()) return
        db.clearMemories()
        UltronEvents.emitMemoryChanged()
        UltronLogger.log("MEM", "Local memory cleared by owner.")
    }

    // ---- Data Sent Log (rule 4) ----
    @JavascriptInterface
    fun getDataSentJson(): String {
        val arr = JSONArray()
        for (e in db.getDataSentLog(limit = 150)) {
            arr.put(JSONObject().apply {
                put("id", e.id)
                put("timeLabel", e.timeLabel)
                put("model", e.model)
                put("whatSent", e.whatSent)
                put("status", e.status)
            })
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun clearDataSentLog() {
        if (!activity.isSettingsUnlocked()) return
        db.clearDataSentLog()
        UltronEvents.emitDataSentChanged()
        UltronLogger.log("PRIV", "Data sent log cleared by owner.")
    }

    // ---- Sanitized Trace Log (rule 6) ----
    @JavascriptInterface
    fun getTraceJson(): String {
        val arr = JSONArray()
        for (t in UltronLogger.allEntries()) {
            arr.put(JSONObject().apply {
                put("time", t.time)
                put("level", t.level)
                put("tag", t.tag)
                put("message", t.message)
            })
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun clearTrace() {
        UltronLogger.clear()
    }

    // ---- Camera & Photo Editing (rules 28, 29, 30) ----
    @JavascriptInterface
    fun openCamera(forQuestion: Boolean) {
        activity.runOnUiThread { CameraActivity.launch(activity, forQuestion) }
    }

    @JavascriptInterface
    fun getLatestPhotoJson(): String {
        val latest = db.getLatestPhoto() ?: return "{}"
        val file = File(latest.filePath)
        if (!file.exists()) return "{}"
        val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
        return JSONObject().apply {
            put("path", latest.filePath)
            put("base64", b64)
            put("note", latest.note)
        }.toString()
    }

    @JavascriptInterface
    fun saveEditedPhotoBase64(dataUrlOrBase64: String): Boolean {
        return try {
            val raw = dataUrlOrBase64.substringAfter("base64,", dataUrlOrBase64)
            val bytes = Base64.decode(raw, Base64.DEFAULT)
            val dir = File(activity.filesDir, "photos").apply { mkdirs() }
            val outFile = File(dir, "ultron_edited_${System.currentTimeMillis()}.jpg")
            FileOutputStream(outFile).use { it.write(bytes) }
            db.savePhotoRecord(outFile.absolutePath, note = "Edited locally")
            UltronLogger.log("PHOTO", "Edited photo saved locally.")
            true
        } catch (_: Exception) {
            false
        }
    }

    @JavascriptInterface
    fun shareLatestPhotoToEditor(): Boolean {
        val latest = db.getLatestPhoto() ?: return false
        return UltronListeningService.instance?.commands?.shareToPhotoEditor(latest.filePath) ?: false
    }

    // ---- Android System Settings shortcuts ----
    @JavascriptInterface
    fun openAccessibilitySettings() {
        activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    @JavascriptInterface
    fun openNotificationListenerSettings() {
        activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
