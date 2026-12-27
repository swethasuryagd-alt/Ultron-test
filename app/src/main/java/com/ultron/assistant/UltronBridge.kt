package com.ultron.assistant

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.webkit.JavascriptInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class UltronBridge(
    private val activity: MainActivity,
    private val onRequestOpenSettings: () -> Unit,
    private val onStartListeningService: () -> Unit,
    private val onStopListeningService: () -> Unit,
    private val onRequestBatteryExemption: () -> Unit,
    private val onOpenAccessibilitySettings: () -> Unit,
    private val onOpenSecuritySettings: () -> Unit
) {
    private val prefs = UltronPrefs(activity)
    private val db = UltronDatabaseHelper.getInstance(activity)
    private val tts = TtsManager.getInstance(activity)
    private val voiceManager = VoiceProfileManager(activity)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val fallbackRouter: CommandRouter by lazy {
        CommandRouter(activity).apply {
            this.onRequestOpenSettings = { activity.runOnUiThread { this@UltronBridge.onRequestOpenSettings() } }
            this.onRequestStopListening = { this@UltronBridge.onStopListeningService() }
            this.onModeChanged = { m -> MainActivity.pushModeUpdate(m) }
        }
    }

    private fun router(): CommandRouter = UltronService.instance?.router ?: fallbackRouter

    @JavascriptInterface
    fun send(text: String) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        scope.launch {
            PipelineTraceBus.emitState("thinking", "Thinking", 0.3f)
            router().handleCommand(
                rawInput = cleaned,
                fromVoice = false,
                voiceMatchedOwner = false
            )
            if (!tts.isSpeaking) {
                PipelineTraceBus.emitState(
                    if (UltronService.isLoopAlive) "listening" else "idle",
                    if (UltronService.isLoopAlive) "Listening" else "Ready",
                    0.05f
                )
            }
        }
    }

    @JavascriptInterface
    fun setMode(modeId: String) {
        val requested = UltronMode.fromId(modeId)
        val next = if (prefs.currentMode == requested && requested != UltronMode.NORMAL) {
            UltronMode.NORMAL
        } else {
            requested
        }
        prefs.currentMode = next
        PipelineTraceBus.log(TraceCategory.ROUTE, "Mode switched to ${next.label}", next)
        MainActivity.pushModeUpdate(next)
    }

    @JavascriptInterface
    fun startService() {
        prefs.listeningEnabled = true
        onStartListeningService()
    }

    @JavascriptInterface
    fun stopService() {
        prefs.listeningEnabled = false
        onStopListeningService()
    }

    @JavascriptInterface
    fun openSettings() {
        // Always goes through BiometricGate in MainActivity; never bypasses fingerprint check
        activity.runOnUiThread {
            onRequestOpenSettings()
        }
    }

    @JavascriptInterface
    fun action(name: String, payload: String?) {
        val act = name.trim().lowercase()
        val data = payload?.trim().orEmpty()
        when (act) {
            "toggle_autoscroll" -> {
                val enabled = data.equals("true", ignoreCase = true) || data == "1"
                prefs.autoScroll = enabled
            }
            "start_listen" -> startService()
            "stop_listen" -> stopService()
            "enroll_voice" -> {
                prefs.listeningEnabled = true
                UltronService.startEnrollment(activity, resetExisting = true)
            }
            "reenroll_voice" -> {
                prefs.listeningEnabled = true
                UltronService.startEnrollment(activity, resetExisting = true)
            }
            "save_gemini_key" -> {
                prefs.geminiApiKey = data
                PipelineTraceBus.log(TraceCategory.SECURITY, "Gemini API key updated", prefs.currentMode)
                if (data.isBlank()) {
                    tts.speak("Add your Gemini key in Ultron Settings.", flush = true)
                }
            }
            "save_phone1_adb" -> {
                prefs.phone1AdbId = data
                PipelineTraceBus.log(TraceCategory.ACTION, "Saved Phone 1 ADB ID", prefs.currentMode, phoneId = data)
            }
            "save_phone2_adb" -> {
                prefs.phone2AdbId = data
                PipelineTraceBus.log(TraceCategory.ACTION, "Saved Phone 2 ADB ID", prefs.currentMode, phoneId = data)
            }
            "save_owner_name" -> {
                prefs.ownerName = data
            }
            "save_call_message" -> {
                prefs.callBusyMessage = data
                PipelineTraceBus.log(TraceCategory.ACTION, "Saved call busy message", prefs.currentMode)
            }
            "save_unlock_credential" -> {
                // JSON payload: {"type":"pin"|"password"|"pattern","value":"..."}
                try {
                    val obj = JSONObject(data)
                    val type = obj.optString("type", "pin")
                    val value = obj.optString("value", "")
                    prefs.unlockCredentialType = type
                    prefs.deviceUnlockCredential = value
                    PipelineTraceBus.log(
                        TraceCategory.SECURITY,
                        "Device unlock credential saved ($type, encrypted, redacted)",
                        prefs.currentMode
                    )
                } catch (_: Exception) {
                }
            }
            "clear_unlock_credential" -> {
                prefs.clearDeviceUnlockCredential()
                PipelineTraceBus.log(TraceCategory.SECURITY, "Device unlock credential cleared", prefs.currentMode)
            }
            "set_require_fingerprint" -> {
                val enabled = data.equals("true", ignoreCase = true) || data == "1"
                prefs.requireFingerprintForSettings = enabled
                PipelineTraceBus.log(
                    TraceCategory.SECURITY,
                    "Require fingerprint for Settings: ${if (enabled) "ON" else "OFF"}",
                    prefs.currentMode
                )
            }
            "set_voice_pitch" -> {
                val pitch = data.toFloatOrNull() ?: 0.78f
                prefs.voicePitch = pitch
                tts.applyPitchAndRate()
            }
            "set_voice_rate" -> {
                val rate = data.toFloatOrNull() ?: 0.98f
                prefs.voiceRate = rate
                tts.applyPitchAndRate()
            }
            "test_voice" -> {
                tts.speak("I am Ultron, ready for your command, ${prefs.ownerName}.", flush = true, forceSpeak = true)
            }
            "open_battery_settings" -> activity.runOnUiThread { onRequestBatteryExemption() }
            "open_accessibility_settings" -> activity.runOnUiThread { onOpenAccessibilitySettings() }
            "open_security_settings" -> activity.runOnUiThread { onOpenSecuritySettings() }
            "add_dict_word" -> {
                if (data.isNotEmpty()) db.addDictionaryWord(data)
            }
            "remove_dict_word" -> {
                if (data.isNotEmpty()) db.removeDictionaryWord(data)
            }
            "clear_chat" -> db.clearChat()
            "clear_trace" -> PipelineTraceBus.clear()
            "wake_phone" -> send("wake the phone")
            "attend_call" -> send("attend the call")
            "open_termux" -> {
                try {
                    val launch = activity.packageManager.getLaunchIntentForPackage("com.termux")
                    if (launch != null) {
                        activity.startActivity(launch)
                    } else {
                        val play = Intent(Intent.ACTION_VIEW, Uri.parse("https://f-droid.org/packages/com.termux/"))
                        activity.startActivity(play)
                    }
                } catch (_: Exception) {
                }
            }
            "open_app_info" -> {
                try {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        setData(Uri.fromParts("package", activity.packageName, null))
                    }
                    activity.startActivity(intent)
                } catch (_: Exception) {
                }
            }
        }
    }

    @JavascriptInterface
    fun getInitialState(): String {
        val dictArr = JSONArray()
        db.listDictionaryWords().forEach { dictArr.put(it) }

        val chatArr = JSONArray()
        db.getRecentChat(80).forEach { e ->
            chatArr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("role", e.role)
                    .put("text", e.text)
                    .put("mode", e.mode)
                    .put("timestamp", e.timestampMs)
            )
        }

        val obj = JSONObject()
            .put("mode", prefs.currentMode.id)
            .put("modeStatus", prefs.currentMode.statusText)
            .put("autoScroll", prefs.autoScroll)
            .put("listeningEnabled", prefs.listeningEnabled)
            .put("listeningAlive", UltronService.isLoopAlive)
            .put("hasGeminiKey", prefs.geminiApiKey.isNotBlank())
            .put("ownerName", prefs.ownerName)
            .put("phone1AdbId", prefs.phone1AdbId)
            .put("phone2AdbId", prefs.phone2AdbId)
            .put("callBusyMessage", prefs.callBusyMessage)
            .put("requireFingerprint", prefs.requireFingerprintForSettings)
            .put("hasUnlockCredential", prefs.hasDeviceUnlockCredential())
            .put("unlockCredentialType", prefs.unlockCredentialType)
            .put("voicePitch", prefs.voicePitch.toDouble())
            .put("voiceRate", prefs.voiceRate.toDouble())
            .put("voiceProfileSummary", voiceManager.getProfileSummary())
            .put("voiceProfileEnrolled", voiceManager.hasProfile())
            .put("accessibilityConnected", UltronAccessibilityService.isConnected())
            .put("lastModel", prefs.lastWorkingModel)
            .put("androidVersion", Build.VERSION.RELEASE)
            .put("dictionary", dictArr)
            .put("chat", chatArr)
            .put("trace", PipelineTraceBus.snapshotJson())

        return obj.toString()
    }

    @JavascriptInterface
    fun getSettingsState(): String {
        val dictArr = JSONArray()
        db.listDictionaryWords().forEach { dictArr.put(it) }
        return JSONObject()
            .put("hasGeminiKey", prefs.geminiApiKey.isNotBlank())
            .put("geminiKeyMasked", if (prefs.geminiApiKey.length > 6) "••••••" + prefs.geminiApiKey.takeLast(4) else "")
            .put("ownerName", prefs.ownerName)
            .put("phone1AdbId", prefs.phone1AdbId)
            .put("phone2AdbId", prefs.phone2AdbId)
            .put("callBusyMessage", prefs.callBusyMessage)
            .put("requireFingerprint", prefs.requireFingerprintForSettings)
            .put("hasUnlockCredential", prefs.hasDeviceUnlockCredential())
            .put("unlockCredentialType", prefs.unlockCredentialType)
            .put("voiceProfileSummary", voiceManager.getProfileSummary())
            .put("voiceProfileEnrolled", voiceManager.hasProfile())
            .put("accessibilityConnected", UltronAccessibilityService.isConnected())
            .put("dictionary", dictArr)
            .toString()
    }
}
