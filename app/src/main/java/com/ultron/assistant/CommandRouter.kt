package com.ultron.assistant

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.regex.Pattern

sealed class PendingConfirmation {
    data class WhatsAppSend(val contact: ContactInfo, val message: String) : PendingConfirmation()
    data class FileShare(val uri: Uri, val fileName: String, val contact: ContactInfo?) : PendingConfirmation()
    data class TermuxRun(val command: String) : PendingConfirmation()
}

class CommandRouter(private val context: Context) {
    private val appContext = context.applicationContext
    private val prefs = UltronPrefs(appContext)
    private val db = UltronDatabaseHelper.getInstance(appContext)
    private val adb = AdbController(appContext)
    private val actions = DeviceActions(appContext)
    private val gemini = GeminiClient(appContext)
    private val tts = TtsManager.getInstance(appContext)
    private val voiceManager = VoiceProfileManager(appContext)

    @Volatile private var pending: PendingConfirmation? = null

    var onRequestOpenSettings: (() -> Unit)? = null
    var onRequestStopListening: (() -> Unit)? = null
    var onModeChanged: ((UltronMode) -> Unit)? = null

    /**
     * Handles a single command from text input or verified voice transcript.
     * Runs on a background thread.
     */
    fun handleCommand(
        rawInput: String,
        fromVoice: Boolean,
        voiceMatchedOwner: Boolean
    ): String {
        val text = rawInput.trim()
        if (text.isEmpty()) return ""
        val lower = text.lowercase(Locale.US).replace(Regex("[.,!?]+$"), "").trim()
        val mode = prefs.currentMode

        // Save user message into chat history
        db.insertChat("user", text, mode)
        PipelineTraceBus.emitChat("user", text, mode)
        PipelineTraceBus.log(TraceCategory.INPUT, "Command: \"$text\" (${if (fromVoice) "voice" else "text"})", mode)

        // 1. Handle pending yes/no confirmation first
        val currentPending = pending
        if (currentPending != null) {
            if (isYes(lower)) {
                pending = null
                val reply = executePending(currentPending, mode)
                return deliverReply(reply, mode, spoken = true)
            }
            if (isNo(lower)) {
                pending = null
                val reply = "Cancelled."
                PipelineTraceBus.log(TraceCategory.ACTION, "Confirmation declined by owner", mode)
                return deliverReply(reply, mode, spoken = true)
            }
        }

        // 2. Stop listening
        if (lower.contains("stop listening") || lower == "ultron stop") {
            prefs.listeningEnabled = false
            PipelineTraceBus.log(TraceCategory.ACTION, "Owner stopped listening loop", mode)
            val reply = "Stopping background listening."
            deliverReply(reply, mode, spoken = true)
            onRequestStopListening?.invoke()
            return reply
        }

        // 3. Open Ultron Settings — ALWAYS routes through BiometricPrompt in MainActivity
        if (lower == "open settings" || lower == "ultron settings" || lower == "open ultron settings" || lower == "go to settings") {
            PipelineTraceBus.log(TraceCategory.SECURITY, "Settings requested; biometric check required", mode)
            val reply = if (MainActivity.isInForeground) {
                onRequestOpenSettings?.invoke()
                "Verify your fingerprint to open Ultron Settings."
            } else {
                "Open Ultron and verify your fingerprint to open Ultron Settings."
            }
            return deliverReply(reply, mode, spoken = true)
        }

        // 4. Mode switches
        detectModeSwitch(lower)?.let { newMode ->
            val target = if (prefs.currentMode == newMode) UltronMode.NORMAL else newMode
            prefs.currentMode = target
            onModeChanged?.invoke(target)
            PipelineTraceBus.log(TraceCategory.ROUTE, "Switched mode to ${target.label}", target)
            val reply = "${target.label} active."
            val allowSpeak = target != UltronMode.GAME && target != UltronMode.CLASS
            return deliverReply(reply, target, spoken = allowSpeak)
        }

        // 5. Instant local info (time, date, battery) — NO Gemini call!
        if (isTimeQuery(lower)) {
            val time = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
            PipelineTraceBus.log(TraceCategory.ROUTE, "Local time reply (no Gemini)", mode)
            return deliverReply("It is $time.", mode, spoken = true)
        }
        if (isDateQuery(lower)) {
            val date = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault()).format(Date())
            PipelineTraceBus.log(TraceCategory.ROUTE, "Local date reply (no Gemini)", mode)
            return deliverReply("Today is $date.", mode, spoken = true)
        }
        if (isBatteryQuery(lower)) {
            val (pct, charging) = readBatteryStatus()
            val state = if (charging) "and charging" else "and not charging"
            PipelineTraceBus.log(TraceCategory.BATTERY, "Battery $pct% ($state)", mode)
            return deliverReply("Battery is at $pct percent $state.", mode, spoken = true)
        }

