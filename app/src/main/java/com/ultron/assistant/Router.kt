package com.ultron.assistant

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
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
 * Deterministic command router + fast streaming Gemini fallback.
 * Strictly forbids phone unlocking, password entry, or bypassing Settings fingerprint lock.
 */
object Router {

    private sealed class PendingOp {
        data class WhatsApp(val name: String, val phoneDigits: String, val message: String) : PendingOp()
        data class FileShare(val file: File, val contactName: String, val phoneDigits: String?) : PendingOp()
        data class TermuxCmd(val command: String) : PendingOp()
    }

    @Volatile
    private var pendingOpId: String? = null

    @Volatile
    private var pendingOp: PendingOp? = null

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

        // 1. Refuse any unlock / password / Settings bypass requests immediately
        if (Regex("\\b(unlock|enter password|type password|enter pin|type pin|bypass lock|face unlock|voice unlock)\\b")
                .containsMatchIn(lower)
        ) {
            replyInstant(
                "I cannot unlock your phone or type a password. I can only turn the screen on so you can unlock it with your fingerprint or face.",
                cb,
                "Blocked unlock/password request"
            )
            return
        }

        // 2. Stop listening command
        if (lower.contains("stop listening") || lower.contains("ultron stop")) {
            Events.logStep("Route", "Matched: stop listening", "ok")
            replyInstant("Stopping background listening.", cb, "Stopped UltronService loop")
            cb.onStopListening()
            return
        }

        // 3. Open Settings (ALWAYS goes through fingerprint lock in MainActivity)
        if (Regex("\\b(open settings|ultron settings|go to settings|show settings)\\b").containsMatchIn(lower) ||
            lower == "settings"
        ) {
            Events.logStep("Route", "Matched: open settings (fingerprint required)", "ok")
            replyInstant("Please verify your fingerprint to open Settings.", cb, "Requested biometric Settings gate")
            Events.requestOpenSettings()
            return
        }

        // 4. Target phone selection (default Phone 1)
        val target = if (lower.contains("phone 2") || lower.contains("second phone") || lower.contains("other phone")) {
            Adb.TargetPhone.PHONE_2
        } else {
            Adb.TargetPhone.PHONE_1
        }

        // 5. Screen on ("wake the phone" shows lock screen ONLY)
        if (Regex("\\b(wake the phone|wake phone|screen on|turn on screen|turn on the screen|wake up)\\b")
                .containsMatchIn(lower)
        ) {
            Events.logStep("Route", "Matched: ADB screen on ($target)", "active")
            val r = Adb.screenOn(context, target)
            val msg = if (r.ok) {
                "Screen turned on. Please unlock with your fingerprint or face."
            } else r.message
            replyInstant(msg, cb, r.command.ifEmpty { r.message }, isError = !r.ok)
            return
        }

        // 6. Screen off
        if (Regex("\\b(screen off|turn off screen|turn off the screen|sleep phone|put phone to sleep|sleep screen)\\b")
                .containsMatchIn(lower)
        ) {
            Events.logStep("Route", "Matched: ADB screen off ($target)", "active")
            val r = Adb.screenOff(context, target)
            replyInstant(r.message, cb, r.command.ifEmpty { r.message }, isError = !r.ok)
            return
        }

        // 7. Close app via ADB force-stop
        val closeMatch = Regex("^(?:please\\s+)?(?:close|force stop|kill|stop app)\\s+(.+?)(?:\\s+on\\s+phone\\s+[12]|\\s+on\\s+(?:the\\s+)?other\\s+phone)?$")
            .find(lower)
        if (closeMatch != null) {
            val appQuery = closeMatch.groupValues[1].replace(Regex("\\b(the|app|application)\\b"), "").trim()
            if (appQuery.isNotEmpty() && appQuery != "listening") {
                val pkg = resolveAppPackage(context, appQuery)
                if (pkg == null) {
                    replyInstant("I couldn't find an installed app named $appQuery.", cb, "App not found: $appQuery", isError = true)
                    return
                }
                Events.logStep("Route", "Matched: ADB force-stop $pkg ($target)", "active")
                val r = Adb.closeApp(context, pkg, target)
                replyInstant(r.message, cb, r.command.ifEmpty { r.message }, isError = !r.ok)
                return
            }
        }

