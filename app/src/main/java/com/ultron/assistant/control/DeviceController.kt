package com.ultron.assistant.control

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import com.ultron.assistant.core.UltronDatabase
import com.ultron.assistant.core.UltronLogger
import com.ultron.assistant.service.UltronAccessibilityService
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Device control covering rules 18, 19, 20, 24, 25, 26, and
 * voice-verified 9-dot pattern unlock through ADB/Shizuku.
 */
class DeviceController(
    private val context: Context,
    private val db: UltronDatabase,
    private val shell: ShellExecutor
) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // ---- Rule 18: Volume with readback via cmd media_session volume ----
    fun adjustVolume(slot: Int, increase: Boolean, exactLevel: Int? = null): String {
        val before = readMediaVolume(slot)
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(15)
        val target = when {
            exactLevel != null -> exactLevel.coerceIn(0, maxVol)
            before != null -> (before + if (increase) 2 else -2).coerceIn(0, maxVol)
            else -> -1
        }

        if (target >= 0) {
            shell.execOnSlot(slot, "cmd media_session volume --stream 3 --set $target")
        } else {
            val adj = if (increase) "raise" else "lower"
            shell.execOnSlot(slot, "cmd media_session volume --stream 3 --adj $adj")
        }

        // Local fallback on phone 1 if Shizuku/Termux didn't actually change it
        var after = readMediaVolume(slot)
        if (slot == 1 && (before == after || after == null)) {
            if (target >= 0) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            } else {
                val dir = if (increase) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
            }
            after = readMediaVolume(slot) ?: audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        }

        val targetLabel = if (slot == 1) "" else " on phone $slot"
        return when {
            after == null -> "I tried changing the volume$targetLabel, but could not verify the new level."
            before != null && after == before -> "The volume$targetLabel did not change; it is still at $after."
            else -> "Volume$targetLabel is now at $after."
        }
    }

    private fun readMediaVolume(slot: Int): Int? {
        val res = shell.execOnSlot(slot, "cmd media_session volume --stream 3 --get")
        if (res.ok && res.output.isNotBlank()) {
            val m = Regex("volume is\\s+(\\d+)", RegexOption.IGNORE_CASE).find(res.output)
            if (m != null) return m.groupValues[1].toIntOrNull()
        }
        return if (slot == 1) audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) else null
    }

    // ---- Rule 19: Brightness (disable auto, step ±25 / 255, never below 20, readback) ----
    fun adjustBrightness(slot: Int, increase: Boolean): String {
        // Turn off automatic brightness first
        shell.execOnSlot(slot, "settings put system screen_brightness_mode 0")

        val before = readBrightness(slot) ?: return "I could not read the current brightness on phone $slot."
        val target = if (increase) {
            min(255, before + 25)
        } else {
            max(20, before - 25)
        }

        shell.execOnSlot(slot, "settings put system screen_brightness $target")

        // Fallback via WRITE_SETTINGS on phone 1 if permitted
        var after = readBrightness(slot)
        if (slot == 1 && (after == null || after == before) && Settings.System.canWrite(context)) {
            try {
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, target)
                after = readBrightness(slot)
            } catch (_: Exception) {
            }
        }

        val targetLabel = if (slot == 1) "" else " on phone $slot"
        return when {
            after == null -> "I changed brightness$targetLabel, but could not read it back."
            after == before -> "Brightness$targetLabel did not change; it is still at $after out of 255."
            else -> "Brightness$targetLabel is now $after out of 255."
        }
    }

    private fun readBrightness(slot: Int): Int? {
        val res = shell.execOnSlot(slot, "settings get system screen_brightness")
        if (res.ok) {
            val parsed = res.output.trim().toIntOrNull()
            if (parsed != null) return parsed
        }
        if (slot == 1) {
            return try {
                Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    // ---- Rule 20: Screen on and off ----
    fun wakeScreen(slot: Int): String {
        val res = shell.execOnSlot(slot, "input keyevent KEYCODE_WAKEUP")
        return if (res.ok) {
            if (slot == 1) "Screen is awake." else "Woke up phone $slot."
        } else {
            "Could not wake phone $slot."
        }
    }

    fun sleepScreen(slot: Int): String {
        val res = shell.execOnSlot(slot, "input keyevent KEYCODE_SLEEP")
        return if (res.ok) {
            if (slot == 1) "Screen turned off." else "Turned off phone $slot."
        } else {
            "Could not turn off phone $slot."
        }
    }

    // ---- Owner Voice-Verified 9-Dot Pattern Unlock ----
    /**
     * MUST only be called AFTER VoiceProfileEngine confirms owner voice match!
     * Wakes screen, swipes up to pattern pad, and replays the encrypted 9-dot pattern via ADB/Shizuku.
     */
    fun unlockWithPattern(slot: Int): String {
        val dots = db.getUnlockPattern()
        if (dots.size < 4) {
            return "No unlock pattern is saved yet. Add one in Settings under Device Unlock."
        }

        // 1. Wake screen
        shell.execOnSlot(slot, "input keyevent KEYCODE_WAKEUP", redactInLog = true)
        Thread.sleep(400)

        // 2. Detect screen dimensions
        val (width, height) = readScreenSize(slot)

        // 3. Load normalized 3x3 grid bounds
        val bounds = try {
            JSONObject(db.getSetting(UltronDatabase.KEY_UNLOCK_BOUNDS, "{}"))
        } catch (_: Exception) {
            JSONObject()
        }
        val left = (width * bounds.optDouble("leftPct", 0.19)).roundToInt()
        val right = (width * bounds.optDouble("rightPct", 0.81)).roundToInt()
        val top = (height * bounds.optDouble("topPct", 0.56)).roundToInt()
        val bottom = (height * bounds.optDouble("bottomPct", 0.86)).roundToInt()
        val swipeStartY = (height * bounds.optDouble("swipeStartYPct", 0.82)).roundToInt()
        val swipeEndY = (height * bounds.optDouble("swipeEndYPct", 0.25)).roundToInt()
        val midX = width / 2

        // Swipe up to open pattern lockscreen
        shell.execOnSlot(
            slot,
            "input swipe $midX $swipeStartY $midX $swipeEndY 260",
            redactInLog = true
        )
        Thread.sleep(500)

        // Build exact (x, y) coords for dots 1..9 (3x3 row-major)
        val colStep = (right - left) / 2.0
        val rowStep = (bottom - top) / 2.0
        val points = dots.map { dot ->
            val idx = dot - 1
            val r = idx / 3
            val c = idx % 3
            Pair((left + c * colStep).roundToInt(), (top + r * rowStep).roundToInt())
        }

        // Build continuous interpolated motionevent script (NEVER logged!)
        val script = StringBuilder()
        val first = points.first()
        script.append("input motionevent DOWN ${first.first} ${first.second}; sleep 0.04; ")
        for (i in 0 until points.size - 1) {
            val a = points[i]
            val b = points[i + 1]
            val steps = 4
            for (s in 1..steps) {
                val x = a.first + ((b.first - a.first) * s / steps)
                val y = a.second + ((b.second - a.second) * s / steps)
                script.append("input motionevent MOVE $x $y; sleep 0.02; ")
            }
        }
        val last = points.last()
        script.append("input motionevent UP ${last.first} ${last.second}")

        UltronLogger.security("UNLOCK", "Voice-verified pattern unlock dispatched to phone $slot.")
        val res = shell.execOnSlot(slot, script.toString(), redactInLog = true)
        return if (res.ok) {
            if (slot == 1) "Phone unlocked." else "Phone $slot unlocked."
        } else {
            "I verified your voice, but could not enter the pattern. Please check Shizuku."
        }
    }

    private fun readScreenSize(slot: Int): Pair<Int, Int> {
        val res = shell.execOnSlot(slot, "wm size")
        if (res.ok) {
            val m = Regex("(\\d+)x(\\d+)").find(res.output)
            if (m != null) {
                val w = m.groupValues[1].toIntOrNull()
                val h = m.groupValues[2].toIntOrNull()
                if (w != null && h != null && w > 200 && h > 400) return Pair(w, h)
            }
        }
        val dm = context.resources.displayMetrics
        return Pair(dm.widthPixels.coerceAtLeast(720), dm.heightPixels.coerceAtLeast(1600))
    }

    // ---- Rule 24: Home & Force Stop ----
    fun goHome(): String {
        val svc = UltronAccessibilityService.instance
        if (svc != null && svc.pressHome()) {
            return "Going back to the home screen."
        }
        val res = shell.execOnSlot(1, "input keyevent KEYCODE_HOME")
        return if (res.ok) "Going home." else "Enable Ultron Accessibility or Shizuku to go home."
    }

    fun closeApp(slot: Int, appName: String?): String {
        if (appName.isNullOrBlank()) {
            return goHome()
        }
        val pkg = findPackageByName(appName)
            ?: return "I could not find an installed app named $appName."
        val res = shell.execOnSlot(slot, "am force-stop $pkg")
        return if (res.ok) {
            "Closed $appName."
        } else {
            goHome()
        }
    }

    // ---- Rule 25: Open app & Play song ----
    fun openApp(appName: String): String {
        val pkg = findPackageByName(appName)
            ?: return "I could not find an app named $appName on your phone."
        val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return "I found $appName, but it cannot be launched directly."
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launchIntent)
        return "Opening $appName."
    }

    fun playSong(): String {
        val preferred = db.getSetting(UltronDatabase.KEY_DEFAULT_MUSIC_PKG, "")
        val musicCandidates = listOf(
            preferred,
            "com.spotify.music",
            "com.google.android.apps.youtube.music",
            "com.apple.android.music",
            "com.sec.android.app.music",
            "com.amazon.mp3"
        ).filter { it.isNotBlank() }

        val launchPkg = musicCandidates.firstOrNull {
            context.packageManager.getLaunchIntentForPackage(it) != null
        }

        if (launchPkg != null) {
            context.packageManager.getLaunchIntentForPackage(launchPkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(this)
            }
            Thread.sleep(900)
        } else {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_APP_MUSIC)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(intent)
                Thread.sleep(900)
            } catch (_: Exception) {
            }
        }

        val pressedViaA11y = UltronAccessibilityService.instance?.pressPlayButton() == true
        if (!pressedViaA11y) {
            shell.execOnSlot(1, "input keyevent KEYCODE_MEDIA_PLAY")
        }
        return "Playing music now."
    }

    // ---- Rule 26: Go to <place> ----
    fun navigateToPlace(place: String): String {
        val clean = place.trim()
        if (clean.isEmpty()) return "Where would you like to go?"
        val uri = Uri.parse("geo:0,0?q=${Uri.encode(clean)}")
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            "Opening maps for $clean."
        } catch (_: Exception) {
            "I could not find a map app on your phone."
        }
    }

    fun findPackageByName(query: String): String? {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return null
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)

        // Exact match first, then contains match
        val exact = apps.firstOrNull {
            it.loadLabel(pm).toString().trim().lowercase() == q
        }
        if (exact != null) return exact.activityInfo.packageName

        val partial = apps.firstOrNull {
            it.loadLabel(pm).toString().trim().lowercase().contains(q)
        }
        return partial?.activityInfo?.packageName
    }
}