        // 6. Phone call attendance & busy message edit
        if (lower.contains("attend the call") || lower.contains("answer the call") || lower.contains("pick up the call")) {
            val reply = actions.attendCallAndDeliverMessage(mode)
            return deliverReply(reply, mode, spoken = true)
        }
        val setCallMsgRegex = Regex("^(?:set|change|update)\\s+(?:the\\s+)?call\\s+message\\s+to\\s+(.+)$", RegexOption.IGNORE_CASE)
        setCallMsgRegex.find(text)?.let { m ->
            val newMsg = m.groupValues[1].trim()
            prefs.callBusyMessage = newMsg
            PipelineTraceBus.log(TraceCategory.ACTION, "Updated call busy message", mode)
            return deliverReply("Saved your call message: $newMsg", mode, spoken = true)
        }

        // 7. Custom dictionary commands
        if (lower.contains("make a new dictionary") || lower.contains("create a new dictionary") || lower.contains("new dictionary")) {
            db.clearDictionary()
            PipelineTraceBus.log(TraceCategory.ACTION, "Created fresh custom dictionary", mode)
            return deliverReply("Ready with a new dictionary. Say add word followed by a name or word.", mode, spoken = true)
        }
        Regex("^(?:add|save)\\s+word\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val word = m.groupValues[1].trim()
            db.addDictionaryWord(word)
            PipelineTraceBus.log(TraceCategory.ACTION, "Dictionary added: $word", mode)
            return deliverReply("Added $word to your dictionary.", mode, spoken = true)
        }
        Regex("^(?:remove|delete)\\s+word\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val word = m.groupValues[1].trim()
            val ok = db.removeDictionaryWord(word)
            PipelineTraceBus.log(TraceCategory.ACTION, "Dictionary remove '$word': $ok", mode)
            return deliverReply(if (ok) "Removed $word from your dictionary." else "$word was not in your dictionary.", mode, spoken = true)
        }
        if (lower.contains("list dictionary") || lower.contains("show dictionary") || lower.contains("read dictionary")) {
            val words = db.listDictionaryWords()
            val reply = if (words.isEmpty()) "Your dictionary is empty." else "Your dictionary has: ${words.joinToString(", ")}."
            PipelineTraceBus.log(TraceCategory.ACTION, "Listed dictionary (${words.size} words)", mode)
            return deliverReply(reply, mode, spoken = true)
        }

        // 8. Clipboard -> Termux command (foreground only!)
        if (lower.contains("claude") && lower.contains("termux") && (lower.contains("copy") || lower.contains("paste") || lower.contains("run"))) {
            return handleClipboardToTermux(mode)
        }

        // 9. Share newest file from Downloads
        if (lower.contains("download") && (lower.contains("send") || lower.contains("share"))) {
            val targetName = Regex("(?:to|with)\\s+([a-zA-Z0-9 _]+)$", RegexOption.IGNORE_CASE)
                .find(text)?.groupValues?.get(1)?.trim().orEmpty()
            return handleDownloadShare(targetName, mode)
        }

