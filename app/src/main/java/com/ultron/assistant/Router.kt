package com.ultron.assistant

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Environment
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Deterministic command router + mode engine + fast streaming Gemini fallback.
 * - Logs active MODE and action in Live Pipeline Trace for EVERY command.
 * - Answers time, date, and battery instantaneously without calling Gemini.
 * - Volume and brightness report exact levels, never percentages.
 * - Errors are spoken ONLY once per request in plain words; exact model & HTTP code stay in trace.
 * - Strictly forbids unlocking phone, typing passwords, or bypassing Settings fingerprint lock.
 */
object Router {

    private sealed class PendingOp {
        data class WhatsApp(val name: String, val phoneDigits: String, val message: String) : PendingOp()
        data class FileShare(val file: File, val contactName: String, val phoneDigits: String?) : PendingOp()
        data class TermuxCmd(val command: String) : PendingOp()
        data class FriendReply(val contactName: String, val phoneDigits: String, val replyText: String) : PendingOp()
    }

    @Volatile
    private var pendingOpId: String? = null

    @Volatile
    private var pendingOp: PendingOp? = null

    private val EMERGENCY_PATTERN = Regex(
        "\\b(emergency|urgent|sos|help me|ambulance|hospital|fire|police|accident|mom|dad|critical)\\b",
        RegexOption.IGNORE_CASE
    )

    interface Callbacks {
        fun onSpeakStreamChunk(chunk: String)
        fun onSpeakBlocking(text: String)
        fun onStopListening()
        fun onStartListening()
    }

    fun route(context: Context, rawText: String, cb: Callbacks) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        val lower = text.lowercase(Locale.getDefault())
        val mode = Events.currentMode
        var errorSpoken = false

        fun speakOnce(message: String, isEmergency: Boolean = false) {
            if (!shouldSpeakInMode(mode, isEmergency)) {
                Events.logStep("Action", "[${mode.label}] Kept quiet (text shown only)", "ok")
                return
            }
            Events.setState(Events.UiState.SPEAKING, "Speaking")
            cb.onSpeakStreamChunk(message)
        }

        fun reply(
            spokenText: String,
            traceDetail: String,
            stage: String = "Action",
            isError: Boolean = false,
            isEmergency: Boolean = false
        ) {
            Events.logStep(stage, "[${mode.label}] $traceDetail", if (isError) "error" else "ok")
            Events.addChat("assistant", spokenText)
            if (isError) {
                if (!errorSpoken) {
                    errorSpoken = true
                    speakOnce(spokenText, isEmergency = false)
                }
            } else {
                speakOnce(spokenText, isEmergency)
            }
        }

        Events.logStep("Route", "[${mode.label}] Parsing: \"$text\"", "active")

        // 0. Pending confirmation voice response
        if (pendingOp != null && pendingOpId != null) {
            if (isConfirmPhrase(lower)) {
                executePending(context, pendingOpId!!, cb)
                return
            }
            if (isCancelPhrase(lower)) {
                cancelPending(cb)
                return
            }
        }

        // 1. Refuse any unlock / password / Settings bypass request
        if (Regex("\\b(unlock|enter password|type password|enter pin|type pin|bypass lock|face unlock|voice unlock)\\b")
                .containsMatchIn(lower)
        ) {
            reply(
                spokenText = "I cannot unlock your phone or type a password. I can only turn the screen on so you can unlock it with your fingerprint or face.",
                traceDetail = "Security blocked unlock/password request",
                stage = "Security",
                isError = true
            )
            return
        }

        // 2. Stop listening
        if (lower.contains("stop listening") || lower.contains("ultron stop")) {
            reply("Stopping background listening.", "Stopped UltronService loop", stage = "Action")
            cb.onStopListening()
            return
        }

        // 3. Mode switching by voice
        if (Regex("\\b(game mode|gaming mode)\\b").containsMatchIn(lower)) {
            setMode(context, Events.Mode.GAME, reply = { m, t -> reply(m, t) })
            return
        }
        if (Regex("\\b(class mode|study mode)\\b").containsMatchIn(lower)) {
            setMode(context, Events.Mode.CLASS, reply = { m, t -> reply(m, t) })
            return
        }
        if (Regex("\\b(professional mode|work mode)\\b").containsMatchIn(lower)) {
            setMode(context, Events.Mode.PROFESSIONAL, reply = { m, t -> reply(m, t) })
            return
        }
        if (Regex("\\bfriend mode\\b").containsMatchIn(lower)) {
            setMode(context, Events.Mode.FRIEND, reply = { m, t -> reply(m, t) })
            return
        }
        if (Regex("\\b(normal mode|default mode|exit mode)\\b").containsMatchIn(lower)) {
            setMode(context, Events.Mode.NORMAL, reply = { m, t -> reply(m, t) })
            return
        }

