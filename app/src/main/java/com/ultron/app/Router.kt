package com.ultron.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import android.telephony.SmsManager
import android.view.KeyEvent
import androidx.core.content.ContextCompat

data class RouteResult(
    val reply: String,
    val speak: Boolean = true
)

object Router {
    @Volatile
    private var torchOn: Boolean = false

    private val APP_ALIASES = mapOf(
        "youtube" to "com.google.android.youtube",
        "spotify" to "com.spotify.music",
        "whatsapp" to "com.whatsapp",
        "chrome" to "com.android.chrome",
        "instagram" to "com.instagram.android",
        "telegram" to "org.telegram.messenger",
        "gmail" to "com.google.android.gm",
        "maps" to "com.google.android.apps.maps",
        "termux" to "com.termux",
        "camera" to "com.android.camera",
        "settings" to "com.android.settings",
        "discord" to "com.discord",
        "netflix" to "com.netflix.mediaclient",
        "phone" to "com.google.android.dialer"
    )

    fun handle(context: Context, rawText: String): RouteResult {
        val text = rawText.trim()
        if (text.isEmpty()) return RouteResult("Listening.", speak = false)
        val lower = text.lowercase()

        // 1. Mode switching
        if (lower == "game mode" || lower == "switch to game mode" || lower == "enable game mode") {
            return switchMode(context, UltronService.MODE_GAME)
        }
        if (lower == "class mode" || lower == "switch to class mode" || lower == "enable class mode") {
            return switchMode(context, UltronService.MODE_CLASS)
        }
        if (lower == "friend mode" || lower == "switch to friend mode" || lower == "enable friend mode") {
            return switchMode(context, UltronService.MODE_FRIEND)
        }
        if (lower == "professional mode" || lower == "pro mode" || lower == "switch to professional mode") {
            return switchMode(context, UltronService.MODE_PROFESSIONAL)
        }
        if (lower == "normal mode" || lower == "switch to normal mode" || lower == "default mode") {
            return switchMode(context, UltronService.MODE_NORMAL)
        }

        // 2. Friend-mode draft approval / dismissal
        if (lower in listOf("approve", "approve reply", "send draft", "send reply", "yes send", "yes send it")) {
            val res = NotifListener.sendApprovedDraft(context, null)
            return RouteResult(res)
        }
        if (lower in listOf("dismiss draft", "cancel draft", "ignore draft", "skip reply")) {
            return RouteResult(NotifListener.dismissDraft(null))
        }

        // 3. ADB / second phone control
        if (lower.startsWith("adb ")) {
            return RouteResult(Adb.run(context, text))
        }
        if (lower.startsWith("other phone ") || lower.startsWith("second phone ") || lower.startsWith("phone 2 ")) {
            val cmd = text.substringAfter(" ").substringAfter(" ").trim()
            return RouteResult(Adb.runOnSecondPhone(context, cmd))
        }
        val deviceMatch = Regex("^device\\s+(\\S+)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)
        if (deviceMatch != null) {
            val id = deviceMatch.groupValues[1]
            val cmd = deviceMatch.groupValues[2]
            return RouteResult(Adb.run(context, cmd, id))
        }

        // 4. Flashlight
        if (lower.contains("flashlight") || lower.contains("torch")) {
            val turnOn = when {
                lower.contains("off") -> false
                lower.contains("on") -> true
                else -> !torchOn
            }
            return RouteResult(setFlashlight(context, turnOn))
        }

        // 5. Volume (ALWAYS reports LEVELS, never percentages)
        if (lower.contains("volume") || lower == "mute" || lower == "unmute") {
            return RouteResult(handleVolume(context, lower))
        }

        // 6. Brightness (ALWAYS reports LEVELS out of 255, never percentages)
        if (lower.contains("brightness")) {
            return RouteResult(handleBrightness(context, lower))
        }

        // 7. Screen lock
        if (lower in listOf("lock screen", "lock phone", "lock the phone", "lock device", "screen lock")) {
            return RouteResult(lockScreen(context))
        }

        // 8. Accessibility navigation & scrolling
        if (lower.contains("auto scroll") || lower.contains("autoscroll")) {
            val acc = UltronAccessibility.instance
                ?: return RouteResult("Enable Ultron Accessibility in Settings to use Auto Scroll.")
            return if (lower.contains("stop") || lower.contains("off")) {
                acc.stopAutoScroll()
                RouteResult("Auto Scroll stopped.")
            } else if (lower.contains("start") || lower.contains("on")) {
                acc.startAutoScroll()
                RouteResult("Auto Scroll started.")
            } else {
                val active = acc.toggleAutoScroll()
                RouteResult(if (active) "Auto Scroll started." else "Auto Scroll stopped.")
            }
        }
        if (lower == "scroll down" || lower == "swipe down") {
            val acc = UltronAccessibility.instance ?: return RouteResult("Enable Ultron Accessibility in Settings.")
            return RouteResult(if (acc.scrollDown()) "Scrolled down." else "Scroll failed.")
        }
        if (lower == "scroll up" || lower == "swipe up") {
            val acc = UltronAccessibility.instance ?: return RouteResult("Enable Ultron Accessibility in Settings.")
            return RouteResult(if (acc.scrollUp()) "Scrolled up." else "Scroll failed.")
        }
        if (lower in listOf("go back", "back")) {
            val acc = UltronAccessibility.instance ?: return RouteResult("Enable Ultron Accessibility in Settings.")
            return RouteResult(if (acc.goBack()) "Back." else "Back action failed.")
        }
        if (lower in listOf("go home", "home screen")) {
            val acc = UltronAccessibility.instance ?: return RouteResult("Enable Ultron Accessibility in Settings.")
            return RouteResult(if (acc.goHome()) "Home." else "Home action failed.")
        }
        if (lower in listOf("recent apps", "recents", "app switcher")) {
            val acc = UltronAccessibility.instance ?: return RouteResult("Enable Ultron Accessibility in Settings.")
            return RouteResult(if (acc.openRecents()) "Recent apps opened." else "Recents failed.")
        }

        // 9. Music & Spotify Play
        if (lower.contains("spotify") && lower.contains("play")) {
            val acc = UltronAccessibility.instance
            if (acc != null && acc.tapSpotifyPlay()) {
                return RouteResult("Tapped Play on Spotify.")
            }
            sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY)
            return RouteResult("Sent Play command to music.")
        }
        if (lower in listOf("play music", "resume music", "play song", "music play")) {
            sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY)
            return RouteResult("Playing music.")
        }
        if (lower in listOf("pause music", "stop music", "pause song", "music pause")) {
            sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
            return RouteResult("Paused music.")
        }
        if (lower in listOf("next song", "next track", "skip song", "skip track")) {
            sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT)
            return RouteResult("Skipped to next track.")
        }
        if (lower in listOf("previous song", "previous track", "last song")) {
            sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            return RouteResult("Went back to previous track.")
        }

        // 10. Calls
        if (lower.startsWith("call ") || lower.startsWith("dial ")) {
            val target = text.substringAfter(" ").trim()
            return RouteResult(makeCall(context, target))
        }

        // 11. WhatsApp
        if (lower.startsWith("whatsapp ")) {
            return RouteResult(sendWhatsApp(context, text.removePrefix("whatsapp").removePrefix("WhatsApp").trim()))
        }

        // 12. SMS / Text message
        if (lower.startsWith("text ") || lower.startsWith("sms ") || lower.startsWith("message ")) {
            return RouteResult(sendSms(context, text.substringAfter(" ").trim()))
        }

        // 13. Email
        if (lower.startsWith("email ") || lower.startsWith("send email ")) {
            val body = text.substringAfter("email ", "").trim()
            return RouteResult(sendEmail(context, body))
        }

        // 14. Timers
        if (lower.contains("timer")) {
            return RouteResult(setTimer(context, lower))
        }

        // 15. Alarms
        if (lower.contains("alarm")) {
            return RouteResult(setAlarm(context, lower))
        }

        // 16. Reminders
        if (lower.startsWith("remind me") || lower.startsWith("reminder ")) {
            return RouteResult(setReminder(context, text))
        }

        // 17. Open / launch app
        if (lower.startsWith("open ") || lower.startsWith("launch ")) {
            val appName = text.substringAfter(" ").trim()
            return RouteResult(openApp(context, appName))
        }

        // 18. Unknown command -> Gemini Brain
        val mode = UltronService.getMode(context)
        val resp = Brain.ask(context, text, mode)
        return if (resp.ok) {
            RouteResult(resp.text, speak = UltronService.modeAllowsSpeech(mode))
        } else {
            RouteResult(resp.error, speak = false)
        }
    }

    private fun switchMode(context: Context, mode: String): RouteResult {
        val m = UltronService.normalizeMode(mode)
        UltronService.setMode(context, m)
        UltronService.start(context, UltronService.ACTION_MODE_CHANGED)
        val desc = when (m) {
            UltronService.MODE_GAME -> "Game mode active. Speech muted; calls and messages logged quietly."
            UltronService.MODE_CLASS -> "Class mode active. Text-only silent mode."
            UltronService.MODE_FRIEND -> "Friend mode active. I will draft replies and wait for your approval before sending."
            UltronService.MODE_PROFESSIONAL -> "Professional mode active. Formal answers with search grounding enabled."
            else -> "Normal mode active. Voice replies enabled."
        }
        return RouteResult(desc, speak = UltronService.modeAllowsSpeech(m))
    }

    private fun handleVolume(context: Context, lower: String): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = when {
            lower.contains("ring") -> AudioManager.STREAM_RING
            lower.contains("alarm") -> AudioManager.STREAM_ALARM
            lower.contains("call") -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
        val streamName = when (stream) {
            AudioManager.STREAM_RING -> "Ring"
            AudioManager.STREAM_ALARM -> "Alarm"
            AudioManager.STREAM_VOICE_CALL -> "Call"
            else -> "Media"
        }
        val max = am.getStreamMaxVolume(stream)
        val cur = am.getStreamVolume(stream)

        val numMatch = Regex("(\\d+)").find(lower)
        val newLevel = when {
            lower == "mute" || lower.contains("mute") -> 0
            lower.contains("max") || lower.contains("full") -> max
            lower.contains("min") || lower.contains("lowest") -> 0
            numMatch != null -> {
                val n = numMatch.groupValues[1].toIntOrNull() ?: cur
                n.coerceIn(0, max)
            }
            lower.contains("up") || lower.contains("increase") || lower.contains("louder") || lower.contains("raise") ->
                (cur + 2).coerceAtMost(max)
            lower.contains("down") || lower.contains("decrease") || lower.contains("quieter") || lower.contains("lower") ->
                (cur - 2).coerceAtLeast(0)
            lower == "unmute" -> (max / 2).coerceAtLeast(1)
            else -> return "$streamName volume is at level $cur of $max."
        }

        am.setStreamVolume(stream, newLevel, 0)
        return "$streamName volume set to level $newLevel of $max."
    }

    private fun handleBrightness(context: Context, lower: String): String {
        val resolver = context.contentResolver
        val current = try {
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
        } catch (_: Exception) {
            128
        }.coerceIn(0, 255)

        if (lower.contains("check") || lower.contains("what") || lower.trim() == "brightness" || lower.trim() == "brightness level") {
            return "Brightness is at level $current of 255."
        }

        if (!Settings.System.canWrite(context)) {
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            return "Grant 'Modify system settings' permission to adjust brightness. Current brightness is level $current of 255."
        }

        val numMatch = Regex("(\\d+)").find(lower)
        val nextLevel = when {
            lower.contains("max") || lower.contains("full") -> 255
            lower.contains("min") || lower.contains("dim") || lower.contains("lowest") -> 16
            numMatch != null -> (numMatch.groupValues[1].toIntOrNull() ?: current).coerceIn(0, 255)
            lower.contains("up") || lower.contains("increase") || lower.contains("brighter") || lower.contains("raise") ->
                (current + 32).coerceAtMost(255)
            lower.contains("down") || lower.contains("decrease") || lower.contains("darker") || lower.contains("lower") ->
                (current - 32).coerceAtLeast(8)
            else -> current
        }

        return try {
            Settings.System.putInt(
                resolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, nextLevel)
            "Brightness set to level $nextLevel of 255."
        } catch (e: Exception) {
            "Could not change brightness: ${e.message}. Current level is $current of 255."
        }
    }

    fun setFlashlight(context: Context, on: Boolean): String {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val camId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "No flashlight found on this device."
            cm.setTorchMode(camId, on)
            torchOn = on
            if (on) "Flashlight turned on." else "Flashlight turned off."
        } catch (e: Exception) {
            "Flashlight error: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun toggleFlashlight(context: Context): String = setFlashlight(context, !torchOn)

    fun lockScreen(context: Context): String {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(context, AdminReceiver::class.java)
        if (dpm.isAdminActive(admin)) {
            dpm.lockNow()
            return "Screen locked."
        }
        val acc = UltronAccessibility.instance
        if (acc != null && acc.lockScreen()) {
            return "Screen locked."
        }
        return "Enable Ultron Device Admin or Accessibility in Settings to lock the screen."
    }

    private fun sendMediaKey(context: Context, keyCode: Int) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    @SuppressLint("MissingPermission")
    private fun makeCall(context: Context, target: String): String {
        val number = resolveNumber(context, target) ?: return "Could not find a phone number for '$target'."
        val canCallDirectly = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        val action = if (canCallDirectly) Intent.ACTION_CALL else Intent.ACTION_DIAL
        return try {
            val intent = Intent(action, Uri.parse("tel:$number")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            if (canCallDirectly) "Calling $target." else "Opened dialer for $target."
        } catch (e: Exception) {
            "Call failed: ${e.message}"
        }
    }

    private fun sendSms(context: Context, spec: String): String {
        val split = splitRecipientAndMessage(spec) ?: return "Say: text <name or number> saying <message>."
        val (recipient, body) = split
        val number = resolveNumber(context, recipient) ?: return "No phone number found for '$recipient'."
        return try {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED) {
                @Suppress("DEPRECATION")
                val sms = SmsManager.getDefault()
                sms.sendTextMessage(number, null, body, null, null)
                "Text sent to $recipient."
            } else {
                val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")).apply {
                    putExtra("sms_body", body)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(i)
                "Opened SMS composer for $recipient."
            }
        } catch (e: Exception) {
            "SMS failed: ${e.message}"
        }
    }

    private fun sendWhatsApp(context: Context, spec: String): String {
        val split = splitRecipientAndMessage(spec)
        if (split == null) {
            return openApp(context, "whatsapp")
        }
        val (recipient, body) = split
        val rawNum = resolveNumber(context, recipient)?.filter { it.isDigit() }.orEmpty()
        return try {
            val encoded = Uri.encode(body)
            val uri = if (rawNum.isNotEmpty()) {
                Uri.parse("https://api.whatsapp.com/send?phone=$rawNum&text=$encoded")
            } else {
                Uri.parse("https://api.whatsapp.com/send?text=$encoded")
            }
            val i = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.whatsapp")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i)
            "Opened WhatsApp chat for $recipient."
        } catch (_: Exception) {
            openApp(context, "whatsapp")
        }
    }

    private fun sendEmail(context: Context, spec: String): String {
        val parts = spec.split(Regex("\\s+(?:subject|saying|about)\\s+", RegexOption.IGNORE_CASE), limit = 2)
        val to = parts.getOrNull(0)?.trim().orEmpty()
        val body = parts.getOrNull(1)?.trim().orEmpty()
        return try {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$to")).apply {
                if (body.isNotEmpty()) putExtra(Intent.EXTRA_TEXT, body)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            if (to.isNotEmpty()) "Opened email draft to $to." else "Opened email composer."
        } catch (e: Exception) {
            "Email app not available: ${e.message}"
        }
    }

    private fun setTimer(context: Context, lower: String): String {
        val match = Regex("(\\d+)\\s*(second|sec|minute|min|hour|hr)s?").find(lower)
            ?: return "Tell me how long, e.g. 'set timer for 5 minutes'."
        val amount = match.groupValues[1].toIntOrNull() ?: return "Invalid timer duration."
        val unit = match.groupValues[2]
        val seconds = when {
            unit.startsWith("h") -> amount * 3600
            unit.startsWith("m") -> amount * 60
            else -> amount
        }
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                putExtra(AlarmClock.EXTRA_MESSAGE, "Ultron Timer")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Timer set for $amount $unit."
        } catch (e: Exception) {
            "Could not set timer: ${e.message}"
        }
    }

    private fun setAlarm(context: Context, lower: String): String {
        val match = Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?").find(lower)
            ?: return "Tell me the time, e.g. 'set alarm for 7:30 am'."
        var hour = match.groupValues[1].toIntOrNull() ?: return "Invalid hour."
        val min = match.groupValues[2].toIntOrNull() ?: 0
        val ampm = match.groupValues[3]
        if (ampm == "pm" && hour < 12) hour += 12
        if (ampm == "am" && hour == 12) hour = 0
        hour = hour.coerceIn(0, 23)
        val minute = min.coerceIn(0, 59)
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minute)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                putExtra(AlarmClock.EXTRA_MESSAGE, "Ultron Alarm")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Alarm set for %02d:%02d.".format(hour, minute)
        } catch (e: Exception) {
            "Could not set alarm: ${e.message}"
        }
    }

    private fun setReminder(context: Context, rawText: String): String {
        val title = rawText
            .replace(Regex("^(remind me( to)?|reminder)\\s*", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifEmpty { "Reminder" }
        return try {
            val intent = Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                putExtra(CalendarContract.Events.TITLE, title)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Opened reminder: $title"
        } catch (e: Exception) {
            UltronService.addChatMessage(context, "system", "Reminder saved in chat: $title")
            "Reminder noted: $title"
        }
    }

    private fun openApp(context: Context, nameRaw: String): String {
        val name = nameRaw.trim().lowercase()
        val pm = context.packageManager

        if (name == "settings") {
            val i = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
            return "Opened Settings."
        }

        val aliasPkg = APP_ALIASES[name]
        if (aliasPkg != null) {
            pm.getLaunchIntentForPackage(aliasPkg)?.let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(it)
                return "Opened $nameRaw."
            }
        }

        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0)
        val match = apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase() == name
        } ?: apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase().contains(name)
        }
        return if (match != null) {
            val pkg = match.activityInfo.packageName
            pm.getLaunchIntentForPackage(pkg)?.let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(it)
                "Opened ${match.loadLabel(pm)}."
            } ?: "Could not launch $nameRaw."
        } else {
            "App '$nameRaw' not found."
        }
    }

    private fun splitRecipientAndMessage(spec: String): Pair<String, String>? {
        val m = Regex("^(.+?)\\s+(?:saying|message|text|:)\\s+(.+)$", RegexOption.IGNORE_CASE).find(spec)
        if (m != null) {
            return m.groupValues[1].trim() to m.groupValues[2].trim()
        }
        return null
    }

    private fun resolveNumber(context: Context, target: String): String? {
        val digits = target.filter { it.isDigit() || it == '+' }
        if (digits.length >= 5) return digits
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        return try {
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val proj = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            context.contentResolver.query(
                uri,
                proj,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$target%"),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(1) else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