        // 10. WhatsApp messaging (always asks yes/no confirmation first!)
        parseWhatsAppCommand(text)?.let { (contactName, msgBody) ->
            val contact = actions.findContact(contactName)
            if (contact == null) {
                val reply = "I could not find $contactName in your contacts."
                PipelineTraceBus.log(TraceCategory.ACTION, reply, mode)
                return deliverReply(reply, mode, spoken = true)
            }
            pending = PendingConfirmation.WhatsAppSend(contact, msgBody)
            val prompt = "Send '$msgBody' to ${contact.name}? Say yes or no."
            PipelineTraceBus.log(TraceCategory.SECURITY, "Confirmation requested: $prompt", mode)
            return deliverReply(prompt, mode, spoken = true)
        }

        // 11. Reminders / Alarms
        if (lower.startsWith("set a reminder") || lower.startsWith("remind me") || lower.startsWith("set an alarm") || lower.startsWith("set alarm")) {
            val reply = handleReminder(text, lower, mode)
            return deliverReply(reply, mode, spoken = true)
        }

        // 12. Strict Phone 2 vs Phone 1 detection for ADB commands
        val usePhone2 = lower.contains("on phone 2") || lower.contains("phone 2") || lower.contains("second phone") || lower.contains("other phone")
        val cleanedForAdb = lower
            .replace("on phone 2", "")
            .replace("on phone 1", "")
            .replace("phone 2", "")
            .replace("phone 1", "")
            .trim()

        // Unlock phone via ADB (requires owner voice match!)
        if (cleanedForAdb == "unlock the phone" || cleanedForAdb == "unlock phone" || cleanedForAdb == "unlock" || cleanedForAdb.contains("voice unlock")) {
            if (!voiceManager.hasProfile()) {
                val msg = "Enrol your voice in Ultron Settings first to use voice unlock."
                PipelineTraceBus.log(TraceCategory.SECURITY, msg, mode)
                return deliverReply(msg, mode, spoken = true)
            }
            if (!fromVoice || !voiceMatchedOwner) {
                val msg = "Voice unlock requires your matched voice."
                PipelineTraceBus.log(TraceCategory.SECURITY, "Unlock blocked: not verified owner voice", mode)
                return deliverReply(msg, mode, spoken = true)
            }
            val res = adb.unlockPhoneWithSavedCredential(usePhone2, mode)
            return deliverReply(res.reply, mode, spoken = true)
        }

        // Wake the phone (ONLY turns screen on and shows lock screen)
        if (cleanedForAdb.contains("wake the phone") || cleanedForAdb.contains("wake up") || cleanedForAdb == "wake phone" || cleanedForAdb == "screen on" || cleanedForAdb == "turn on screen") {
            val res = adb.wakePhone(usePhone2, mode)
            return deliverReply(res.reply, mode, spoken = true)
        }

        // Screen off
        if (cleanedForAdb.contains("screen off") || cleanedForAdb.contains("turn off screen") || cleanedForAdb.contains("sleep phone") || cleanedForAdb == "lock screen" || cleanedForAdb == "lock phone") {
            val res = adb.sleepPhone(usePhone2, mode)
            return deliverReply(res.reply, mode, spoken = true)
        }

        // Volume commands (0-15, never %)
        if (cleanedForAdb.contains("volume")) {
            val numMatch = Regex("(\\d+)").find(cleanedForAdb)?.groupValues?.get(1)?.toIntOrNull()
            val res = when {
                cleanedForAdb.contains("increase") || cleanedForAdb.contains("up") || cleanedForAdb.contains("raise") || cleanedForAdb.contains("louder") ->
                    adb.adjustVolume(delta = 3, absoluteLevel = null, usePhone2 = usePhone2, mode = mode)
                cleanedForAdb.contains("decrease") || cleanedForAdb.contains("down") || cleanedForAdb.contains("lower") || cleanedForAdb.contains("quieter") ->
                    adb.adjustVolume(delta = -3, absoluteLevel = null, usePhone2 = usePhone2, mode = mode)
                cleanedForAdb.contains("mute") ->
                    adb.adjustVolume(delta = null, absoluteLevel = 0, usePhone2 = usePhone2, mode = mode)
                cleanedForAdb.contains("max") ->
                    adb.adjustVolume(delta = null, absoluteLevel = 15, usePhone2 = usePhone2, mode = mode)
                numMatch != null ->
                    adb.adjustVolume(delta = null, absoluteLevel = numMatch, usePhone2 = usePhone2, mode = mode)
                else ->
                    adb.adjustVolume(delta = 3, absoluteLevel = null, usePhone2 = usePhone2, mode = mode)
            }
            return deliverReply(res.reply, mode, spoken = true)
        }

