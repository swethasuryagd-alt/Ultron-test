package com.ultron.assistant.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.SmsManager
import android.util.Base64
import androidx.core.content.FileProvider
import com.ultron.assistant.ai.GeminiClient
import com.ultron.assistant.control.CallController
import com.ultron.assistant.control.DeviceController
import com.ultron.assistant.control.ShellExecutor
import com.ultron.assistant.service.UltronAccessibilityService
import com.ultron.assistant.service.UltronNotificationListener
import com.ultron.assistant.voice.UltronSpeaker
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.random.Random

sealed class PendingAction {
    data class ConfirmPhotoToGemini(val question: String, val photoPath: String, val photoBase64: String) : PendingAction()
    data class ConfirmScreenToGemini(val question: String, val screenText: String) : PendingAction()
    data class AskReplyText(val notificationKey: String, val sender: String) : PendingAction()
    data class ConfirmReplySend(val notificationKey: String, val sender: String, val replyText: String) : PendingAction()
    data class ConfirmMessageSend(val recipientName: String, val phoneOrTarget: String?, val message: String) : PendingAction()
}

data class CommandOutcome(
    val replyText: String,
    val openCamera: Boolean = false,
    val capturePhotoForQuestion: Boolean = false,
    val stopListening: Boolean = false,
    val openPhotoEditor: Boolean = false,
    val alreadySpoken: Boolean = false,
    val photoBase64Preview: String? = null,
    val photoPathPreview: String? = null
)

/**
 * Orchestrates all Ultron commands across rules 1-33 + voice-verified 9-dot pattern unlock.
 * Only ever invoked after owner voice verification (for voice input) or explicit owner UI input.
 */
