package com.ultron.assistant.bridge

import android.content.Intent
import android.provider.Settings
import android.webkit.JavascriptInterface
import com.ultron.assistant.MainActivity
import com.ultron.assistant.UltronApp
import com.ultron.assistant.core.EmergencyWipeManager
import com.ultron.assistant.data.db.DeviceSettingEntity
import com.ultron.assistant.data.db.MemoryEntity
import com.ultron.assistant.system.ShizukuBridge
import com.ultron.assistant.system.TermuxFallback
import com.ultron.assistant.system.UltronAccessibilityService
import com.ultron.assistant.system.UltronNotificationListener
import com.ultron.assistant.voice.SpeakerVerifier
import com.ultron.assistant.voice.VoiceListeningService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * Strictly typed JavaScript bridge for assets/ultron.html.
 * SECURITY RULE: NEVER exposes arbitrary shell execution to JavaScript.
 */
class UltronJsBridge(
    private val activity: MainActivity,
    private val app: UltronApp
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val enrollmentClips = mutableListOf<ShortArray>()

    @JavascriptInterface
    fun sendCommand(text: String) {
        app.handleCommand(text, source = "text", heardAtMs = System.currentTimeMillis())
    }

    @JavascriptInterface
    fun setMode(mode: String) {
        val valid = setOf("NORMAL", "GAME", "CLASS", "PROFESSIONAL", "FRIEND")
        app.currentMode = if (mode.uppercase() in valid) mode.uppercase() else "NORMAL"
        app.traceLogger.log("Action", "Mode switched to ${app.currentMode}")
    }

    @JavascriptInterface
    fun requestSettingsAccess() {
        activity.runOnUiThread {
            activity.promptBiometricForSettings()
        }
    }

    @JavascriptInterface
    fun toggleListening(): String {
        return if (VoiceListeningService.isRunning) {
            VoiceListeningService.stop(activity)
            "STOPPED"
        } else {
            activity.runOnUiThread { activity.startListeningWithPermissionCheck() }
            "STARTING"
        }
    }

    @JavascriptInterface
    fun stopSpeaking() {
        app.voiceSpeaker.stopSpeaking()
    }

    @JavascriptInterface
    fun setMuted(muted: Boolean) {
        if (muted) app.voiceSpeaker.mute() else app.voiceSpeaker.unmute()
    }

    @JavascriptInterface
    fun isMuted(): Boolean = app.voiceSpeaker.isMuted

    @JavascriptInterface
    fun confirmPending(accepted: Boolean) {
        app.handleCommand(if (accepted) "yes" else "no", source = "confirm")
    }

    @JavascriptInterface
    fun openCamera(mode: String) {
        val allowed = setOf("preview", "objects", "object_report", "page_ocr", "what_is_this")
        app.openCamera(if (mode in allowed) mode else "preview")
    }

    @JavascriptInterface
    fun openGallery(mode: String) {
        val allowed = setOf("browse", "find", "best_photo")
        app.openGallery(if (mode in allowed) mode else "browse")
    }

    @JavascriptInterface
    fun openExternalUrl(url: String) {
        if (url.startsWith("https://") || url.startsWith("http://")) {
            activity.openUrlSafely(url)
        }
    }

    @JavascriptInterface
    fun getChatMessages(): String = runBlocking(Dispatchers.IO) {
        val rows = app.database.dao().getRecentConversations(80).reversed()
        val arr = JSONArray()
        rows.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("role", it.role)
                    .put("text", it.text)
                    .put("timestamp", it.timestamp)
                    .put("links", try { JSONArray(it.linksJson) } catch (_: Exception) { JSONArray() })
                    .put("photoPath", it.photoPath ?: "")
                    .put("mode", it.mode)
            )
        }
        arr.toString()
    }

    @JavascriptInterface
    fun getTasks(): String = runBlocking(Dispatchers.IO) {
        val rows = app.database.dao().getTasks(80)
        val arr = JSONArray()
        rows.forEach {
            arr.put(
                JSONObject()
                    .put("taskId", it.taskId)
                    .put("command", it.command)
                    .put("category", it.category)
                    .put("status", it.status)
                    .put("resultSummary", it.resultSummary)
                    .put("createdAt", it.createdAt)
                    .put("finishedAt", it.finishedAt ?: 0L)
            )
        }
        arr.toString()
    }

    @JavascriptInterface
    fun cancelTask(taskId: String): Boolean = app.taskManager.cancel(taskId)

    @JavascriptInterface
    fun getNotifications(): String = runBlocking(Dispatchers.IO) {
        val rows = app.database.dao().getNotifications(80)
        val arr = JSONArray()
        rows.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("notifKey", it.notifKey)
                    .put("appLabel", it.appLabel)
                    .put("sender", it.sender)
                    .put("preview", it.preview)
                    .put("timestamp", it.timestamp)
                    .put("unread", it.unread)
                    .put("canReply", it.canReply)
            )
        }
        arr.toString()
    }

    @JavascriptInterface
    fun getUnreadCount(): Int = runBlocking(Dispatchers.IO) {
        app.database.dao().getUnreadNotificationCount()
    }

    @JavascriptInterface
    fun markNotificationRead(id: Long) {
        scope.launch {
            app.database.dao().markNotificationRead(id)
            app.notifyDataChanged("notifications")
        }
    }

    @JavascriptInterface
    fun readNotificationAloud(sender: String, appLabel: String, preview: String) {
        app.voiceSpeaker.speak("$appLabel from $sender: $preview", tag = "notif")
    }

    @JavascriptInterface
    fun stageNotificationReply(notifKey: String, sender: String, replyText: String) {
        val clean = replyText.trim()
        if (clean.isEmpty()) return
        val prompt = "Send reply to $sender: \"$clean\"? Say yes to continue."
        app.confirmationManager.set(
            com.ultron.assistant.core.ConfirmationManager.PendingAction(
                id = "reply_${System.currentTimeMillis()}",
                kind = "notification_reply",
                promptText = prompt,
                onConfirm = {
                    UltronNotificationListener.sendConfirmedReply(activity, notifKey, clean).second
                }
            )
        )
        app.notifyPendingConfirmation(prompt)
        app.voiceSpeaker.speak(prompt, tag = "reply_confirm")
    }

    @JavascriptInterface
    fun getTraceLogs(): String = runBlocking(Dispatchers.IO) {
        val rows = app.database.dao().getTraceLogs(160)
        val arr = JSONArray()
        rows.forEach {
            arr.put(
                JSONObject()
                    .put("timestamp", it.timestamp)
                    .put("category", it.category)
                    .put("detail", it.detail)
                    .put("model", it.model)
                    .put("httpStatus", it.httpStatus ?: 0)
                    .put("errorText", it.errorText)
                    .put("durationMs", it.durationMs ?: -1L)
                    .put("retryCount", it.retryCount)
            )
        }
        arr.toString()
    }

    @JavascriptInterface
    fun getDataSentLogs(): String = runBlocking(Dispatchers.IO) {
        val rows = app.database.dao().getDataSentLogs(120)
        val arr = JSONArray()
        rows.forEach {
            arr.put(
                JSONObject()
                    .put("timestamp", it.timestamp)
                    .put("summary", it.summary)
                    .put("model", it.model)
                    .put("status", it.status)
            )
        }
        arr.toString()
    }

    @JavascriptInterface
    fun clearDataSentLogs() {
        scope.launch {
            app.database.dao().clearDataSentLogs()
            app.notifyDataChanged("datasent")
        }
    }

    @JavascriptInterface
    fun getMemories(query: String): String = runBlocking(Dispatchers.IO) {
        val rows = if (query.isBlank()) app.database.dao().getAllMemories()
        else app.database.dao().searchMemories(query)
        val arr = JSONArray()
        rows.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("keyLabel", it.keyLabel)
                    .put("content", it.content)
                    .put("createdAt", it.createdAt)
            )
        }
        arr.toString()
    }

    @JavascriptInterface
    fun addMemory(label: String, content: String) {
        if (content.isBlank()) return
        scope.launch {
            app.database.dao().insertMemory(
                MemoryEntity(keyLabel = label.ifBlank { content.take(24) }, content = content.trim())
            )
            app.notifyDataChanged("memory")
        }
    }

    @JavascriptInterface
    fun deleteMemory(id: Long) {
        scope.launch {
            app.database.dao().deleteMemory(id)
            app.notifyDataChanged("memory")
        }
    }

    @JavascriptInterface
    fun clearMemories() {
        scope.launch {
            app.database.dao().clearMemories()
            app.notifyDataChanged("memory")
        }
    }

    @JavascriptInterface
    fun getSettingsSnapshot(): String {
        if (!activity.isSettingsUnlocked) {
            return JSONObject().put("locked", true).toString()
        }
        return runBlocking(Dispatchers.IO) {
            val profile = app.database.dao().getVoiceProfile()
            val (bgOk, bgMsg) = VoiceListeningService.canWorkInBackground(activity)
            val voices = JSONArray(app.voiceSpeaker.getAvailableVoices())
            JSONObject()
                .put("locked", false)
                .put("geminiApiKey", app.secureStore.geminiApiKey)
                .put("oauthClientId", app.secureStore.oauthClientId)
                .put("oauthEmail", app.secureStore.oauthEmailAddress)
                .put("oauthConfigured", app.emailManager.isConfigured())
                .put("voiceEnrolled", profile != null)
                .put("voicePhrase", profile?.phrase ?: "Hey Ultron, it is Surya")
                .put("voiceSamples", profile?.sampleCount ?: 0)
                .put("voiceThreshold", profile?.threshold ?: SpeakerVerifier.DEFAULT_THRESHOLD)
                .put("autoScroll", app.database.dao().getSetting("auto_scroll") != "false")
                .put("speechRate", app.voiceSpeaker.speechRate)
                .put("speechPitch", app.voiceSpeaker.pitch)
                .put("speechVoice", app.voiceSpeaker.getActiveVoiceName())
                .put("speechLang", app.voiceSpeaker.currentLanguageTag)
                .put("availableVoices", voices)
                .put("bgListeningOk", bgOk)
                .put("bgListeningStatus", bgMsg)
                .put("listeningRunning", VoiceListeningService.isRunning)
                .put("shizukuStatus", ShizukuBridge.statusSummary())
                .put("shizukuActive", ShizukuBridge.hasPermission())
                .put("termuxStatus", TermuxFallback.statusSummary(activity))
                .put("accessibilityEnabled", UltronAccessibilityService.isEnabled())
                .put("notifListenerEnabled", UltronNotificationListener.isPermissionGranted(activity))
                .put("phone1Adb", app.secureStore.getPhoneAdbId(1))
                .put("phone2Adb", app.secureStore.getPhoneAdbId(2))
                .put("phone2Endpoint", app.secureStore.getPhoneEndpoint(2))
                .put("phone2Token", app.secureStore.getPhonePairingToken(2))
                .put("phone3Adb", app.secureStore.getPhoneAdbId(3))
                .put("phone3Endpoint", app.secureStore.getPhoneEndpoint(3))
                .put("phone3Token", app.secureStore.getPhonePairingToken(3))
                .toString()
        }
    }

    @JavascriptInterface
    fun saveGeminiApiKey(key: String) {
        if (!activity.isSettingsUnlocked) return
        app.secureStore.geminiApiKey = key.trim()
        app.secureStore.emptyKeyAnnounced = false
        app.traceLogger.log("Security", "Gemini API key updated (value not logged)")
    }

    @JavascriptInterface
    fun saveEmailOAuth(clientId: String, email: String, accessToken: String) {
        if (!activity.isSettingsUnlocked) return
        app.secureStore.oauthClientId = clientId.trim()
        app.secureStore.oauthEmailAddress = email.trim()
        if (accessToken.isNotBlank()) {
            app.secureStore.oauthAccessToken = accessToken.trim()
        }
        app.traceLogger.log("Security", "Email OAuth config saved (token not logged)")
    }

    @JavascriptInterface
    fun saveAutoScroll(enabled: Boolean) {
        scope.launch {
            app.database.dao().putSetting(DeviceSettingEntity("auto_scroll", enabled.toString()))
        }
    }

    @JavascriptInterface
    fun saveSpeechSettings(rate: Float, pitch: Float, voiceName: String, langTag: String) {
        app.voiceSpeaker.speechRate = rate.coerceIn(0.6f, 1.5f)
        app.voiceSpeaker.pitch = pitch.coerceIn(0.6f, 1.3f)
        app.voiceSpeaker.preferredVoiceName = voiceName
        app.voiceSpeaker.currentLanguageTag = langTag.ifBlank { "en-IN" }
        app.voiceSpeaker.applyBestMaleVoice()
        scope.launch {
            app.database.dao().putSetting(DeviceSettingEntity("speech_rate", app.voiceSpeaker.speechRate.toString()))
            app.database.dao().putSetting(DeviceSettingEntity("speech_pitch", app.voiceSpeaker.pitch.toString()))
            app.database.dao().putSetting(DeviceSettingEntity("speech_voice", voiceName))
            app.database.dao().putSetting(DeviceSettingEntity("speech_lang", app.voiceSpeaker.currentLanguageTag))
        }
    }

    @JavascriptInterface
    fun testSpeak() {
        app.voiceSpeaker.speak("Good day, Surya. All Ultron systems are online.", tag = "test")
    }

    @JavascriptInterface
    fun savePhoneConfig(slot: Int, adbId: String, endpoint: String, token: String) {
        if (!activity.isSettingsUnlocked || slot !in 1..3) return
        app.secureStore.setPhoneAdbId(slot, adbId)
        if (slot in 2..3) {
            app.secureStore.setPhoneEndpoint(slot, endpoint)
            if (token.isNotBlank()) app.secureStore.setPhonePairingToken(slot, token)
        }
        app.traceLogger.log("Phone", "Saved config for Phone $slot")
    }

    @JavascriptInterface
    fun testPhoneSlot(slot: Int): String = runBlocking(Dispatchers.IO) {
        val status = app.phoneRouter.testPhone(slot)
        JSONObject()
            .put("slot", status.slot)
            .put("online", status.online)
            .put("message", status.message)
            .toString()
    }

    @JavascriptInterface
    fun requestShizukuPermission(): Boolean = ShizukuBridge.requestPermission()

    @JavascriptInterface
    fun openAccessibilitySettings() {
        activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    @JavascriptInterface
    fun openNotificationListenerSettings() {
        activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    @JavascriptInterface
    fun resetVoiceEnrollment() {
        if (!activity.isSettingsUnlocked) return
        enrollmentClips.clear()
        scope.launch {
            app.database.dao().clearVoiceProfile()
            app.traceLogger.log("Security", "Owner voice profile cleared for re-enrolment")
            app.notifyDataChanged("settings")
        }
    }

    @JavascriptInterface
    fun captureVoiceEnrollmentSample(phrase: String): String = runBlocking(Dispatchers.IO) {
        if (!activity.isSettingsUnlocked) {
            return@runBlocking JSONObject().put("ok", false).put("message", "Unlock Settings first.").toString()
        }
        val clip = VoiceListeningService.recordEnrollmentSample(2200L)
            ?: return@runBlocking JSONObject()
                .put("ok", false)
                .put("message", "Could not record audio. Grant microphone permission and try again.")
                .toString()

        val features = app.speakerVerifier.extractFeatures(clip)
            ?: return@runBlocking JSONObject()
                .put("ok", false)
                .put("message", "Audio was too quiet or short. Speak clearly and try again.")
                .toString()

        enrollmentClips.add(clip)
        val count = enrollmentClips.size
        if (count >= SpeakerVerifier.REQUIRED_ENROLL_SAMPLES) {
            val profile = app.speakerVerifier.buildProfile(
                phrase.ifBlank { "Hey Ultron, it is Surya" },
                enrollmentClips.toList()
            )
            enrollmentClips.clear()
            if (profile != null) {
                app.database.dao().saveVoiceProfile(profile)
                app.traceLogger.log("Security", "Owner voice profile enrolled (5 samples, approx matching)")
                JSONObject()
                    .put("ok", true)
                    .put("done", true)
                    .put("count", count)
                    .put("message", "Voice enrolled with 5 samples. Matching is approximate.")
                    .toString()
            } else {
                JSONObject()
                    .put("ok", false)
                    .put("count", 0)
                    .put("message", "Could not build profile from samples. Please re-enrol.")
                    .toString()
            }
        } else {
            JSONObject()
                .put("ok", true)
                .put("done", false)
                .put("count", count)
                .put("message", "Sample $count of ${SpeakerVerifier.REQUIRED_ENROLL_SAMPLES} captured (${features.size} features).")
                .toString()
        }
    }

    @JavascriptInterface
    fun emergencyWipe() {
        if (!activity.isSettingsUnlocked) return
        scope.launch {
            val msg = EmergencyWipeManager.wipeAll(activity)
            activity.runOnUiThread {
                activity.lockSettings()
            }
            app.voiceSpeaker.speak("Emergency wipe complete.", tag = "wipe")
            app.traceLogger.log("Security", msg)
        }
    }

    @JavascriptInterface
    fun getProfileSummary(): String = runBlocking(Dispatchers.IO) {
        val profile = app.database.dao().getVoiceProfile()
        val memCount = app.database.dao().getAllMemories().size
        val taskCount = app.database.dao().getTasks(100).size
        val activeRems = app.database.dao().getActiveReminders().size
        val unreadNotifs = app.database.dao().getUnreadNotificationCount()
        JSONObject()
            .put("owner", "Surya")
            .put("voiceEnrolled", profile != null)
            .put("memoryCount", memCount)
            .put("taskCount", taskCount)
            .put("activeReminders", activeRems)
            .put("unreadNotifications", unreadNotifs)
            .put("listeningRunning", VoiceListeningService.isRunning)
            .put("activeVoice", app.voiceSpeaker.getActiveVoiceName())
            .toString()
    }
}