        // Brightness commands (relative ±25 clamped 20..255; absolute percent -> 0..255)
        if (cleanedForAdb.contains("brightness")) {
            val numMatch = Regex("(\\d+)").find(cleanedForAdb)?.groupValues?.get(1)?.toIntOrNull()
            val res = when {
                cleanedForAdb.contains("increase") || cleanedForAdb.contains("up") || cleanedForAdb.contains("brighter") || cleanedForAdb.contains("raise") ->
                    adb.adjustBrightness(delta = 25, absolutePercent = null, usePhone2 = usePhone2, mode = mode)
                cleanedForAdb.contains("decrease") || cleanedForAdb.contains("down") || cleanedForAdb.contains("dim") || cleanedForAdb.contains("lower") ->
                    adb.adjustBrightness(delta = -25, absolutePercent = null, usePhone2 = usePhone2, mode = mode)
                numMatch != null ->
                    adb.adjustBrightness(delta = null, absolutePercent = numMatch, usePhone2 = usePhone2, mode = mode)
                else ->
                    adb.adjustBrightness(delta = 25, absolutePercent = null, usePhone2 = usePhone2, mode = mode)
            }
            return deliverReply(res.reply, mode, spoken = true)
        }

        // Close / force-stop app
        Regex("^(?:close|force stop|kill|stop)\\s+(.+)$", RegexOption.IGNORE_CASE).find(cleanedForAdb)?.let { m ->
            val app = m.groupValues[1].trim()
            if (app.isNotEmpty() && app != "ultron") {
                val res = adb.closeApp(app, usePhone2, mode)
                return deliverReply(res.reply, mode, spoken = true)
            }
        }

        // Open app (avoid hijacking "open settings" which was handled above)
        Regex("^(?:open|launch|start)\\s+(.+)$", RegexOption.IGNORE_CASE).find(cleanedForAdb)?.let { m ->
            val app = m.groupValues[1].trim()
            if (app.isNotEmpty() && !app.contains("ultron")) {
                val res = adb.openApp(app, usePhone2, mode)
                return deliverReply(res.reply, mode, spoken = true)
            }
        }

        // Raw ADB shell command
        Regex("^(?:run\\s+)?adb\\s+(.+)$", RegexOption.IGNORE_CASE).find(cleanedForAdb)?.let { m ->
            val cmd = m.groupValues[1].trim()
            val res = adb.runCustomShell(cmd, usePhone2, mode)
            return deliverReply(res.reply, mode, spoken = true)
        }

        // 13. Current news via Gemini + Search grounding
        if (lower.contains("what is the news") || lower.contains("today's news") || lower == "news" || lower.contains("latest news")) {
            PipelineTraceBus.log(TraceCategory.ROUTE, "News query via Gemini search", mode)
            return askGeminiAndStream(
                prompt = "Give the top 3 current news headlines today as a short spoken summary. Plain text only, 1 short sentence per item.",
                mode = mode,
                useSearch = true,
                maxTokens = 220
            )
        }