        // 4. Open Settings (ALWAYS goes through fingerprint lock!)
        if (Regex("\\b(open settings|ultron settings|go to settings|show settings)\\b").containsMatchIn(lower) ||
            lower == "settings"
        ) {
            Events.logStep("Security", "[${mode.label}] Settings requires BIOMETRIC_STRONG fingerprint", "active")
            reply("Please verify your fingerprint to open Settings.", "Requested biometric Settings gate", stage = "Security")
            Events.requestOpenSettings()
            return
        }

        // 5. Instant offline answers (Rule 43: NEVER call Gemini)
        if (Regex("\\b(what time is it|current time|tell me the time|what's the time)\\b").containsMatchIn(lower) ||
            lower == "time"
        ) {
            val nowStr = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
            reply("It is $nowStr.", "Instant offline clock answer: $nowStr")
            return
        }
        if (Regex("\\b(what is the date|what's the date|today's date|what day is it|current date)\\b").containsMatchIn(lower) ||
            lower == "date"
        ) {
            val dateStr = SimpleDateFormat("EEEE, d MMMM yyyy", Locale.getDefault()).format(Date())
            reply("Today is $dateStr.", "Instant offline date answer: $dateStr")
            return
        }
        if (Regex("\\b(battery level|battery percentage|how much battery|check battery|battery status)\\b").containsMatchIn(lower) ||
            lower == "battery"
        ) {
            val (pct, charging) = readBattery(context)
            val stateWord = if (charging) "charging" else "not charging"
            reply(
                "Battery is at $pct percent and $stateWord.",
                "Battery read locally: $pct% ($stateWord)",
                stage = "Battery"
            )
            return
        }

        // 6. Target phone selection (default Phone 1 = phone in hand)
        val target = if (lower.contains("phone 2") || lower.contains("second phone") || lower.contains("other phone")) {
            Adb.TargetPhone.PHONE_2
        } else {
            Adb.TargetPhone.PHONE_1
        }

        // 7. Volume controls (report exact level, NEVER percentage!)
        if (handleVolumeCommand(context, lower, target, ::reply)) return

        // 8. Brightness controls (report exact level 0-255, NEVER percentage!)
        if (handleBrightnessCommand(context, lower, target, ::reply)) return

        // 9. Screen on ("wake the phone" shows lock screen ONLY)
        if (Regex("\\b(wake the phone|wake phone|screen on|turn on screen|turn on the screen|wake up)\\b")
                .containsMatchIn(lower)
        ) {
            val r = Adb.screenOn(context, target)
            val msg = if (r.ok) "Screen turned on. Please unlock with your fingerprint or face." else r.message
            reply(msg, r.command.ifEmpty { r.message }, stage = "Action", isError = !r.ok)
            return
        }

        // 10. Screen off (Phone 1 in hand via ADB slot 1)
        if (Regex("\\b(screen off|turn off screen|turn off the screen|sleep phone|put phone to sleep|sleep screen)\\b")
                .containsMatchIn(lower)
        ) {
            val r = Adb.screenOff(context, target)
            reply(r.message, r.command.ifEmpty { r.message }, stage = "Action", isError = !r.ok)
            return
        }

        // 11. Close app via ADB force-stop (Phone 1 default)
        val closeMatch = Regex("^(?:please\\s+)?(?:close|force stop|kill|stop app)\\s+(.+?)(?:\\s+on\\s+phone\\s+[12]|\\s+on\\s+(?:the\\s+)?other\\s+phone)?$")
            .find(lower)
        if (closeMatch != null) {
            val appQuery = closeMatch.groupValues[1].replace(Regex("\\b(the|app|application)\\b"), "").trim()
            if (appQuery.isNotEmpty() && appQuery != "listening") {
                val pkg = resolveAppPackage(context, appQuery)
                if (pkg == null) {
                    reply("I couldn't find an app named $appQuery.", "App not found: $appQuery", isError = true)
                    return
                }
                val r = Adb.closeApp(context, pkg, target)
                reply(r.message, r.command.ifEmpty { r.message }, isError = !r.ok)
                return
            }
        }

