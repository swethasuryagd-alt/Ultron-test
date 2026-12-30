package com.ultron.assistant.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.ultron.assistant.UltronApp
import com.ultron.assistant.ai.GeminiClient
import com.ultron.assistant.ai.WebSearchClient
import com.ultron.assistant.data.db.ConversationEntity
import com.ultron.assistant.data.db.MemoryEntity
import com.ultron.assistant.data.db.TaskEntity
import com.ultron.assistant.system.CallManager
import com.ultron.assistant.system.ContactsHelper
import com.ultron.assistant.system.DeviceController
import com.ultron.assistant.system.EmailManager
import com.ultron.assistant.system.PhoneRouter
import com.ultron.assistant.system.UltronAccessibilityService
import com.ultron.assistant.voice.VoiceListeningService
import com.ultron.assistant.voice.VoiceSpeaker
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Fast local-first command router.
 * - Local commands reply in <1 second with zero network calls.
 * - Data-dependent commands speak an immediate short acknowledgement ("Okay, one moment").
 * - Runs each command as an independent coroutine task via TaskManager.
 * - Handles explicit yes/no confirmations before any photo upload, call, text, reply, or email send.
 */
class CommandRouter(
    private val context: Context,
    private val app: UltronApp,
    private val speaker: VoiceSpeaker,
    private val device: DeviceController,
    private val gemini: GeminiClient,
    private val search: WebSearchClient,
    private val phoneRouter: PhoneRouter,
    private val callManager: CallManager,
    private val contacts: ContactsHelper,
    private val emailManager: EmailManager,
    private val confirmations: ConfirmationManager,
    private val taskManager: TaskManager,
    private val trace: TraceLogger
) {

    @Volatile
    var lastHeardAtMs: Long = 0L

    @Volatile
    var lastCommandStartedAtMs: Long = 0L

    @Volatile
    var lastScreenText: String = ""

    fun route(rawInput: String, source: String = "text", heardAtMs: Long = System.currentTimeMillis()) {
        val text = rawInput.trim()
        if (text.isEmpty()) return

        lastHeardAtMs = heardAtMs
        lastCommandStartedAtMs = System.currentTimeMillis()

        trace.log("Input", "[$source] length=${text.length}")
        trace.logBatterySnapshot()

        val lower = text.lowercase(Locale.ROOT).trim(' ', '.', '!', '?')

        // Handle pending yes/no confirmation immediately
        val pending = confirmations.peek()
        if (pending != null && (isYes(lower) || isNo(lower))) {
            val action = confirmations.consume() ?: return
            taskManager.submit(text, "CONFIRM") {
                addUserMessage(text)
                val reply = if (isYes(lower)) {
                    trace.log("Security", "Owner confirmed ${action.kind}")
                    action.onConfirm()
                } else {
                    trace.log("Security", "Owner declined ${action.kind}")
                    action.onDecline()
                }
                respond(reply, speak = true, tag = "cmd")
                app.notifyPendingConfirmation(null)
                reply
            }
            return
        }

        // Fast synchronous checks for stop speaking / mute / unmute
        when {
            lower == "stop speaking" || lower == "stop talking" || lower == "be quiet" -> {
                speaker.stopSpeaking()
                trace.log("Route", "Local immediate: stop speaking")
                app.notifyChatRefresh()
                return
            }
            lower == "mute" || lower == "mute yourself" -> {
                speaker.mute()
                trace.log("Route", "Local immediate: mute")
                taskManager.submit(text, "LOCAL") {
                    addAssistantMessage("Muted.", linksJson = "[]")
                    "Muted."
                }
                return
            }
            lower == "unmute" || lower == "unmute yourself" -> {
                speaker.unmute()
                trace.log("Route", "Local immediate: unmute")
                taskManager.submit(text, "LOCAL") {
                    respond("Unmuted, Surya.", speak = true, tag = "cmd")
                }
                return
            }
            lower == "open settings" || lower == "settings" || lower == "ultron settings" -> {
                trace.log("Route", "Biometric-gated Settings requested")
                app.requestBiometricSettings()
                return
            }
            lower == "ultron stop listening" || lower == "stop listening" -> {
                VoiceListeningService.stop(context)
                taskManager.submit(text, "LOCAL") {
                    respond("Stopping listening now, Surya.", speak = true, tag = "cmd")
                }
                return
            }
            lower == "start listening" -> {
                VoiceListeningService.start(context)
                taskManager.submit(text, "LOCAL") {
                    respond("Listening started.", speak = true, tag = "cmd")
                }
                return
            }
        }

        // Run everything else in its own coroutine task for true multitasking!
        val category = classifyCategory(lower)
        taskManager.submit(text, category) {
            addUserMessage(text)
            val result = executeCommand(text, lower)
            val elapsed = System.currentTimeMillis() - lastCommandStartedAtMs
            trace.log("Action", "Command-to-result complete", durationMs = elapsed)
            result
        }
    }

    private fun classifyCategory(lower: String): String = when {
        lower.startsWith("search google for") || lower.startsWith("search for") || lower.startsWith("google ") -> "SEARCH"
        lower.contains("what is this") || lower.contains("camera") || lower.contains("page") || lower.contains("gallery") -> "VISION"
        lower.contains("email") -> "EMAIL"
        lower.contains("call") || lower.contains("text ") -> "PHONE"
        lower.startsWith("remember ") || lower.contains("what did i tell you") -> "MEMORY"
        isLocalCommand(lower) -> "LOCAL"
        else -> "GEMINI"
    }

    private suspend fun executeCommand(raw: String, lower: String): String {
        val targetPhone = phoneRouter.extractTargetPhoneSlot(lower)

        // Mode switching. Each mode has its own voice.
        if (lower.contains("switch") || lower.contains("change mode") || (lower.startsWith("go to ") && lower.contains("mode"))) {
            val target = listOf("game", "class", "professional", "friend", "normal").firstOrNull { lower.contains(it) }
            if (target != null) {
                val newMode = when (target) {
                    "game" -> "GAME"
                    "class" -> "CLASS"
                    "professional" -> "PROFESSIONAL"
                    "friend" -> "FRIEND"
                    else -> "NORMAL"
                }
                app.currentMode = newMode
                applyModeVoice(newMode)
                app.notifyDataChanged("mode")
                trace.log("Action", "Mode switched to $newMode")
                return respond("Switched to $newMode mode.")
            }
        }

        // Search the screen text on Google images or YouTube (say "what's on the screen" first)
        if (lower.contains("search this on google") || lower.contains("search this photo") || lower.contains("search what's on the screen")) {
            val q = lastScreenText.trim().take(120)
            if (q.isBlank()) return respond("Say what's on the screen first, so I can read it.")
            trace.log("Action", "Google image search for screen text")
            app.openExternalUrl("https://www.google.com/search?tbm=isch&q=" + java.net.URLEncoder.encode(q, "UTF-8"))
            return respond("Searching Google for what is on your screen.")
        }
        if (lower.contains("which video has this") || lower.contains("video has this photo")) {
            val q = lastScreenText.trim().take(120)
            if (q.isBlank()) return respond("Say what's on the screen first, so I can read it.")
            trace.log("Action", "YouTube search for screen text")
            app.openExternalUrl("https://www.youtube.com/results?search_query=" + java.net.URLEncoder.encode(q, "UTF-8"))
            return respond("Searching YouTube for videos that match what is on your screen.")
        }

        // Location, food, shops, and trip spots
        if (lower.contains("where am i") || lower.contains("my location")) {
            trace.log("Action", "Opening current location in Maps")
            app.openExternalUrl("geo:0,0?q=my+location")
            return respond("Opening your location in Maps.")
        }
        if (lower.contains("food near me") || lower.contains("restaurant near me") || lower.contains("search food")) {
            trace.log("Action", "Food places near you")
            app.openExternalUrl("https://www.google.com/maps/search/food+near+me")
            return respond("Showing food places near you in Maps.")
        }
        if (lower.contains("shop near me") || lower.contains("shops near me")) {
            trace.log("Action", "Shops near you")
            app.openExternalUrl("https://www.google.com/maps/search/shops+near+me")
            return respond("Showing shops near you in Maps.")
        }
        if (lower.contains("good location") || lower.contains("good places")) {
            val dest = lower.substringAfter(" to ", "").trim(' ', '.', '?').ifBlank { "places to visit" }
            trace.log("Action", "Good locations for $dest")
            app.openExternalUrl("https://www.google.com/maps/search/" + java.net.URLEncoder.encode("good places in $dest", "UTF-8"))
            return respond("Showing good locations for $dest in Maps.")
        }

        // 1. Greetings / small talk (zero network)
        if (lower in setOf("hi", "hello", "hey", "hi ultron", "hello ultron", "hey ultron", "good morning", "good evening", "good afternoon", "how are you")) {
            trace.log("Route", "Local greeting (<1s)")
            val reply = when {
                lower.contains("how are you") -> "All systems are optimal, Surya. Ready when you are."
                lower.contains("morning") -> "Good morning, Surya!"
                lower.contains("afternoon") -> "Good afternoon, Surya!"
                lower.contains("evening") -> "Good evening, Surya!"
                else -> "Hello Surya!"
            }
            respond(reply, speak = true)
            return reply
        }

        // 2. Time / Date / Battery (zero network)
        if (lower.contains("what time") || lower == "time" || lower.contains("current time")) {
            trace.log("Route", "Local time")
            return respond(device.getTimeReply())
        }
        if (lower.contains("what date") || lower == "date" || lower.contains("today's date") || lower.contains("what day")) {
            trace.log("Route", "Local date")
            return respond(device.getDateReply())
        }
        if (lower.contains("battery")) {
            trace.log("Route", "Local battery")
            return respond(device.getBatteryReply())
        }

        // 3. Volume & Brightness (supports Phone 2/3 for volume)
        if (lower.contains("increase volume") || lower.contains("volume up") || lower.contains("turn up volume")) {
            trace.log("Route", "Volume up (Phone $targetPhone)")
            val msg = if (targetPhone == 1) device.adjustVolume(true)
            else phoneRouter.sendCompanionCommand(targetPhone, "volume_up").second
            return respond(msg)
        }
        if (lower.contains("decrease volume") || lower.contains("volume down") || lower.contains("turn down volume")) {
            trace.log("Route", "Volume down (Phone $targetPhone)")
            val msg = if (targetPhone == 1) device.adjustVolume(false)
            else phoneRouter.sendCompanionCommand(targetPhone, "volume_down").second
            return respond(msg)
        }
        if (lower.contains("increase brightness") || lower.contains("brightness up") || lower.contains("brighter")) {
            trace.log("Route", "Local brightness up")
            return respond(device.adjustBrightness(true))
        }
        if (lower.contains("decrease brightness") || lower.contains("brightness down") || lower.contains("dimmer")) {
            trace.log("Route", "Local brightness down")
            return respond(device.adjustBrightness(false))
        }

        // 4. Screen sleep / wake (NEVER unlock!)
        if (lower.contains("turn off the screen") || lower.contains("screen off") || lower.contains("sleep screen")) {
            trace.log("Route", "Screen sleep (Phone $targetPhone)")
            val msg = if (targetPhone == 1) device.turnOffScreen()
            else phoneRouter.sendCompanionCommand(targetPhone, "screen_sleep").second
            return respond(msg)
        }
        if (lower.contains("turn on the screen") || lower.contains("wake the phone") || lower.contains("wake screen") || lower.contains("screen on")) {
            trace.log("Route", "Screen wake only — stop at lock screen (Phone $targetPhone)")
            val msg = if (targetPhone == 1) device.turnOnScreen()
            else phoneRouter.sendCompanionCommand(targetPhone, "screen_wake").second
            return respond(msg)
        }

        // 5. Home / Apps / Maps / Music
        if (lower.contains("go to home") || lower == "go home" || lower == "home screen") {
            trace.log("Route", "Accessibility GLOBAL_ACTION_HOME")
            return respond(device.goHome())
        }
        if (lower.startsWith("open the first result") || lower == "first result") {
            val first = search.lastResults.firstOrNull()
                ?: return respond("I have no recent search results to open.")
            app.openExternalUrl(first.url)
            return respond("Opening ${first.title}.")
        }
        if (lower.startsWith("open ")) {
            val target = raw.substringAfter(" ").trim()
            if (target.lowercase(Locale.ROOT).contains("camera")) {
                speaker.speak("Okay, one moment.", tag = "ack")
                app.openCamera(mode = "preview")
                return respond("Opening camera preview.", speak = false)
            }
            if (target.lowercase(Locale.ROOT).contains("gallery")) {
                speaker.speak("Okay, one moment.", tag = "ack")
                app.openGallery(mode = "browse")
                return respond("Opening gallery picker.", speak = false)
            }
            trace.log("Route", "Local open app: $target")
            return respond(device.openApp(target))
        }
        if (lower.startsWith("close ")) {
            val target = raw.substringAfter(" ").trim()
            trace.log("Route", "Close app: $target")
            return respond(device.closeApp(target))
        }
        if (lower.contains("play a song") || lower.contains("play music")) {
            trace.log("Route", "Local play song")
            return respond(device.playSong())
        }
        if (lower.startsWith("go to ") && !lower.contains("home") && !lower.contains("settings")) {
            val dest = raw.substringAfter("to ").trim()
            trace.log("Route", "Open Maps: $dest")
            return respond(device.openMapsDestination(dest))
        }

        // 6. Reminders & Alarms
        if (lower.startsWith("remind me to ")) {
            val body = raw.removePrefix("Remind me to ").removePrefix("remind me to ").trim()
            val parts = Regex("(?i)\\s+(?:at|in)\\s+").split(body, limit = 2)
            val taskText = parts.getOrNull(0)?.trim().orEmpty().ifBlank { body }
            val timePart = if (parts.size > 1) {
                val sep = Regex("(?i)\\s+(at|in)\\s+").find(body)?.value?.trim().orEmpty()
                "$sep ${parts[1]}"
            } else {
                "in 15 minutes"
            }
            trace.log("Route", "Local reminder set")
            return respond(device.setReminder(taskText, timePart))
        }
        if (lower.startsWith("set alarm") || lower.startsWith("set an alarm")) {
            val m = Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?").find(lower)
            if (m != null) {
                var h = m.groupValues[1].toInt().coerceIn(0, 23)
                val min = m.groupValues[2].toIntOrNull()?.coerceIn(0, 59) ?: 0
                val ap = m.groupValues[3]
                if (ap == "pm" && h in 1..11) h += 12
                if (ap == "am" && h == 12) h = 0
                return respond(device.setSystemAlarm(h, min, "Ultron Alarm"))
            }
        }

        // 7. Google Search (background coroutine task, sends ONLY search words)
        if (lower.startsWith("search google for ") || lower.startsWith("search for ") || lower.startsWith("google ")) {
            val query = when {
                lower.startsWith("search google for ") -> raw.substring(18).trim()
                lower.startsWith("search for ") -> raw.substring(11).trim()
                else -> raw.substring(7).trim()
            }
            trace.log("Route", "Background Google search")
            speaker.speak("Okay, one moment.", tag = "ack")
            val results = search.search(query)
            val linksArr = JSONArray()
            results.forEach {
                linksArr.put(
                    JSONObject()
                        .put("title", it.title)
                        .put("url", it.url)
                        .put("snippet", it.snippet)
                )
            }
            val msg = "Surya, I found it. Here are ${results.size} results for \"$query\"."
            addAssistantMessage(msg, linksJson = linksArr.toString())
            speaker.speak("Surya, I found it.", tag = "search")
            return msg
        }

        // 8. What's on the screen (Accessibility — send to Gemini ONLY if owner asks a question about it)
        if (lower.contains("what's on the screen") || lower.contains("whats on the screen") || lower.contains("read the screen")) {
            trace.log("Route", "Accessibility read screen")
            val acc = UltronAccessibilityService.instance
                ?: return respond("Please enable Ultron Accessibility in Android Settings to read the screen.")
            val screenText = acc.readVisibleScreenText()
            lastScreenText = screenText
            if (screenText.isBlank()) return respond("I could not find any readable text on the screen.")
            val summary = if (screenText.length > 260) screenText.take(257) + "..." else screenText
            return respond("On your screen I see: $summary")
        }

        // 9. Camera, Object View, Page Reading, What Is This, Gallery
        if (lower.contains("watch what's on the camera") || lower.contains("watch whats on the camera") || lower.contains("objects on camera")) {
            speaker.speak("Okay, one moment.", tag = "ack")
            app.openCamera(mode = "object_report")
            return respond("Opening object view. Remember, on-device detection can miss small objects.", speak = false)
        }
        if (lower.contains("object view") || lower.contains("detect objects")) {
            speaker.speak("Okay, one moment.", tag = "ack")
            app.openCamera(mode = "objects")
            return respond("Opening live object view.", speak = false)
        }
        if (lower.contains("read a page") || lower.contains("read page") || lower.contains("scan page")) {
            speaker.speak("Okay, one moment.", tag = "ack")
            app.openCamera(mode = "page_ocr")
            return respond("Opening page reader. Handwritten text and angled pages may be inaccurate.", speak = false)
        }
        if (lower.contains("what is this")) {
            speaker.speak("Okay, one moment.", tag = "ack")
            app.openCamera(mode = "what_is_this")
            return respond("Taking one photo. I will ask before sending it to Gemini.", speak = false)
        }
        if (lower.contains("find photos with")) {
            val label = raw.substringAfter("with ", "table").trim().trimEnd('.', '?')
            speaker.speak("Okay, one moment.", tag = "ack")
            app.openGallery(mode = "find", query = label)
            return respond("Open the gallery selector to scan photos on-device for \"$label\".", speak = false)
        }
        if (lower.contains("best photo of me") || lower.contains("pick the best photo")) {
            speaker.speak("Okay, one moment.", tag = "ack")
            app.openGallery(mode = "best_photo")
            return respond("Select your photos to rank them by sharpness and lighting. No face recognition is used.", speak = false)
        }

        // 10. Calls (Telecom API / Companion Phone 2 & 3)
        if (lower.contains("attend the call") || lower.contains("answer the call")) {
            trace.log("Route", "Attend call on Phone $targetPhone")
            return if (targetPhone == 1) {
                respond(callManager.attendCall().second)
            } else {
                respond(phoneRouter.sendCompanionCommand(targetPhone, "attend_call").second)
            }
        }
        if (lower.contains("end the call") || lower.contains("hang up")) {
            trace.log("Route", "End call on Phone $targetPhone")
            return if (targetPhone == 1) {
                respond(callManager.endCall().second)
            } else {
                respond(phoneRouter.sendCompanionCommand(targetPhone, "end_call").second)
            }
        }
        if (lower.startsWith("say on call ") || lower.startsWith("tell the caller ")) {
            val words = raw.substringAfter("call ").substringAfter("caller ").trim()
            return if (targetPhone == 1) {
                respond(callManager.speakDuringCall(words), speak = false)
            } else {
                respond(phoneRouter.sendCompanionCommand(targetPhone, "speak", words).second)
            }
        }
        if (lower.startsWith("call ")) {
            val name = raw.substringAfter(" ").trim()
            val match = contacts.findContact(name)
                ?: return respond("I could not find a contact named $name.")
            trace.log("Action", "Calling ${match.name} directly, no confirmation needed")
            val callResult = contacts.placeConfirmedCall(match.phone).second
            return respond(callResult)
        }
        if (lower.startsWith("text ")) {
            val afterText = raw.substringAfter(" ").trim()
            val parts = afterText.split(Regex("\\s+(?:saying|that|:)\\s+"), limit = 2)
            val name = parts[0].trim()
            val message = parts.getOrNull(1)?.trim().orEmpty()
            val match = contacts.findContact(name)
                ?: return respond("I could not find a contact named $name.")
            if (message.isEmpty()) {
                return respond("What message should I send to ${match.name}? Try: text ${match.name} saying ...")
            }
            val prompt = "Send SMS to ${match.name}: \"$message\"? Say yes to continue."
            confirmations.set(
                ConfirmationManager.PendingAction(
                    id = "sms_${System.currentTimeMillis()}",
                    kind = "sms",
                    promptText = prompt,
                    onConfirm = { contacts.sendConfirmedSms(match.phone, message).second }
                )
            )
            app.notifyPendingConfirmation(prompt)
            return respond(prompt)
        }

        // 11. Email (OAuth only — no passwords)
        if (lower.contains("check my email") || lower.contains("new email")) {
            trace.log("Route", "Email check")
            if (!emailManager.isConfigured()) return respond(emailManager.setupNotice())
            speaker.speak("Okay, one moment.", tag = "ack")
            val (ok, list) = emailManager.fetchLatestEmails(5)
            if (!ok || list.isEmpty()) return respond("No new emails could be loaded right now.")
            val top = list.first()
            return if (lower.contains("contain") || lower.contains("read body")) {
                val msg = "Latest email from ${top.sender}, subject: ${top.subject}, dated ${top.date}. Say yes if you want me to read the body aloud."
                confirmations.set(
                    ConfirmationManager.PendingAction(
                        id = "email_body_${top.id}",
                        kind = "read_email_body",
                        promptText = "Read email body from ${top.sender}?",
                        onConfirm = { emailManager.fetchEmailBody(top.id).take(500) }
                    )
                )
                app.notifyPendingConfirmation("Read email body from ${top.sender}?")
                respond(msg)
            } else {
                val lines = list.take(3).joinToString(" | ") { "${it.sender}: ${it.subject} (${it.date})" }
                respond("You have ${list.size} recent emails. Top: $lines")
            }
        }

        // 11b. Saves, plans, trips, email drafts, and orders. Every send, booking, or purchase needs a yes.
        if (lower.startsWith("save this ") || lower.startsWith("save that ")) {
            val item = raw.substringAfter(" ", "").substringAfter(" ", "").trim()
            if (item.isNotEmpty()) {
                app.database.dao().insertMemory(MemoryEntity(keyLabel = "SAVE: " + item.take(24), content = item))
                app.notifyDataChanged("memory")
                trace.log("Route", "Saved item on phone only")
                return respond("Saved. I will keep that on your phone only.")
            }
        }
        if (lower.contains("organise my saves") || lower.contains("organize my saves")) {
            val saves = app.database.dao().getAllMemories().filter { it.keyLabel.startsWith("SAVE: ") }
            if (saves.isEmpty()) return respond("You have no saved items yet.")
            val groups = saves.groupBy { it.content.trim().split(" ").firstOrNull()?.lowercase() ?: "other" }
            val text = groups.entries.joinToString("; ") { "${it.key.replaceFirstChar { c -> c.uppercase() }}: ${it.value.size}" }
            trace.log("Route", "Organised saves")
            return respond("Your saves, grouped by first word: $text.")
        }
        if (lower.contains("turn my saves into a plan") || lower.contains("make a plan from my saves")) {
            val saves = app.database.dao().getAllMemories().filter { it.keyLabel.startsWith("SAVE: ") }
            if (saves.isEmpty()) return respond("There are no saves to plan from yet.")
            val steps = saves.take(10).mapIndexed { i, m -> "${i + 1}. ${m.content}" }.joinToString("\n")
            app.database.dao().upsertTask(
                TaskEntity(
                    taskId = "plan_" + System.currentTimeMillis(),
                    command = raw,
                    category = "PLAN",
                    status = "DONE",
                    resultSummary = steps
                )
            )
            app.notifyDataChanged("tasks")
            trace.log("Action", "Plan built from ${saves.size} saves")
            return respond("Here is your plan from ${saves.size} saves. It is on the Tasks page.")
        }
        if (lower.startsWith("plan a trip to ") || lower.startsWith("plan trip to ")) {
            val place = raw.substringAfter(" to ", "").trim(' ', '.', '?')
            if (place.isNotEmpty()) {
                val url = "https://www.google.com/search?q=" +
                    java.net.URLEncoder.encode("trip to $place travel options", "UTF-8")
                confirmations.set(
                    ConfirmationManager.PendingAction(
                        id = "trip_" + System.currentTimeMillis(),
                        kind = "TRIP",
                        promptText = "Open travel options for $place?",
                        onConfirm = {
                            app.openExternalUrl(url)
                            "Opened travel options for $place. You complete any booking yourself."
                        }
                    )
                )
                app.notifyPendingConfirmation("Open travel options for $place?")
                trace.log("Security", "Trip confirmation requested")
                return respond("Shall I open travel options for $place? Say yes to continue.")
            }
        }
        if (lower.startsWith("prepare an order for ")) {
            val item = raw.substringAfter(" for ", "").trim(' ', '.', '?')
            if (item.isNotEmpty()) {
                val url = "https://www.google.com/search?tbm=shop&q=" +
                    java.net.URLEncoder.encode(item, "UTF-8")
                confirmations.set(
                    ConfirmationManager.PendingAction(
                        id = "order_" + System.currentTimeMillis(),
                        kind = "ORDER",
                        promptText = "Open shop results for $item?",
                        onConfirm = {
                            app.openExternalUrl(url)
                            "Opened shop results for $item. Payment happens in your own app, and I never store card details."
                        }
                    )
                )
                app.notifyPendingConfirmation("Open shop results for $item?")
                trace.log("Security", "Order confirmation requested")
                return respond("Shall I open shop results for $item? Say yes to continue.")
            }
        }
        if (lower.startsWith("draft an email to ")) {
            val rest = raw.substringAfter(" to ", "").trim()
            val to = rest.substringBefore(" saying ", "").trim()
            val body = rest.substringAfter(" saying ", "").trim()
            if (to.contains("@") && body.isNotEmpty()) {
                confirmations.set(
                    ConfirmationManager.PendingAction(
                        id = "mail_" + System.currentTimeMillis(),
                        kind = "EMAIL_DRAFT",
                        promptText = "Send this email to $to? \"$body\"",
                        onConfirm = { emailManager.sendConfirmedEmail(to, "From Ultron", body).second }
                    )
                )
                app.notifyPendingConfirmation("Send email to $to?")
                trace.log("Security", "Email send confirmation requested")
                return respond("Draft ready for $to: \"$body\". Say yes to send it.")
            }
            return respond("Give me the full email address, for example: draft an email to name@example.com saying your text.")
        }

        // 12. Memory store & recall ("Remember ...", "What did I tell you about X?")
        if (lower.startsWith("remember that ") || lower.startsWith("remember ")) {
            val fact = raw.removePrefix("Remember that ").removePrefix("remember that ")
                .removePrefix("Remember ").removePrefix("remember ").trim()
            if (fact.isNotEmpty()) {
                app.database.dao().insertMemory(
                    MemoryEntity(keyLabel = fact.take(28), content = fact)
                )
                app.notifyDataChanged("memory")
                trace.log("Route", "Saved local memory")
                return respond("Got it, Surya. I saved that to your local memory.")
            }
        }
        if (lower.contains("what did i tell you about ")) {
            val topic = raw.substringAfter("about ", "").trim(' ', '?', '.')
            val matches = app.database.dao().searchMemories(topic)
            trace.log("Route", "Local memory lookup: $topic")
            return if (matches.isEmpty()) {
                respond("I do not have any saved memory about $topic.")
            } else {
                respond("From your memory: ${matches.take(2).joinToString(". ") { it.content }}")
            }
        }

        // 13. Daily summary (local glance — zero upload)
        if (lower.contains("summary of the day") || lower.contains("daily summary") || lower.contains("brief me")) {
            val notifs = app.database.dao().getNotifications(10).count { it.unread }
            val rems = app.database.dao().getActiveReminders().size
            val timeFmt = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
            val summary = "It is $timeFmt. ${device.getBatteryReply()} You have $notifs unread notifications and $rems active reminders."
            trace.log("Route", "Local daily summary")
            return respond(summary)
        }

        // 14. Clear unknown short single-word commands vs real questions for Gemini
        val wordCount = raw.split(Regex("\\s+")).size
        val looksLikeQuestion = lower.contains("?") || lower.startsWith("what") ||
            lower.startsWith("who") || lower.startsWith("why") || lower.startsWith("how") ||
            lower.startsWith("when") || lower.startsWith("where") || lower.startsWith("explain") ||
            lower.startsWith("tell me") || lower.startsWith("write") || lower.startsWith("help") ||
            wordCount >= 4

        if (!looksLikeQuestion) {
            trace.log("Route", "Unknown local command")
            return respond("I did not understand that.")
        }

        // 15. Stream Gemini answer with at most 2 relevant memory lines (never full chat history!)
        trace.log("Route", "Streaming to Gemini")
        val relevantMemories = app.database.dao().getAllMemories()
            .filter { m ->
                lower.split(" ").any { w -> w.length >= 4 && m.content.lowercase(Locale.ROOT).contains(w) }
            }
            .take(2)
            .map { it.content }

        val firstSentenceQueued = booleanArrayOf(false)
        val res = gemini.streamQuestion(
            question = raw,
            memoryLines = relevantMemories,
            onSentenceReady = { sentence ->
                firstSentenceQueued[0] = true
                speaker.speak(sentence, tag = "gemini")
            }
        )

        val finalText = if (res.ok) {
            res.text
        } else {
            res.spokenErrorMessage?.let { speaker.speak(it, tag = "gemini_err") }
            res.text
        }

        addAssistantMessage(finalText)
        return finalText
    }

    // Each mode has its own voice pitch on the installed male voice.
    private fun applyModeVoice(mode: String) {
        val pitch = when (mode) {
            "GAME" -> 0.95f
            "CLASS" -> 0.90f
            "PROFESSIONAL" -> 0.78f
            "FRIEND" -> 1.10f
            else -> 0.86f
        }
        app.voiceSpeaker.pitch = pitch
        app.voiceSpeaker.applyBestMaleVoice()
    }

    private fun isLocalCommand(lower: String): Boolean {
        return lower in setOf("hi", "hello", "hey", "time", "date") ||
            lower.contains("battery") || lower.contains("volume") ||
            lower.contains("brightness") || lower.contains("screen") ||
            lower.startsWith("open ") || lower.startsWith("close ") ||
            lower.contains("home")
    }

    private fun isYes(lower: String): Boolean =
        lower in setOf("yes", "yeah", "yep", "sure", "confirm", "do it", "go ahead", "ok", "okay", "yes continue")

    private fun isNo(lower: String): Boolean =
        lower in setOf("no", "nope", "cancel", "stop", "don't", "do not", "abort")

    private suspend fun addUserMessage(text: String) {
        app.database.dao().insertConversation(
            ConversationEntity(role = "user", text = text, mode = app.currentMode)
        )
        app.notifyChatRefresh()
    }

    private suspend fun addAssistantMessage(text: String, linksJson: String = "[]", photoPath: String? = null) {
        app.database.dao().insertConversation(
            ConversationEntity(role = "assistant", text = text, linksJson = linksJson, photoPath = photoPath, mode = app.currentMode)
        )
        app.notifyChatRefresh()
    }

    private suspend fun respond(message: String, speak: Boolean = true, tag: String = "cmd"): String {
        addAssistantMessage(message)
        if (speak) speaker.speak(message, tag = tag)
        return message
    }
}