        // 8. Open app via ADB monkey launcher
        val openMatch = Regex("^(?:please\\s+)?(?:open|launch|start)\\s+(.+?)(?:\\s+on\\s+phone\\s+[12]|\\s+on\\s+(?:the\\s+)?other\\s+phone)?$")
            .find(lower)
        if (openMatch != null) {
            val appQuery = openMatch.groupValues[1].replace(Regex("\\b(the|app|application)\\b"), "").trim()
            if (appQuery.isNotEmpty() && !appQuery.contains("setting")) {
                val pkg = resolveAppPackage(context, appQuery)
                if (pkg == null) {
                    replyInstant("I couldn't find an installed app named $appQuery.", cb, "App not found: $appQuery", isError = true)
                    return
                }
                Events.logStep("Route", "Matched: ADB open $pkg ($target)", "active")
                val r = Adb.openApp(context, pkg, target)
                replyInstant(r.message, cb, r.command.ifEmpty { r.message }, isError = !r.ok)
                return
            }
        }

        // 9. WhatsApp message with confirmation
        val waMatch = Regex(
            "(?:send\\s+(?:a\\s+)?whatsapp(?:\\s+message)?\\s+to|whatsapp\\s+message\\s+to|message\\s+on\\s+whatsapp\\s+to)\\s+(.+?)\\s+(?:saying|message|text|that)\\s+(.+)",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (waMatch != null) {
            val name = waMatch.groupValues[1].trim()
            val message = waMatch.groupValues[2].trim()
            handleWhatsAppRequest(context, name, message, cb)
            return
        }

        // 10. Take newest file from Downloads and send to <name> with confirmation
        val fileMatch = Regex(
            "(?:take|send|share)\\s+(?:the\\s+)?(?:latest|newest|last)?\\s*file\\s+(?:from\\s+downloads?\\s+)?(?:and\\s+send\\s+it\\s+|and\\s+share\\s+it\\s+)?to\\s+(.+)",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (fileMatch != null && lower.contains("download")) {
            val name = fileMatch.groupValues[1].trim().trimEnd('.')
            handleFileShareRequest(context, name, cb)
            return
        }

        // 11. Copy last command from Claude, paste in Termux, and run it (foreground clipboard only!)
        if (lower.contains("claude") && lower.contains("termux") && (lower.contains("command") || lower.contains("clipboard") || lower.contains("copy"))) {
            handleClaudeToTermux(context, cb)
            return
        }

        // 12. Attend incoming call
        if (Regex("\\b(attend|answer|pick up)\\s+(the\\s+)?call\\b").containsMatchIn(lower)) {
            Events.logStep("Route", "Matched: attend call on speakerphone", "active")
            CallHelper.attendIncomingCall(
                context = context,
                speakBlocking = { cb.onSpeakBlocking(it) },
                onStatus = { status ->
                    Events.logStep("Call", status, "ok")
                    Events.addChat("assistant", status)
                }
            )
            return
        }

        // 13. Update owner's saved call message by voice
        val callMsgMatch = Regex(
            "(?:set|change|update)\\s+(?:my\\s+)?(?:call|caller|busy)?\\s*message\\s+to\\s+(.+)",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (callMsgMatch != null) {
            val newMsg = callMsgMatch.groupValues[1].trim().trim('"')
            Prefs.setCallMessage(context, newMsg)
            replyInstant(
                "Saved your call message: $newMsg. ${CallHelper.ROUTING_NOTE}",
                cb,
                "Updated owner call message"
            )
            return
        }

        // 14. Custom dictionary commands
        if (handleDictionaryCommands(context, text, lower, cb)) return

        // 15. News search via Gemini Google Search grounding
        if (Regex("\\b(what is the news|what's the news|latest news|today's news|tell me the news|news)\\b")
                .containsMatchIn(lower)
        ) {
            Events.logStep("Route", "Matched: Gemini news search", "active")
            Events.setState(Events.UiState.THINKING, "Searching latest news…")
            Events.emitAssistantStream("", reset = true)
            val news = Brain.fetchNews(context) { sentence ->
                Events.emitAssistantStream("$sentence ", reset = false)
                cb.onSpeakStreamChunk(sentence)
            }
            if (news.ok) {
                Events.logStep("Brain", "News fetched via ${news.model} (${news.apiVersion}) HTTP ${news.httpCode}", "ok")
                Events.addChat("assistant", news.text)
            } else {
                replyInstant(news.text, cb, news.text, isError = true)
            }
            return
        }

        // 16. Set reminder / alarm / calendar event (always reads back date & time!)
        if (Regex("\\b(set a reminder|remind me|set an alarm|create reminder|calendar event|schedule)\\b")
                .containsMatchIn(lower)
        ) {
            handleReminder(context, text, lower, cb)
            return
        }

        // 17. General fast streaming Gemini chat
        Events.logStep("Route", "Sending to fast Gemini model (streaming)", "active")
        Events.setState(Events.UiState.THINKING, "Thinking…")
        Events.emitAssistantStream("", reset = true)
        var firstChunkLogged = false
        val startMs = System.currentTimeMillis()
        val result = Brain.askStreaming(
            context = context,
            prompt = text,
            onDelta = { delta ->
                Events.emitAssistantStream(delta, reset = false)
            },
            onSentence = { sentence ->
                if (!firstChunkLogged) {
                    firstChunkLogged = true
                    val ttft = System.currentTimeMillis() - startMs
                    Events.logStep("Speak", "First sentence ready in ${ttft}ms — speaking now", "ok")
                    Events.setState(Events.UiState.SPEAKING, "Speaking…")
                }
                cb.onSpeakStreamChunk(sentence)
            }
        )
        if (result.ok) {
            val totalMs = System.currentTimeMillis() - startMs
            Events.logStep(
                "Brain",
                "Done via ${result.model} (${result.apiVersion}) HTTP ${result.httpCode} in ${totalMs}ms",
                "ok"
            )
            Events.addChat("assistant", result.text)
        } else {
            replyInstant(result.text, cb, result.text, isError = true)
        }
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
            replyInstant("Cancelled.", cb, "Owner cancelled pending action")
        }
    }

    private fun executePending(context: Context, id: String, cb: Callbacks) {
        val op = pendingOp ?: return
        if (pendingOpId != id) return
        pendingOp = null
        pendingOpId = null
        Events.setPending(null)

        when (op) {
            is PendingOp.WhatsApp -> {
                try {
                    val encoded = URLEncoder.encode(op.message, "UTF-8")
                    val uri = Uri.parse("https://wa.me/${op.phoneDigits}?text=$encoded")
                    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                        setPackage("com.whatsapp")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    UltronAccessibility.armWhatsAppSend(15_000L)
                    context.startActivity(intent)
                    val note = if (UltronAccessibility.isEnabled()) {
                        "Opening WhatsApp to send your message to ${op.name}."
                    } else {
                        "Opening WhatsApp with your message to ${op.name}. Turn on Ultron Send Helper in Accessibility for auto-send."
                    }
                    replyInstant(note, cb, "Launched wa.me for ${op.name}")
                } catch (e: Exception) {
                    UltronAccessibility.disarmSend()
                    replyInstant("Could not open WhatsApp: ${e.message}", cb, "WhatsApp error", isError = true)
                }
            }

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
                    replyInstant(
                        "Opening share sheet for ${op.file.name} to ${op.contactName}.",
                        cb,
                        "Shared ${op.file.name}"
                    )
                } catch (e: Exception) {
                    replyInstant("Could not share file: ${e.message}", cb, "File share error", isError = true)
                }
            }

            is PendingOp.TermuxCmd -> {
                val r = Adb.runTermuxCommand(context, op.command)
                replyInstant(r.message, cb, "Termux: ${op.command}", isError = !r.ok)
            }
        }
    }

    private fun handleWhatsAppRequest(context: Context, name: String, message: String, cb: Callbacks) {
        val contact = findContact(context, name)
        if (contact == null) {
            replyInstant("I couldn't find a phone number for $name in your contacts.", cb, "Contact not found: $name", isError = true)
            return
        }
        val digits = normalizePhoneDigits(contact.second)
        val id = UUID.randomUUID().toString()
        pendingOpId = id
        pendingOp = PendingOp.WhatsApp(contact.first, digits, message)
        Events.setPending(
            Events.PendingConfirmation(
                id = id,
                title = "Send WhatsApp to ${contact.first}?",
                detail = "Number: +$digits\nMessage: \"$message\"",
                kind = "whatsapp"
            )
        )
        replyInstant(
            "Ready to send a WhatsApp message to ${contact.first} saying: $message. Should I send it?",
            cb,
            "Waiting for confirmation to message ${contact.first}"
        )
    }

    private fun handleFileShareRequest(context: Context, name: String, cb: Callbacks) {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val newest = downloadsDir?.listFiles()
            ?.filter { it.isFile }
            ?.maxByOrNull { it.lastModified() }
        if (newest == null) {
            replyInstant("I couldn't find any files in Downloads (or storage permission is missing).", cb, "Downloads empty/inaccessible", isError = true)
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
        replyInstant(
            "I found ${newest.name} in Downloads to send to $displayName. Should I open the share sheet?",
            cb,
            "Waiting for confirmation to share ${newest.name}"
        )
    }

    private fun handleClaudeToTermux(context: Context, cb: Callbacks) {
        if (!Events.isAppInForeground) {
            replyInstant(
                "Open Ultron first so I can safely read the clipboard while the app is in the foreground.",
                cb,
                "Blocked background clipboard read",
                isError = true
            )
            return
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
        if (clipText.isEmpty()) {
            replyInstant("Your clipboard is empty. Copy the command from Claude first.", cb, "Clipboard empty", isError = true)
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
        replyInstant(
            "I found this command on the clipboard: $clipText. Confirm before I run it in Termux.",
            cb,
            "Waiting for Termux run confirmation"
        )
    }

    private fun handleDictionaryCommands(context: Context, text: String, lower: String, cb: Callbacks): Boolean {
        val db = UltronDb.get(context)
        if (lower.contains("make a new dictionary") || lower.contains("create a dictionary") || lower.contains("new dictionary")) {
            val words = db.listWords()
            replyInstant(
                "Your custom dictionary is ready with ${words.size} saved words. Say 'add' followed by a word or name to save it.",
                cb,
                "Dictionary ready (${words.size} words)"
            )
            return true
        }
        val addMatch = Regex("add\\s+(.+?)\\s+to\\s+(?:my\\s+|the\\s+)?dictionary", RegexOption.IGNORE_CASE).find(text)
        if (addMatch != null) {
            val word = addMatch.groupValues[1].trim().trim('"', '\'', '.')
            val ok = db.addWord(word)
            val msg = if (ok) "Added $word to your dictionary." else "$word is already in your dictionary."
            replyInstant(msg, cb, msg)
            return true
        }
        val removeMatch = Regex("(?:remove|delete)\\s+(.+?)\\s+from\\s+(?:my\\s+|the\\s+)?dictionary", RegexOption.IGNORE_CASE).find(text)
        if (removeMatch != null) {
            val word = removeMatch.groupValues[1].trim().trim('"', '\'', '.')
            val ok = db.removeWord(word)
            val msg = if (ok) "Removed $word from your dictionary." else "$word was not in your dictionary."
            replyInstant(msg, cb, msg)
            return true
        }
        if (lower.contains("list dictionary") || lower.contains("read dictionary") || lower.contains("show dictionary")) {
            val words = db.listWords()
            val msg = if (words.isEmpty()) "Your dictionary is empty." else "Your dictionary has: ${words.joinToString(", ")}."
            replyInstant(msg, cb, msg)
            return true
        }
        return false
    }

    private fun handleReminder(context: Context, text: String, lower: String, cb: Callbacks) {
        val cal = Calendar.getInstance()
        val now = Calendar.getInstance()

        // Parse simple relative or clock times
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

        if (lower.contains("tomorrow")) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }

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
                if (cal.before(now) && !lower.contains("tomorrow")) {
                    cal.add(Calendar.DAY_OF_YEAR, 1)
                }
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
                replyInstant("Alarm set for $label on $readBack.", cb, "Alarm: $readBack")
            } else {
                val calIntent = Intent(Intent.ACTION_INSERT).apply {
                    data = CalendarContract.Events.CONTENT_URI
                    putExtra(CalendarContract.Events.TITLE, label)
                    putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, cal.timeInMillis)
                    putExtra(CalendarContract.EXTRA_EVENT_END_TIME, cal.timeInMillis + 30 * 60 * 1000L)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(calIntent)
                replyInstant("Reminder ready: $label on $readBack.", cb, "Calendar event: $readBack")
            }
        } catch (e: Exception) {
            replyInstant("Couldn't create reminder for $readBack: ${e.message}", cb, "Reminder error", isError = true)
        }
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
        shortcuts[q]?.let { pkg ->
            if (isInstalled(context, pkg)) return pkg
        }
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
        // Default 10-digit Indian mobile numbers to +91 if no country code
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

    private fun replyInstant(text: String, cb: Callbacks, stepDetail: String, isError: Boolean = false) {
        Events.logStep("Action", stepDetail, if (isError) "error" else "ok")
        Events.addChat("assistant", text)
        Events.setState(Events.UiState.SPEAKING, "Speaking…")
        cb.onSpeakStreamChunk(text)
    }
}