        // 12. Open app via ADB monkey launcher
        val openMatch = Regex("^(?:please\\s+)?(?:open|launch|start)\\s+(.+?)(?:\\s+on\\s+phone\\s+[12]|\\s+on\\s+(?:the\\s+)?other\\s+phone)?$")
            .find(lower)
        if (openMatch != null) {
            val appQuery = openMatch.groupValues[1].replace(Regex("\\b(the|app|application)\\b"), "").trim()
            if (appQuery.isNotEmpty() && !appQuery.contains("setting")) {
                val pkg = resolveAppPackage(context, appQuery)
                if (pkg == null) {
                    reply("I couldn't find an app named $appQuery.", "App not found: $appQuery", isError = true)
                    return
                }
                val r = Adb.openApp(context, pkg, target)
                reply(r.message, r.command.ifEmpty { r.message }, isError = !r.ok)
                return
            }
        }

        // 13. Friend mode: read recent messages / notifications & draft reply with approval
        if (Regex("\\b(read messages|check messages|any messages|recent messages|draft reply)\\b").containsMatchIn(lower)) {
            val recent = NotifListener.getRecent(4)
            if (recent.isEmpty()) {
                reply("No recent message notifications were captured yet.", "Friend mode: no notifications")
            } else {
                val summary = recent.joinToString(". ")
                reply("Recent notifications: $summary", "Friend mode read ${recent.size} notifications")
            }
            return
        }

