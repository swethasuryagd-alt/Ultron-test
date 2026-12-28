package com.ultron.assistant.system

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.AlarmClock
import android.provider.Settings
import android.view.KeyEvent
import com.ultron.assistant.UltronApp
import com.ultron.assistant.data.db.ReminderEntity
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class DeviceController(private val context: Context) {

    fun getTimeReply(): String {
        val fmt = SimpleDateFormat("h:mm a", Locale.getDefault())
        return "It is ${fmt.format(Date())}."
    }

    fun getDateReply(): String {
        val fmt = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault())
        return "Today is ${fmt.format(Date())}."
    }

    fun getBatteryReply(): String {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return if (pct >= 0) {
            if (charging) "Battery is at $pct percent and charging."
            else "Battery is at $pct percent."
        } else {
            "I could not read the battery level."
        }
    }

    fun adjustVolume(increase: Boolean): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        val before = am.getStreamVolume(stream)
        val max = am.getStreamMaxVolume(stream)
        val dir = if (increase) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        am.adjustStreamVolume(stream, dir, 0)
        val after = am.getStreamVolume(stream)
        return when {
            after != before -> {
                val pct = if (max > 0) (after * 100) / max else after
                if (increase) "Volume increased to $after of $max ($pct percent)."
                else "Volume decreased to $after of $max ($pct percent)."
            }
            increase -> "Volume is already at maximum ($after of $max)."
            else -> "Volume is already at minimum ($after of $max)."
        }
    }

    fun adjustBrightness(increase: Boolean): String {
        if (!Settings.System.canWrite(context)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (_: Exception) {
            }
            return "Please allow Modify System Settings for Ultron to change brightness."
        }

        val cr = context.contentResolver
        // Disable automatic brightness first
        Settings.System.putInt(
            cr,
            Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
        )
        val before = try {
            Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS)
        } catch (_: Exception) {
            128
        }.coerceIn(20, 255)

        val target = (if (increase) before + 25 else before - 25).coerceIn(20, 255)
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, target)
        val after = try {
            Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS)
        } catch (_: Exception) {
            target
        }

        return when {
            after != before -> {
                val pct = (after * 100) / 255
                if (increase) "Brightness increased to $after out of 255 ($pct percent)."
                else "Brightness decreased to $after out of 255 ($pct percent)."
            }
            increase -> "Brightness is already at maximum ($after of 255)."
            else -> "Brightness is already at minimum ($after of 255)."
        }
    }

    fun turnOffScreen(): String {
        val (shOk, shMsg) = ShizukuBridge.sendKeyEvent(223) // KEYCODE_SLEEP
        if (shOk) return "Screen turned off."

        val (tmOk, _) = TermuxFallback.sendKeyEventIfNeeded(context, 223)
        if (tmOk) return "Sent screen sleep through Termux fallback."

        val acc = UltronAccessibilityService.instance
        if (acc != null && acc.lockScreenFallback()) {
            return "Screen turned off using Accessibility."
        }
        return "Screen sleep needs Shizuku, Termux fallback, or Ultron Accessibility enabled ($shMsg)."
    }

    @Suppress("DEPRECATION")
    fun turnOnScreen(): String {
        // ONLY sends KEYCODE_WAKEUP — NEVER unlocks the phone!
        val (shOk, _) = ShizukuBridge.sendKeyEvent(224) // KEYCODE_WAKEUP
        if (shOk) return "Screen woken up. Stopping at the lock screen."

        val (tmOk, _) = TermuxFallback.sendKeyEventIfNeeded(context, 224)
        if (tmOk) return "Sent wake signal through Termux fallback. Stopping at the lock screen."

        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "ultron:wakeup_only"
            )
            wl.acquire(2000L)
            wl.release()
            "Screen woken up. Stopping at the lock screen."
        } catch (_: Exception) {
            "Could not wake the screen. Enable Shizuku or Termux fallback."
        }
    }

    fun goHome(): String {
        val acc = UltronAccessibilityService.instance
        if (acc != null && acc.goHome()) {
            return "Going home."
        }
        val home = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return try {
            context.startActivity(home)
            "Accessibility is off, so I opened the home launcher directly."
        } catch (_: Exception) {
            "Please enable Ultron Accessibility to go home."
        }
    }

    fun resolveAppPackage(rawName: String): Pair<String?, String> {
        val q = rawName.lowercase(Locale.ROOT).trim()
        val known = mapOf(
            "instagram" to ("com.instagram.android" to "Instagram"),
            "whatsapp" to ("com.whatsapp" to "WhatsApp"),
            "youtube" to ("com.google.android.youtube" to "YouTube"),
            "maps" to ("com.google.android.apps.maps" to "Maps"),
            "google maps" to ("com.google.android.apps.maps" to "Maps"),
            "gmail" to ("com.google.android.gm" to "Gmail"),
            "chrome" to ("com.android.chrome" to "Chrome"),
            "spotify" to ("com.spotify.music" to "Spotify"),
            "music" to ("com.google.android.apps.youtube.music" to "Music"),
            "youtube music" to ("com.google.android.apps.youtube.music" to "YouTube Music"),
            "camera" to (null to "Camera"),
            "settings" to ("com.android.settings" to "Settings"),
            "phone" to ("com.google.android.dialer" to "Phone"),
            "messages" to ("com.google.android.apps.messaging" to "Messages"),
            "telegram" to ("org.telegram.messenger" to "Telegram")
        )
        known[q]?.let { return it }

        // Dynamic lookup across installed launchable apps
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
        for (ri in apps) {
            val label = ri.loadLabel(pm).toString()
            if (label.lowercase(Locale.ROOT).contains(q)) {
                return ri.activityInfo.packageName to label
            }
        }
        return null to rawName
    }

    fun openApp(rawName: String): String {
        val (pkg, label) = resolveAppPackage(rawName)
        if (pkg == null) return "I could not find an app named $rawName."
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return "$label is not installed on this phone."
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(launch)
            "Opening $label."
        } catch (_: Exception) {
            "Could not open $label."
        }
    }

    fun closeApp(rawName: String): String {
        val (pkg, label) = resolveAppPackage(rawName)
        if (pkg == null) return "I could not find an app named $rawName."

        val (shOk, shMsg) = ShizukuBridge.forceStopPackage(pkg)
        if (shOk) return "Force-stopped $label using Shizuku."

        val (tmOk, _) = TermuxFallback.forceStopIfNeeded(context, pkg)
        if (tmOk) return "Requested force-stop for $label through Termux fallback."

        // Closest supported action without ADB/Shizuku: send home and open App Info so owner can tap Force Stop
        UltronAccessibilityService.instance?.goHome()
        return try {
            val info = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$pkg")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(info)
            "Android blocks direct force-stop without Shizuku ($shMsg). I returned home and opened $label settings."
        } catch (_: Exception) {
            "Closing $label requires Shizuku or Termux fallback."
        }
    }

    suspend fun playSong(): String {
        val musicCandidates = listOf(
            "com.spotify.music",
            "com.google.android.apps.youtube.music",
            "com.apple.android.music",
            "com.amazon.mp3"
        )
        val launched = musicCandidates.firstOrNull { pkg ->
            context.packageManager.getLaunchIntentForPackage(pkg)?.let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(it)
                true
            } ?: false
        }
        if (launched == null) {
            val generic = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(generic)
            } catch (_: Exception) {
                return "No music app found on this phone."
            }
        }
        delay(900)
        // Dispatch media play key + try Accessibility play button click
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
        val clicked = UltronAccessibilityService.instance?.clickPlayButtonIfVisible() == true
        return if (clicked) "Opened music and pressed play."
        else "Opened your music app and sent the play command."
    }

    fun openMapsDestination(destination: String): String {
        val clean = destination.trim().ifEmpty { "Chennai" }
        val uri = Uri.parse("google.navigation:q=${Uri.encode(clean)}")
        val mapIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.google.android.apps.maps")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return try {
            context.startActivity(mapIntent)
            "Opening Maps for $clean."
        } catch (_: Exception) {
            val fallback = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://maps.google.com/?q=${Uri.encode(clean)}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(fallback)
                "Opening Maps link for $clean."
            } catch (_: Exception) {
                "Could not open Maps."
            }
        }
    }

    suspend fun setReminder(reminderText: String, timePhrase: String): String {
        val cal = parseTimePhrase(timePhrase)
        val triggerAt = cal.timeInMillis
        val id = ((triggerAt / 1000L) % 90000L).toInt() + 1000

        UltronApp.instance.database.dao().insertReminder(
            ReminderEntity(text = reminderText, triggerAt = triggerAt, completed = false)
        )

        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            putExtra("reminder_text", reminderText)
            putExtra("reminder_id", id)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            id,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        } catch (_: SecurityException) {
            am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }

        val fmt = SimpleDateFormat("EEEE, MMM d 'at' h:mm a", Locale.getDefault())
        return "Reminder set: \"$reminderText\" for ${fmt.format(cal.time)}."
    }

    fun setSystemAlarm(hour: Int, minute: Int, label: String): String {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, label.ifBlank { "Ultron Alarm" })
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return try {
            context.startActivity(intent)
            String.format(Locale.getDefault(), "Alarm set for %02d:%02d.", hour, minute)
        } catch (_: Exception) {
            "Could not set system alarm."
        }
    }

    private fun parseTimePhrase(phrase: String): Calendar {
        val cal = Calendar.getInstance()
        val p = phrase.lowercase(Locale.ROOT)
        if (p.contains("tomorrow")) cal.add(Calendar.DAY_OF_YEAR, 1)

        val relMin = Regex("in\\s+(\\d+)\\s*(min|minute|minutes)").find(p)
        if (relMin != null) {
            cal.add(Calendar.MINUTE, relMin.groupValues[1].toInt())
            return cal
        }
        val relHour = Regex("in\\s+(\\d+)\\s*(hr|hour|hours)").find(p)
        if (relHour != null) {
            cal.add(Calendar.HOUR_OF_DAY, relHour.groupValues[1].toInt())
            return cal
        }

        val timeRegex = Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?")
        val m = timeRegex.find(p)
        if (m != null) {
            var hour = m.groupValues[1].toInt().coerceIn(0, 23)
            val minute = m.groupValues[2].toIntOrNull()?.coerceIn(0, 59) ?: 0
            val ampm = m.groupValues[3]
            if (ampm == "pm" && hour in 1..11) hour += 12
            if (ampm == "am" && hour == 12) hour = 0
            cal.set(Calendar.HOUR_OF_DAY, hour)
            cal.set(Calendar.MINUTE, minute)
            cal.set(Calendar.SECOND, 0)
            if (cal.timeInMillis <= System.currentTimeMillis() && !p.contains("tomorrow")) {
                cal.add(Calendar.DAY_OF_YEAR, 1)
            }
        } else {
            cal.add(Calendar.MINUTE, 15)
        }
        return cal
    }
}