class UltronCommandEngine(
    private val context: Context,
    private val db: UltronDatabase,
    private val shell: ShellExecutor,
    private val device: DeviceController,
    private val calls: CallController,
    private val gemini: GeminiClient,
    private val speaker: UltronSpeaker
) {
    private val worker = Executors.newSingleThreadExecutor()

    @Volatile
    var pendingAction: PendingAction? = null

    private val greetings = listOf(
        "Hey! Good to hear you. What can I help with?",
        "Hi there, I'm right here and ready whenever you need me.",
        "Hello! How is your day going so far?",
        "Hey! Good to have you back. What's on your mind?"
    )

    private val howAreYouReplies = listOf(
        "I'm running smoothly and keeping everything quiet and local for you. How are you doing?",
        "Doing great here, systems are calm and ready. How's everything on your end?",
        "All good on my side and listening for you. What are we working on today?"
    )

    fun processCommandAsync(
        rawText: String,
        fromVoice: Boolean,
        onUiAction: (CommandOutcome) -> Unit
    ) {
        worker.execute {
            val outcome = processCommandSync(rawText, fromVoice)
            if (outcome.replyText.isNotBlank()) {
                // Save conversation locally (rule 31)
                db.addMemory("owner", rawText)
                db.addMemory("ultron", outcome.replyText)
                UltronEvents.emitMemoryChanged()
                UltronEvents.emitChat(
                    role = "ultron",
                    text = outcome.replyText,
                    photoBase64 = outcome.photoBase64Preview,
                    photoPath = outcome.photoPathPreview
                )
                if (!outcome.alreadySpoken && !speaker.muted.get()) {
                    speaker.speak(outcome.replyText)
                }
            }
            onUiAction(outcome)
        }
    }

    /**
     * Triggered after CameraActivity captures a photo for "what is this" (rule 29).
     */
    fun stagePhotoQuestion(question: String, photoPath: String) {
        val file = File(photoPath)
        if (!file.exists()) {
            val msg = "I could not read the captured photo."
            UltronEvents.emitChat("ultron", msg)
            speaker.speak(msg)
            return
        }
        val bytes = file.readBytes()
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        db.savePhotoRecord(photoPath, note = "Captured for analysis")

        if (!db.isMediaToGeminiAllowed()) {
            val msg = "I captured the photo locally, but sending photos to Gemini is turned off in Settings. Turn on Allow photos and screen text to Gemini if you want me to analyze it."
            UltronEvents.emitChat("ultron", msg, photoBase64 = b64, photoPath = photoPath)
            speaker.speak(msg)
            return
        }

        val prompt = "Sending this photo to Gemini. Say yes to continue."
        pendingAction = PendingAction.ConfirmPhotoToGemini(question, photoPath, b64)
        UltronEvents.emitChat("ultron", prompt, photoBase64 = b64, photoPath = photoPath)
        UltronEvents.emitConfirmation(prompt, "photo")
        speaker.speak(prompt)
    }

    fun cancelPending(): String {
        val had = pendingAction != null
        pendingAction = null
        return if (had) "Cancelled. Nothing was sent." else "There was nothing waiting for confirmation."
    }

    private fun processCommandSync(rawText: String, fromVoice: Boolean): CommandOutcome {
        val cleaned = rawText.trim()
        if (cleaned.isEmpty()) return CommandOutcome("")

        val lower = cleaned.lowercase(Locale.US)
            .replace(Regex("^ultron[,\\s]+"), "")
            .replace(Regex("[.,!?]+$"), "")
            .trim()

        // Rule 21: Call relay mode active -> handle mute/unmute/end first, else relay owner sentence
        if (calls.inCallMode.get()) {
            if (lower == "mute" || lower.contains("mute ultron")) {
                return CommandOutcome(calls.mute(), alreadySpoken = true)
            }
            if (lower == "unmute" || lower.contains("unmute ultron")) {
                return CommandOutcome(calls.unmute())
            }
            if (lower.contains("end the call") || lower.contains("hang up") || lower.contains("end call")) {
                return CommandOutcome(calls.endCall())
            }
            // Relay verified owner words during call sentence by sentence
            if (fromVoice && !speaker.muted.get()) {
                calls.relayOwnerWords(cleaned)
                return CommandOutcome("", alreadySpoken = true)
            }
        }

        // Check active confirmation state machine first (rules 3, 22, 23)
        val pending = pendingAction
        if (pending != null) {
            return handlePendingAction(pending, cleaned, lower)
        }

        // Rule 33: Stop listening
        if (lower.contains("stop listening") || lower == "pause listening") {
            db.setSetting(UltronDatabase.KEY_LISTENING_ENABLED, "false")
            return CommandOutcome("Alright, I've stopped listening. Tap Start Listening whenever you need me back.", stopListening = true)
        }

        // Global mute / unmute
        if (lower == "mute") return CommandOutcome(calls.mute(), alreadySpoken = true)
        if (lower == "unmute") return CommandOutcome(calls.unmute())

        // Rule 21: Attend / End call
        if (lower.contains("attend the call") || lower.contains("answer the call") || lower.contains("pick up the call")) {
            val greeting = calls.attendCall()
            return CommandOutcome(greeting, alreadySpoken = true)
        }
        if (lower.contains("end the call") || lower.contains("hang up")) {
            return CommandOutcome(calls.endCall())
        }

        // Determine target phone slot (rule 17: Phone 1, Phone 2, Phone 3)
        val slot = extractPhoneSlot(lower)

        // Owner voice-verified pattern unlock / wake phone
        if (lower.contains("unlock the phone") || lower.contains("unlock phone") || lower.contains("wake the phone") || lower.contains("wake phone")) {
            // Only unlocked via voice profile match; typed UI input does not bypass voice check
            if (!fromVoice) {
                return CommandOutcome("Pattern unlock requires your verified voice. Please say wake the phone out loud.")
            }
            if (db.hasUnlockPattern()) {
                return CommandOutcome(device.unlockWithPattern(slot))
            }
            return CommandOutcome(device.wakeScreen(slot))
        }

        // Rule 20: Screen on / off
        if (lower.contains("turn on the screen") || lower.contains("screen on") || lower == "wake screen") {
            return CommandOutcome(device.wakeScreen(slot))
        }
        if (lower.contains("turn off the screen") || lower.contains("screen off") || lower.contains("sleep screen") || lower.contains("lock screen")) {
            return CommandOutcome(device.sleepScreen(slot))
        }

        // Rule 18: Volume control with readback
        if (lower.contains("volume")) {
            val isDown = lower.contains("decrease") || lower.contains("lower") || lower.contains("down") || lower.contains("reduce")
            val isUp = lower.contains("increase") || lower.contains("raise") || lower.contains("up") || lower.contains("louder")
            val setMatch = Regex("set volume(?:\\s+to)?\\s+(\\d+)").find(lower)
            if (setMatch != null) {
                return CommandOutcome(device.adjustVolume(slot, true, setMatch.groupValues[1].toIntOrNull()))
            }
            if (isUp || isDown) {
                return CommandOutcome(device.adjustVolume(slot, isUp))
            }
        }

        // Rule 19: Brightness control (±25/255, never below 20, readback)
        if (lower.contains("brightness")) {
            val isDown = lower.contains("decrease") || lower.contains("lower") || lower.contains("down") || lower.contains("dim") || lower.contains("reduce")
            val isUp = lower.contains("increase") || lower.contains("raise") || lower.contains("up") || lower.contains("brighter")
            if (isUp || isDown) {
                return CommandOutcome(device.adjustBrightness(slot, isUp))
            }
        }

        // Rule 22: Notifications & Reply
        if (lower.contains("what is the new message") || lower.contains("new message") || lower.contains("read the message") || lower.contains("any new messages")) {
            val notif = db.getLatestNotification()
                ?: return CommandOutcome("You have no recent WhatsApp or Instagram messages saved right now.")
            return CommandOutcome("New ${notif.appName} message from ${notif.sender}: ${notif.body}")
        }
        if (lower == "reply" || lower.startsWith("reply to")) {
            val notif = db.getLatestNotification()
                ?: return CommandOutcome("There is no recent message to reply to yet.")
            pendingAction = PendingAction.AskReplyText(notif.notificationKey, notif.sender)
            val prompt = "What would you like me to reply to ${notif.sender}?"
            return CommandOutcome(prompt)
        }

        // Rule 23: Send <name> <message> (ALWAYS confirm before sending!)
        val sendMatch = Regex("^send\\s+([a-zA-Z][a-zA-Z0-9\\s]{0,24}?)\\s+(?:saying\\s+|that\\s+|message\\s+)?(.+)$").find(lower)
        if (sendMatch != null && !lower.contains("gemini") && !lower.contains("photo")) {
            val recipient = sendMatch.groupValues[1].trim()
            val body = sendMatch.groupValues[2].trim()
            val phone = lookupLocalContactPhone(recipient)
            pendingAction = PendingAction.ConfirmMessageSend(recipient, phone, body)
            val prompt = "Ready to send \"$body\" to $recipient. Say yes to send, or no to cancel."
            UltronEvents.emitConfirmation(prompt, "send_message")
            return CommandOutcome(prompt)
        }

        // Rule 24: Close app / Go to home
        if (lower == "go to home" || lower == "go home" || lower == "home screen") {
            return CommandOutcome(device.goHome())
        }
        if (lower.startsWith("close the app") || lower == "close app") {
            return CommandOutcome(device.goHome())
        }
        val closeMatch = Regex("^close\\s+(.+)$").find(lower)
        if (closeMatch != null) {
            return CommandOutcome(device.closeApp(slot, closeMatch.groupValues[1].trim()))
        }

        // Rule 25: Open app & Play a song
        if (lower.contains("play a song") || lower == "play music" || lower == "play song") {
            return CommandOutcome(device.playSong())
        }
        val openMatch = Regex("^open\\s+(?:the\\s+)?(.+)$").find(lower)
        if (openMatch != null) {
            val target = openMatch.groupValues[1].trim()
            if (target == "camera" || target == "the camera") {
                return CommandOutcome("Opening the camera.", openCamera = true)
            }
            return CommandOutcome(device.openApp(target))
        }

        // Rule 26: Go to <place>
        val goMatch = Regex("^go\\s+to\\s+(.+)$").find(lower)
        if (goMatch != null) {
            return CommandOutcome(device.navigateToPlace(goMatch.groupValues[1].trim()))
        }

        // Rule 28 & 29: Camera / What is this
        if (lower.contains("what is this") || lower.contains("what's this") || lower.contains("look at this")) {
            return CommandOutcome("Opening the camera to take a photo.", capturePhotoForQuestion = true)
        }

        // Rule 30: Edit this photo
        if (lower.contains("edit this photo") || lower.contains("edit the photo") || lower.contains("edit photo")) {
            val latest = db.getLatestPhoto()
            return if (latest != null && File(latest.filePath).exists()) {
                val opened = shareToPhotoEditor(latest.filePath)
                if (opened) {
                    CommandOutcome("Opening your latest photo in your photo editor app.", openPhotoEditor = true)
                } else {
                    CommandOutcome("Opening the built-in photo editor.", openPhotoEditor = true)
                }
            } else {
                CommandOutcome("No photo is saved yet. Take one with Open the camera or What is this.")
            }
        }

        // Rule 27: What's on the screen
        if (lower.contains("what's on the screen") || lower.contains("what is on the screen") || lower.contains("read the screen")) {
            val a11y = UltronAccessibilityService.instance
                ?: return CommandOutcome("Please turn on Ultron Screen & Control in Android Accessibility settings so I can read the screen.")
            val screenText = a11y.readScreenText()
            if (screenText.isBlank()) {
                return CommandOutcome("I could not find any readable text on the screen right now.")
            }
            val askGemini = lower.contains("explain") || lower.contains("summarize") || lower.contains("gemini") || lower.contains("tell me about")
            if (askGemini && db.isMediaToGeminiAllowed()) {
                pendingAction = PendingAction.ConfirmScreenToGemini(cleaned, screenText)
                val prompt = "Sending this screen text to Gemini. Say yes to continue."
                UltronEvents.emitConfirmation(prompt, "screen")
                return CommandOutcome(prompt)
            }
            // Answer locally without sending screen text to Gemini (rules 3, 27)
            val preview = screenText.lines().filter { it.isNotBlank() }.take(6).joinToString(". ")
            return CommandOutcome("On the screen I see: $preview")
        }

        // Rule 32: Memory search ("What did I tell you about X")
        if (lower.contains("what did i tell you about") || lower.contains("do you remember") || lower.contains("from memory")) {
            val wantsDate = lower.contains("when") || lower.contains("date") || lower.contains("what day")
            val matches = db.searchRelevantMemories(cleaned, maxResults = 2)
                .filter { it.role == "owner" && !it.text.lowercase(Locale.US).startsWith("what did i tell you") }
            if (matches.isEmpty()) {
                return CommandOutcome("I checked your local memory, and I couldn't find anything matching that yet.")
            }
            val answer = matches.joinToString(" ") { entry ->
                if (wantsDate) {
                    "On ${entry.dateLabel}, you told me: ${entry.text}."
                } else {
                    "You mentioned: ${entry.text}."
                }
            }
            return CommandOutcome(answer)
        }

        // Rule 12: Natural greetings and small talk (varied natural sentences)
        if (lower == "hi" || lower == "hello" || lower == "hey" || lower == "good morning" || lower == "good evening" || lower == "good afternoon") {
            return CommandOutcome(greetings[Random.nextInt(greetings.size)])
        }
        if (lower == "how are you" || lower == "how are you doing" || lower == "how's it going") {
            return CommandOutcome(howAreYouReplies[Random.nextInt(howAreYouReplies.size)])
        }
        if (lower == "thank you" || lower == "thanks") {
            return CommandOutcome("Anytime! Let me know if you need anything else.")
        }

        // Default: Gemini Q&A with STRICT rule 2 (only question + 1-2 relevant memory lines)
        val relevantMem = db.searchRelevantMemories(cleaned, maxResults = 2)
            .filter { !it.text.equals(cleaned, ignoreCase = true) }
            .map { it.text }
        val reply = gemini.ask(question = cleaned, memoryLines = relevantMem)
        return CommandOutcome(reply.text)
    }

    private fun handlePendingAction(
        pending: PendingAction,
        cleaned: String,
        lower: String
    ): CommandOutcome {
        val isYes = lower == "yes" || lower == "yeah" || lower == "yep" || lower == "send it" || lower == "continue" || lower == "go ahead" || lower == "confirm"
        val isNo = lower == "no" || lower == "nope" || lower == "cancel" || lower == "stop" || lower == "don't" || lower == "dont"

        return when (pending) {
            is PendingAction.ConfirmPhotoToGemini -> {
                if (isYes) {
                    pendingAction = null
                    val reply = gemini.ask(
                        question = pending.question.ifBlank { "Describe what is in this photo clearly." },
                        photoBase64Jpeg = pending.photoBase64
                    )
                    CommandOutcome(reply.text)
                } else if (isNo) {
                    pendingAction = null
                    CommandOutcome("Okay, I kept the photo local and did not send it to Gemini.")
                } else {
                    CommandOutcome("Please say yes to send this photo to Gemini, or no to cancel.")
                }
            }

            is PendingAction.ConfirmScreenToGemini -> {
                if (isYes) {
                    pendingAction = null
                    val reply = gemini.ask(
                        question = pending.question,
                        screenText = pending.screenText
                    )
                    CommandOutcome(reply.text)
                } else if (isNo) {
                    pendingAction = null
                    CommandOutcome("Okay, I did not send the screen text to Gemini.")
                } else {
                    CommandOutcome("Please say yes to send the screen text to Gemini, or no to cancel.")
                }
            }

            is PendingAction.AskReplyText -> {
                if (isNo) {
                    pendingAction = null
                    CommandOutcome("Okay, reply cancelled.")
                } else {
                    pendingAction = PendingAction.ConfirmReplySend(
                        pending.notificationKey,
                        pending.sender,
                        cleaned
                    )
                    val prompt = "Send reply \"$cleaned\" to ${pending.sender}? Say yes to send, or no to cancel."
                    UltronEvents.emitConfirmation(prompt, "reply")
                    CommandOutcome(prompt)
                }
            }

            is PendingAction.ConfirmReplySend -> {
                if (isYes) {
                    pendingAction = null
                    val ok = UltronNotificationListener.sendReply(pending.notificationKey, pending.replyText)
                    if (ok) CommandOutcome("Reply sent to ${pending.sender}.")
                    else CommandOutcome("I could not send the reply because the notification is no longer active.")
                } else if (isNo) {
                    pendingAction = null
                    CommandOutcome("Reply cancelled.")
                } else {
                    CommandOutcome("Say yes to send your reply to ${pending.sender}, or no to cancel.")
                }
            }

            is PendingAction.ConfirmMessageSend -> {
                if (isYes) {
                    pendingAction = null
                    sendConfirmedMessage(pending.recipientName, pending.phoneOrTarget, pending.message)
                } else if (isNo) {
                    pendingAction = null
                    CommandOutcome("Message cancelled. Nothing was sent.")
                } else {
                    CommandOutcome("Please say yes to send that message to ${pending.recipientName}, or no to cancel.")
                }
            }
        }
    }

    private fun extractPhoneSlot(lower: String): Int {
        return when {
            lower.contains("phone 3") || lower.contains("phone three") -> 3
            lower.contains("phone 2") || lower.contains("phone two") -> 2
            else -> 1
        }
    }

    private fun lookupLocalContactPhone(name: String): String? {
        return try {
            val cr = context.contentResolver
            cr.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                "LOWER(${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME}) LIKE ?",
                arrayOf("%${name.lowercase(Locale.US)}%"),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(1) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun sendConfirmedMessage(name: String, phone: String?, message: String): CommandOutcome {
        if (phone.isNullOrBlank()) {
            return CommandOutcome("I couldn't find a phone number for $name in your contacts.")
        }
        return try {
            val sms = SmsManager.getDefault()
            sms.sendTextMessage(phone, null, message, null, null)
            UltronLogger.log("MSG", "SMS sent after owner confirmation.")
            CommandOutcome("Message sent to $name.")
        } catch (_: Exception) {
            // Fall back to opening SMS compose intent
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(phone)}")).apply {
                putExtra("sms_body", message)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(intent)
                CommandOutcome("I opened your messaging app with the message ready for $name.")
            } catch (_: Exception) {
                CommandOutcome("Could not send the message to $name. Check SMS permission.")
            }
        }
    }

    fun shareToPhotoEditor(filePath: String): Boolean {
        return try {
            val file = File(filePath)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val editIntent = Intent(Intent.ACTION_EDIT).apply {
                setDataAndType(uri, "image/jpeg")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(editIntent, "Edit photo with").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            true
        } catch (_: Exception) {
            false
        }
    }
}