        // 14. WhatsApp message with confirmation
        val waMatch = Regex(
            "(?:send\\s+(?:a\\s+)?whatsapp(?:\\s+message)?\\s+to|whatsapp\\s+message\\s+to|message\\s+on\\s+whatsapp\\s+to|draft\\s+reply\\s+to)\\s+(.+?)\\s+(?:saying|message|text|that)\\s+(.+)",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (waMatch != null) {
            val name = waMatch.groupValues[1].trim()
            val message = waMatch.groupValues[2].trim()
            handleWhatsAppRequest(context, name, message, mode == Events.Mode.FRIEND, ::reply)
            return
        }

        // 15. Newest file from Downloads -> share sheet with confirmation
        val fileMatch = Regex(
            "(?:take|send|share)\\s+(?:the\\s+)?(?:latest|newest|last)?\\s*file\\s+(?:from\\s+downloads?\\s+)?(?:and\\s+send\\s+it\\s+|and\\s+share\\s+it\\s+)?to\\s+(.+)",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (fileMatch != null && lower.contains("download")) {
            val name = fileMatch.groupValues[1].trim().trimEnd('.')
            handleFileShareRequest(context, name, ::reply)
            return
        }

        // 16. Copy last command from Claude, paste in Termux, run after confirmation (foreground only!)
        if (lower.contains("claude") && lower.contains("termux") &&
            (lower.contains("command") || lower.contains("clipboard") || lower.contains("copy"))
        ) {
            handleClaudeToTermux(context, ::reply)
            return
        }

        // 17. Attend incoming call
        if (Regex("\\b(attend|answer|pick up)\\s+(the\\s+)?call\\b").containsMatchIn(lower)) {
            Events.logStep("Action", "[${mode.label}] Attending incoming call on speakerphone", "active")
            CallHelper.attendIncomingCall(
                context = context,
                speakBlocking = { cb.onSpeakBlocking(it) },
                onStatus = { status ->
                    Events.logStep("Action", "[${mode.label}] $status", "ok")
                    Events.addChat("assistant", status)
                }
            )
            return
        }

        // 18. Update owner's saved call message by voice
        val callMsgMatch = Regex(
            "(?:set|change|update)\\s+(?:my\\s+)?(?:call|caller|busy)?\\s*message\\s+to\\s+(.+)",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (callMsgMatch != null) {
            val newMsg = callMsgMatch.groupValues[1].trim().trim('"')
            Prefs.setCallMessage(context, newMsg)
            reply("Saved your call message: $newMsg. ${CallHelper.ROUTING_NOTE}", "Updated owner call message")
            return
        }

        // 19. Dictionary voice commands
        if (handleDictionaryCommands(context, text, lower, ::reply)) return

        // 20. News search via Gemini
        if (Regex("\\b(what is the news|what's the news|latest news|today's news|tell me the news|news)\\b")
                .containsMatchIn(lower)
        ) {
            Events.setState(Events.UiState.THINKING, "Searching news...")
            Events.emitAssistantStream("", reset = true)
            val news = Brain.fetchNews(context) { sentence ->
                Events.emitAssistantStream("$sentence ", reset = false)
                if (shouldSpeakInMode(mode, false)) {
                    Events.setState(Events.UiState.SPEAKING, "Speaking")
                    cb.onSpeakStreamChunk(sentence)
                }
            }
            if (news.ok) {
                Events.logStep("Action", "[${mode.label}] News ready — ${news.traceDetail}", "ok")
                Events.addChat("assistant", news.text)
            } else {
                reply(news.text, news.traceDetail, stage = "Action", isError = true)
            }
            return
        }

        // 21. Reminder / alarm / calendar event (always reads back date & time)
        if (Regex("\\b(set a reminder|remind me|set an alarm|create reminder|calendar event|schedule)\\b")
                .containsMatchIn(lower)
        ) {
            handleReminder(context, text, lower, ::reply)
            return
        }

        // 22. Fast streaming Gemini conversation (3.5-flash-lite -> 3.5-flash -> non-2.5 discovered)
        val isEmergency = EMERGENCY_PATTERN.containsMatchIn(text)
        Events.setState(Events.UiState.THINKING, "Thinking")
        Events.emitAssistantStream("", reset = true)
        var firstChunkLogged = false
        val startMs = System.currentTimeMillis()
        val result = Brain.askStreaming(
            context = context,
            prompt = text,
            mode = mode,
            onDelta = { delta -> Events.emitAssistantStream(delta, reset = false) },
            onSentence = { sentence ->
                if (!firstChunkLogged) {
                    firstChunkLogged = true
                    val ttft = System.currentTimeMillis() - startMs
                    Events.logStep("Action", "[${mode.label}] First speech ready in ${ttft}ms", "active")
                }
                if (shouldSpeakInMode(mode, isEmergency)) {
                    Events.setState(Events.UiState.SPEAKING, "Speaking")
                    cb.onSpeakStreamChunk(sentence)
                }
            }
        )
        if (result.ok) {
            val totalMs = System.currentTimeMillis() - startMs
            Events.logStep("Action", "[${mode.label}] ${result.traceDetail} (${totalMs}ms)", "ok")
            Events.addChat("assistant", result.text)
        } else {
            // Exact model + HTTP code ONLY in Live Pipeline Trace; spoken error in plain words ONCE!
            reply(
                spokenText = result.text,
                traceDetail = result.traceDetail,
                stage = "Action",
                isError = true
            )
        }
    }

    private fun handleVolumeCommand(
        context: Context,
        lower: String,
        target: Adb.TargetPhone,
        reply: (String, String, String, Boolean, Boolean) -> Unit
    ): Boolean {
        if (!lower.contains("volume") && lower != "mute" && lower != "unmute") return false

        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = audio.getStreamVolume(AudioManager.STREAM_MUSIC)

        val setMatch = Regex("volume\\s+(?:to\\s+|at\\s+|level\\s+)?(\\d{1,2})").find(lower)
        val newVol = when {
            lower.contains("max volume") || lower.contains("full volume") -> maxVol
            lower.contains("mute") || lower.contains("volume zero") -> 0
            setMatch != null -> setMatch.groupValues[1].toInt().coerceIn(0, maxVol)
            Regex("\\b(increase|up|raise|higher|louder|turn up|boost)\\b").containsMatchIn(lower) ->
                (curVol + 2).coerceIn(0, maxVol)
            Regex("\\b(decrease|down|lower|quieter|turn down|reduce)\\b").containsMatchIn(lower) ->
                (curVol - 2).coerceIn(0, maxVol)
            Regex("\\b(what is|check|current)\\b").containsMatchIn(lower) -> {
                reply("Volume is now at level $curVol of $maxVol.", "Read volume level $curVol/$maxVol", "Action", false, false)
                return true
            }
            else -> return false
        }

        // Apply directly on Phone 1 immediately for instant feedback, AND send ADB command if slot configured
        if (target == Adb.TargetPhone.PHONE_1) {
            try {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, newVol, 0)
            } catch (_: Exception) {
            }
        }
        val adbSlotSet = when (target) {
            Adb.TargetPhone.PHONE_1 -> Prefs.getPhone1AdbId(context).isNotEmpty()
            Adb.TargetPhone.PHONE_2 -> Prefs.getPhone2AdbId(context).isNotEmpty()
        }
        if (adbSlotSet) {
            val r = Adb.setVolume(context, newVol, maxVol, target)
            val trace = r.command.ifEmpty { r.message }
            reply("Volume is now at level $newVol of $maxVol.", trace, "Action", !r.ok && target == Adb.TargetPhone.PHONE_2, false)
        } else if (target == Adb.TargetPhone.PHONE_1) {
            reply(
                "Volume is now at level $newVol of $maxVol.",
                "Local AudioManager set stream 3 to level $newVol/$maxVol",
                "Action",
                false,
                false
            )
        } else {
            reply("Phone 2 ADB ID is not set. Add it in Ultron Settings.", "Phone 2 ADB ID missing", "Action", true, false)
        }
        return true
    }

    private fun handleBrightnessCommand(
        context: Context,
        lower: String,
        target: Adb.TargetPhone,
        reply: (String, String, String, Boolean, Boolean) -> Unit
    ): Boolean {
        if (!lower.contains("brightness")) return false

        val cur = try {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        } catch (_: Exception) {
            128
        }
        val setMatch = Regex("brightness\\s+(?:to\\s+|at\\s+|level\\s+)?(\\d{1,3})").find(lower)
        val newLevel = when {
            setMatch != null -> setMatch.groupValues[1].toInt().coerceIn(0, 255)
            Regex("\\b(max|full)\\b").containsMatchIn(lower) -> 255
            Regex("\\b(min|lowest|dim)\\b").containsMatchIn(lower) -> 15
            Regex("\\b(increase|up|raise|higher|brighter|turn up)\\b").containsMatchIn(lower) ->
                (cur + 40).coerceIn(0, 255)
            Regex("\\b(decrease|down|lower|darker|turn down|reduce)\\b").containsMatchIn(lower) ->
                (cur - 40).coerceIn(0, 255)
            else -> {
                reply("Brightness is now at level $cur of 255.", "Read brightness level $cur/255", "Action", false, false)
                return true
            }
        }

        val r = Adb.setBrightness(context, newLevel, target)
        val trace = r.command.ifEmpty { r.message }
        val spoken = if (r.ok) "Brightness is now at level $newLevel of 255." else r.message
        reply(spoken, trace, "Action", !r.ok, false)
        return true
    }

    private fun setMode(
        context: Context,
        newMode: Events.Mode,
        reply: (String, String) -> Unit
    ) {
        Prefs.setMode(context, newMode)
        Events.setMode(newMode)
        reply(newMode.statusLine, "Switched mode to ${newMode.label}")
    }

    private fun shouldSpeakInMode(mode: Events.Mode, isEmergency: Boolean): Boolean = when (mode) {
        Events.Mode.CLASS -> false
        Events.Mode.GAME -> isEmergency
        Events.Mode.NORMAL,
        Events.Mode.PROFESSIONAL,
        Events.Mode.FRIEND -> true
    }

    fun confirmPendingById(context: Context, id: String, cb: Callbacks) {
        if (pendingOpId == id && pendingOp != null) {
            executePending(context, id, cb)
        }
    }

    fun cancelPending(cb: Callbacks? = null) {
        pendingOp = null
        pendingOpId = null
        UltronAccessibility.disarmSend()
        Events.setPending(null)
        if (cb != null) {
            Events.logStep("Action", "[${Events.currentMode.label}] Cancelled pending action", "warn")
            Events.addChat("assistant", "Cancelled.")
            if (shouldSpeakInMode(Events.currentMode, false)) {
                cb.onSpeakStreamChunk("Cancelled.")
            }
        }
    }

    private fun executePending(context: Context, id: String, cb: Callbacks) {
        val op = pendingOp ?: return
        if (pendingOpId != id) return
        pendingOp = null
        pendingOpId = null
        Events.setPending(null)
        val mode = Events.currentMode

        fun finish(msg: String, trace: String, isError: Boolean = false) {
            Events.logStep("Action", "[${mode.label}] $trace", if (isError) "error" else "ok")
            Events.addChat("assistant", msg)
            if (shouldSpeakInMode(mode, false)) cb.onSpeakStreamChunk(msg)
        }

        when (op) {
            is PendingOp.WhatsApp -> launchWhatsApp(context, op.name, op.phoneDigits, op.message, ::finish)
            is PendingOp.FriendReply -> launchWhatsApp(context, op.contactName, op.phoneDigits, op.replyText, ::finish)

            is PendingOp.FileShare -> {
                try {
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        op.file
                    )
                    val mime = guessMime(op.file.name)
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, op.file.name)
                        if (!op.phoneDigits.isNullOrEmpty()) {
                            putExtra("jid", "${op.phoneDigits}@s.whatsapp.net")
                        }
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(sendIntent, "Send ${op.file.name} to ${op.contactName}").apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(chooser)
                    finish("Opening share sheet for ${op.file.name} to ${op.contactName}.", "Shared ${op.file.name}")
                } catch (e: Exception) {
                    finish("Could not share that file right now.", "File share error: ${e.message}", isError = true)
                }
            }

            is PendingOp.TermuxCmd -> {
                val r = Adb.runTermuxCommand(context, op.command)
                finish(r.message, "Termux: ${op.command}", isError = !r.ok)
            }
        }
    }

    private fun launchWhatsApp(
        context: Context,
        name: String,
        digits: String,
        message: String,
        finish: (String, String, Boolean) -> Unit
    ) {
        try {
            val encoded = URLEncoder.encode(message, "UTF-8")
            val uri = Uri.parse("https://wa.me/$digits?text=$encoded")
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.whatsapp")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            UltronAccessibility.armWhatsAppSend(15_000L)
            context.startActivity(intent)
            val note = if (UltronAccessibility.isEnabled()) {
                "Opening WhatsApp to send your message to $name."
            } else {
                "Opening WhatsApp for $name. Enable Ultron Send Helper in Accessibility for auto-send."
            }
            finish(note, "Launched wa.me for $name", false)
        } catch (e: Exception) {
            UltronAccessibility.disarmSend()
            finish("Could not open WhatsApp on this phone.", "WhatsApp error: ${e.message}", true)
        }
    }

    private fun handleWhatsAppRequest(
        context: Context,
        name: String,
        message: String,
        isFriendDraft: Boolean,
        reply: (String, String, String, Boolean, Boolean) -> Unit
    ) {
        val contact = findContact(context, name)
        if (contact == null) {
            reply("I couldn't find a phone number for $name in your contacts.", "Contact not found: $name", "Action", true, false)
            return
        }
        val digits = normalizePhoneDigits(contact.second)
        val id = UUID.randomUUID().toString()
        pendingOpId = id
        pendingOp = if (isFriendDraft) {
            PendingOp.FriendReply(contact.first, digits, message)
        } else {
            PendingOp.WhatsApp(contact.first, digits, message)
        }
        val title = if (isFriendDraft) "Approve Friend Mode reply to ${contact.first}?" else "Send WhatsApp to ${contact.first}?"
        Events.setPending(
            Events.PendingConfirmation(
                id = id,
                title = title,
                detail = "Number: +$digits\nMessage: \"$message\"",
                kind = if (isFriendDraft) "friend_reply" else "whatsapp"
            )
        )
        reply(
            "Ready to send a WhatsApp message to ${contact.first} saying: $message. Should I send it?",
            "Confirmation required before sending to ${contact.first}",
            "Security",
            false,
            false
        )
    }

    private fun handleFileShareRequest(
        context: Context,
        name: String,
        reply: (String, String, String, Boolean, Boolean) -> Unit
    ) {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val newest = downloadsDir?.listFiles()
            ?.filter { it.isFile }
            ?.maxByOrNull { it.lastModified() }
        if (newest == null) {
            reply("I couldn't find any files in Downloads.", "Downloads empty or permission missing", "Action", true, false)
            return
        }
        val contact = findContact(context, name)
        val displayName = contact?.first ?: name
        val digits = contact?.second?.let { normalizePhoneDigits(it) }
        val id = UUID.randomUUID().toString()
        pendingOpId = id
        pendingOp = PendingOp.FileShare(newest, displayName, digits)
        Events.setPending(
            Events.PendingConfirmation(
                id = id,
                title = "Send ${newest.name} to $displayName?",
                detail = "Newest file in Downloads (${newest.length() / 1024} KB). Opens Android share sheet.",
                kind = "file_share"
            )
        )
        reply(
            "I found ${newest.name} in Downloads to send to $displayName. Should I open the share sheet?",
            "Confirmation required to share ${newest.name}",
            "Security",
            false,
            false
        )
    }

    private fun handleClaudeToTermux(
        context: Context,
        reply: (String, String, String, Boolean, Boolean) -> Unit
    ) {
        if (!Events.isAppInForeground) {
            reply(
                "Open Ultron first so I can read the clipboard safely.",
                "Blocked background clipboard read (Android restriction)",
                "Security",
                true,
                false
            )
            return
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
        if (clipText.isEmpty()) {
            reply("Your clipboard is empty. Copy the command from Claude first.", "Clipboard empty", "Action", true, false)
            return
        }
        val id = UUID.randomUUID().toString()
        pendingOpId = id
        pendingOp = PendingOp.TermuxCmd(clipText)
        Events.setPending(
            Events.PendingConfirmation(
                id = id,
                title = "Run command in Termux?",
                detail = clipText,
                kind = "termux"
            )
        )
        reply(
            "I copied this command: $clipText. Confirm before I run it in Termux.",
            "Waiting for confirmation to run Termux command",
            "Security",
            false,
            false
        )
    }

    private fun handleDictionaryCommands(
        context: Context,
        text: String,
        lower: String,
        reply: (String, String, String, Boolean, Boolean) -> Unit
    ): Boolean {
        val db = UltronDb.get(context)
        if (lower.contains("make a new dictionary") || lower.contains("create a dictionary") || lower.contains("new dictionary")) {
            val words = db.listWords()
            reply(
                "Your custom dictionary is ready with ${words.size} saved words. Say add followed by a word or name to save it.",
                "Dictionary ready (${words.size} words)",
                "Action",
                false,
                false
            )
            return true
        }
        val addMatch = Regex("add\\s+(.+?)\\s+to\\s+(?:my\\s+|the\\s+)?dictionary", RegexOption.IGNORE_CASE).find(text)
        if (addMatch != null) {
            val word = addMatch.groupValues[1].trim().trim('"', '\'', '.')
            val ok = db.addWord(word)
            val msg = if (ok) "Added $word to your dictionary." else "$word is already in your dictionary."
            reply(msg, msg, "Action", false, false)
            return true
        }
        val removeMatch = Regex("(?:remove|delete)\\s+(.+?)\\s+from\\s+(?:my\\s+|the\\s+)?dictionary", RegexOption.IGNORE_CASE).find(text)
        if (removeMatch != null) {
            val word = removeMatch.groupValues[1].trim().trim('"', '\'', '.')
            val ok = db.removeWord(word)
            val msg = if (ok) "Removed $word from your dictionary." else "$word was not in your dictionary."
            reply(msg, msg, "Action", false, false)
            return true
        }
        if (lower.contains("list dictionary") || lower.contains("read dictionary") || lower.contains("show dictionary")) {
            val words = db.listWords()
            val msg = if (words.isEmpty()) "Your dictionary is empty." else "Your dictionary has: ${words.joinToString(", ")}."
            reply(msg, msg, "Action", false, false)
            return true
        }
        return false
    }

    private fun handleReminder(
        context: Context,
        text: String,
        lower: String,
        reply: (String, String, String, Boolean, Boolean) -> Unit
    ) {
        val cal = Calendar.getInstance()
        val now = Calendar.getInstance()

        var hasTime = false
        val inMin = Regex("in\\s+(\\d+)\\s+minute").find(lower)
        val inHr = Regex("in\\s+(\\d+)\\s+hour").find(lower)
        if (inMin != null) {
            cal.add(Calendar.MINUTE, inMin.groupValues[1].toInt())
            hasTime = true
        } else if (inHr != null) {
            cal.add(Calendar.HOUR_OF_DAY, inHr.groupValues[1].toInt())
            hasTime = true
        }
        if (lower.contains("tomorrow")) cal.add(Calendar.DAY_OF_YEAR, 1)

        val clockMatch = Regex("(?:at\\s+)?(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?").find(lower)
        if (!hasTime && clockMatch != null) {
            var hour = clockMatch.groupValues[1].toInt()
            val minute = clockMatch.groupValues[2].toIntOrNull() ?: 0
            val ampm = clockMatch.groupValues[3]
            if (ampm == "pm" && hour in 1..11) hour += 12
            if (ampm == "am" && hour == 12) hour = 0
            if (hour in 0..23 && minute in 0..59) {
                cal.set(Calendar.HOUR_OF_DAY, hour)
                cal.set(Calendar.MINUTE, minute)
                cal.set(Calendar.SECOND, 0)
                if (cal.before(now) && !lower.contains("tomorrow")) cal.add(Calendar.DAY_OF_YEAR, 1)
                hasTime = true
            }
        }
        if (!hasTime) {
            cal.add(Calendar.HOUR_OF_DAY, 1)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
        }

        val label = text
            .replace(Regex("(set a reminder to|set a reminder for|remind me to|remind me|set an alarm for|set an alarm|create reminder)", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\b(tomorrow|today|at\\s+\\d{1,2}(:\\d{2})?\\s*(am|pm)?|in\\s+\\d+\\s+(minute|hour)s?)\\b", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifEmpty { "Ultron reminder" }

        val dateFmt = SimpleDateFormat("EEEE, d MMMM yyyy 'at' h:mm a", Locale.getDefault())
        val readBack = dateFmt.format(cal.time)

        try {
            if (lower.contains("alarm")) {
                val alarmIntent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, cal.get(Calendar.HOUR_OF_DAY))
                    putExtra(AlarmClock.EXTRA_MINUTES, cal.get(Calendar.MINUTE))
                    putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(alarmIntent)
                reply("Alarm set for $label on $readBack.", "Alarm created: $readBack", "Action", false, false)
            } else {
                val calIntent = Intent(Intent.ACTION_INSERT).apply {
                    data = CalendarContract.Events.CONTENT_URI
                    putExtra(CalendarContract.Events.TITLE, label)
                    putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, cal.timeInMillis)
                    putExtra(CalendarContract.EXTRA_EVENT_END_TIME, cal.timeInMillis + 30 * 60 * 1000L)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(calIntent)
                reply("Reminder ready: $label on $readBack.", "Calendar event created: $readBack", "Action", false, false)
            }
        } catch (e: Exception) {
            reply("Could not create the reminder for $readBack.", "Reminder error: ${e.message}", "Action", true, false)
        }
    }

    private fun readBattery(context: Context): Pair<Int, Boolean> {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else 0
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return pct to charging
    }

    private fun resolveAppPackage(context: Context, query: String): String? {
        val q = query.trim().lowercase(Locale.getDefault())
        val shortcuts = mapOf(
            "whatsapp" to "com.whatsapp",
            "youtube" to "com.google.android.youtube",
            "chrome" to "com.android.chrome",
            "termux" to "com.termux",
            "claude" to "com.anthropic.claude",
            "camera" to "com.android.camera",
            "maps" to "com.google.android.apps.maps",
            "gmail" to "com.google.android.gm",
            "telegram" to "org.telegram.messenger",
            "instagram" to "com.instagram.android",
            "spotify" to "com.spotify.music"
        )
        shortcuts[q]?.let { pkg -> if (isInstalled(context, pkg)) return pkg }
        val pm = context.packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launchIntent, 0)
        var containsMatch: String? = null
        for (ri in apps) {
            val label = ri.loadLabel(pm).toString().lowercase(Locale.getDefault())
            val pkg = ri.activityInfo.packageName
            if (label == q) return pkg
            if (label.contains(q) && containsMatch == null) containsMatch = pkg
        }
        return containsMatch ?: shortcuts[q]
    }

    private fun isInstalled(context: Context, pkg: String): Boolean = try {
        context.packageManager.getPackageInfo(pkg, 0); true
    } catch (_: Exception) {
        false
    }

    private fun findContact(context: Context, nameQuery: String): Pair<String, String>? {
        val hasPerm = ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) return null
        val q = nameQuery.trim().lowercase(Locale.getDefault())
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            ),
            null, null, null
        )?.use { c ->
            var partial: Pair<String, String>? = null
            while (c.moveToNext()) {
                val n = c.getString(0) ?: continue
                val num = c.getString(1) ?: continue
                if (n.equals(q, ignoreCase = true)) return n to num
                if (n.lowercase(Locale.getDefault()).contains(q) && partial == null) {
                    partial = n to num
                }
            }
            return partial
        }
        return null
    }

    private fun normalizePhoneDigits(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return if (digits.length == 10) "91$digits" else digits
    }

    private fun guessMime(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.getDefault())
        return when (ext) {
            "pdf" -> "application/pdf"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "mp4" -> "video/mp4"
            "mp3" -> "audio/mpeg"
            "zip" -> "application/zip"
            "txt" -> "text/plain"
            else -> "*/*"
        }
    }

    private fun isConfirmPhrase(lower: String): Boolean =
        Regex("^(yes|yeah|yep|confirm|send it|run it|do it|go ahead|ok send|okay send|proceed)\\b")
            .containsMatchIn(lower)

    private fun isCancelPhrase(lower: String): Boolean =
        Regex("^(no|nope|cancel|don't|do not|stop|abort|never mind)\\b")
            .containsMatchIn(lower)
}