        // 14. Default: fast Gemini streaming reply
        PipelineTraceBus.log(TraceCategory.ROUTE, "Routing to Gemini", mode)
        val promptToSend = if (mode == UltronMode.FRIEND) {
            "Owner says: $text"
        } else {
            text
        }
        return askGeminiAndStream(
            prompt = promptToSend,
            mode = mode,
            useSearch = (mode == UltronMode.PROFESSIONAL),
            maxTokens = if (mode == UltronMode.PROFESSIONAL) 180 else 120
        )
    }

    private fun askGeminiAndStream(
        prompt: String,
        mode: UltronMode,
        useSearch: Boolean,
        maxTokens: Int
    ): String {
        val speakAllowed = mode != UltronMode.GAME && mode != UltronMode.CLASS
        var firstSentenceSpoken = false

        val res = gemini.askStream(
            prompt = prompt,
            mode = mode,
            useSearch = useSearch,
            maxTokens = maxTokens
        ) { sentence ->
            if (speakAllowed) {
                tts.speak(sentence, flush = !firstSentenceSpoken)
                firstSentenceSpoken = true
            }
        }

        if (!res.ok) {
            val err = res.errorMessage.ifBlank { "Gemini is not reachable right now." }
            // Speak error ONCE per request, never in a loop
            db.insertChat("ultron", err, mode)
            PipelineTraceBus.emitChat("ultron", err, mode)
            if (speakAllowed) {
                tts.speak(err, flush = true)
            }
            return err
        }

        db.insertChat("ultron", res.text, mode)
        PipelineTraceBus.emitChat("ultron", res.text, mode)
        return res.text
    }

    private fun executePending(action: PendingConfirmation, mode: UltronMode): String {
        return when (action) {
            is PendingConfirmation.WhatsAppSend ->
                actions.sendWhatsAppMessage(action.contact, action.message, mode)
            is PendingConfirmation.FileShare ->
                actions.openShareSheet(action.uri, action.fileName, action.contact, mode)
            is PendingConfirmation.TermuxRun -> {
                val ok = adb.runArbitraryTermuxCommand(action.command)
                PipelineTraceBus.log(TraceCategory.ACTION, "Termux run confirmed: ${if (ok) "started" else "failed"}", mode)
                if (ok) "Running that command in Termux." else "Termux is not available right now."
            }
        }
    }

    private fun handleClipboardToTermux(mode: UltronMode): String {
        if (!MainActivity.isInForeground) {
            val msg = "Open Ultron first to read the clipboard because Android blocks background clipboard access."
            PipelineTraceBus.log(TraceCategory.SECURITY, "Clipboard blocked in background", mode)
            return deliverReply(msg, mode, spoken = true)
        }
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(appContext)?.toString()?.trim().orEmpty()
        if (clipText.isEmpty()) {
            return deliverReply("Your clipboard is empty. Copy the command from Claude first.", mode, spoken = true)
        }
        pending = PendingConfirmation.TermuxRun(clipText)
        val preview = if (clipText.length > 100) clipText.take(100) + "..." else clipText
        val prompt = "Clipboard command: $preview. Run this in Termux? Say yes or no."
        PipelineTraceBus.log(TraceCategory.SECURITY, "Confirmation requested for Termux clipboard command", mode)
        return deliverReply(prompt, mode, spoken = true)
    }

    private fun handleDownloadShare(targetName: String, mode: UltronMode): String {
        val newest = actions.findNewestDownload()
        if (newest == null) {
            val msg = "I could not find any files in your Downloads folder."
            PipelineTraceBus.log(TraceCategory.ACTION, msg, mode)
            return deliverReply(msg, mode, spoken = true)
        }
        val contact = if (targetName.isNotBlank()) actions.findContact(targetName) else null
        pending = PendingConfirmation.FileShare(newest.first, newest.second, contact)
        val who = contact?.name ?: if (targetName.isNotBlank()) targetName else "your chosen contact"
        val prompt = "Send ${newest.second} to $who? Say yes or no."
        PipelineTraceBus.log(TraceCategory.SECURITY, "Confirmation requested: $prompt", mode)
        return deliverReply(prompt, mode, spoken = true)
    }

    private fun handleReminder(text: String, lower: String, mode: UltronMode): String {
        val preferAlarm = lower.contains("alarm")
        val cal = Calendar.getInstance()
        if (lower.contains("tomorrow")) cal.add(Calendar.DAY_OF_YEAR, 1)

        val timeMatch = Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?", RegexOption.IGNORE_CASE).find(lower)
        if (timeMatch != null) {
            var hour = timeMatch.groupValues[1].toIntOrNull() ?: cal.get(Calendar.HOUR_OF_DAY)
            val minute = timeMatch.groupValues[2].toIntOrNull() ?: 0
            val ampm = timeMatch.groupValues[3].lowercase()
            if (ampm == "pm" && hour in 1..11) hour += 12
            if (ampm == "am" && hour == 12) hour = 0
            cal.set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
            cal.set(Calendar.MINUTE, minute.coerceIn(0, 59))
            cal.set(Calendar.SECOND, 0)
            if (cal.timeInMillis < System.currentTimeMillis() && !lower.contains("tomorrow")) {
                cal.add(Calendar.DAY_OF_YEAR, 1)
            }
        } else {
            cal.add(Calendar.MINUTE, 10)
        }

        val title = text
            .replace(Regex("^(?:set a reminder|remind me|set an alarm|set alarm)\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^(?:to|for|about)\\s+", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifEmpty { "Reminder" }

        return actions.createReminder(title, cal, preferAlarm, mode)
    }

    private fun parseWhatsAppCommand(text: String): Pair<String, String>? {
        val patterns = listOf(
            Pattern.compile("^(?:send|write)\\s+(?:a\\s+)?whatsapp\\s+message\\s+to\\s+(.+?)\\s+(?:saying|that|:)\\s+(.+)$", Pattern.CASE_INSENSITIVE),
            Pattern.compile("^whatsapp\\s+(.+?)\\s+(?:saying|that|:)\\s+(.+)$", Pattern.CASE_INSENSITIVE),
            Pattern.compile("^message\\s+(.+?)\\s+(?:saying|that|:)\\s+(.+)$", Pattern.CASE_INSENSITIVE),
            Pattern.compile("^send\\s+([a-zA-Z]+)\\s+(.+)$", Pattern.CASE_INSENSITIVE)
        )
        for (p in patterns) {
            val m = p.matcher(text.trim())
            if (m.find()) {
                val name = m.group(1)?.trim().orEmpty()
                val body = m.group(2)?.trim().orEmpty()
                val reserved = setOf("a", "the", "file", "photo", "video", "command", "it", "this")
                if (name.isNotEmpty() && body.isNotEmpty() && name.lowercase() !in reserved) {
                    return Pair(name, body)
                }
            }
        }
        return null
    }

    private fun detectModeSwitch(lower: String): UltronMode? {
        return when {
            lower == "game mode" || lower == "switch to game mode" || lower == "enable game mode" -> UltronMode.GAME
            lower == "class mode" || lower == "switch to class mode" || lower == "enable class mode" -> UltronMode.CLASS
            lower == "friend mode" || lower == "switch to friend mode" || lower == "enable friend mode" -> UltronMode.FRIEND
            lower == "professional mode" || lower == "switch to professional mode" || lower == "enable professional mode" -> UltronMode.PROFESSIONAL
            lower == "normal mode" || lower == "switch to normal mode" -> UltronMode.NORMAL
            else -> null
        }
    }

    private fun isTimeQuery(lower: String): Boolean =
        lower.contains("what time") || lower == "time" || lower.contains("current time")

    private fun isDateQuery(lower: String): Boolean =
        lower.contains("what is the date") || lower.contains("what's the date") || lower.contains("today's date") || lower == "date"

    private fun isBatteryQuery(lower: String): Boolean =
        lower.contains("battery") && (lower.contains("level") || lower.contains("percent") || lower.contains("how much") || lower == "battery")

    private fun isYes(lower: String): Boolean =
        lower == "yes" || lower == "yeah" || lower == "yep" || lower == "confirm" || lower == "send it" || lower == "do it" || lower == "go ahead"

    private fun isNo(lower: String): Boolean =
        lower == "no" || lower == "nope" || lower == "cancel" || lower == "stop" || lower == "don't" || lower == "abort"

    private fun readBatteryStatus(): Pair<Int, Boolean> {
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        return Pair(pct, charging)
    }

    private fun deliverReply(reply: String, mode: UltronMode, spoken: Boolean): String {
        if (reply.isNotBlank()) {
            db.insertChat("ultron", reply, mode)
            PipelineTraceBus.emitChat("ultron", reply, mode)
            if (spoken && mode != UltronMode.GAME && mode != UltronMode.CLASS) {
                tts.speak(reply, flush = true)
            }
        }
        return reply
    }
}
