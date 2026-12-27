package com.ultron.assistant

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import kotlin.math.roundToInt

data class AdbCommandResult(
    val ok: Boolean,
    val reply: String,
    val phoneId: String,
    val currentLevel: String = "",
    val newLevel: String = "",
    val detail: String = ""
)

class AdbController(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = UltronPrefs(appContext)
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // Keep track of last known levels per phone ID when Termux stdout isn't available synchronously
    private val lastVolumeByPhone = mutableMapOf<String, Int>()
    private val lastBrightnessByPhone = mutableMapOf<String, Int>()

    private fun isTermuxInstalled(): Boolean {
        return try {
            appContext.packageManager.getPackageInfo("com.termux", 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    /**
     * Strictly resolves Phone 2 when explicitly requested; never falls back to Phone 1!
     */
    fun resolvePhoneId(usePhone2: Boolean): Pair<String, String?> {
        return if (usePhone2) {
            val id = prefs.phone2AdbId.trim()
            if (id.isEmpty()) Pair("", "Add Phone 2 ADB ID in Ultron Settings first.")
            else Pair(id, null)
        } else {
            val id = prefs.phone1AdbId.trim()
            if (id.isEmpty()) Pair("", "Add Phone 1 ADB ID in Ultron Settings first.")
            else Pair(id, null)
        }
    }

    /**
     * Sends `adb -s <id> shell <cmd>` through Termux RUN_COMMAND.
     * Note: We also write output to a temp file? Termux runs in its own sandbox,
     * so we rely on Termux PendingIntent result extras (`stdout`/`stderr`/`exitCode`) when supported.
     */
    fun runTermuxAdb(phoneId: String, shellCommand: String, background: Boolean = true): Boolean {
        if (!isTermuxInstalled()) return false
        return try {
            val intent = Intent("com.termux.RUN_COMMAND").apply {
                setClassName("com.termux", "com.termux.app.RunCommandService")
                putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/adb")
                putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-s", phoneId, "shell", shellCommand))
                putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home")
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", background)
                putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(intent)
            } else {
                appContext.startService(intent)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun runArbitraryTermuxCommand(commandText: String): Boolean {
        if (!isTermuxInstalled()) return false
        return try {
            val intent = Intent("com.termux.RUN_COMMAND").apply {
                setClassName("com.termux", "com.termux.app.RunCommandService")
                putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/sh")
                putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-c", commandText))
                putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home")
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", false)
                putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(intent)
            } else {
                appContext.startService(intent)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun wakePhone(usePhone2: Boolean, mode: UltronMode): AdbCommandResult {
        val (phoneId, err) = resolvePhoneId(usePhone2)
        if (err != null) return AdbCommandResult(false, err, "", detail = err)
        val sent = runTermuxAdb(phoneId, "input keyevent KEYCODE_WAKEUP")
        val targetLabel = if (usePhone2) "phone 2" else "the phone"
        val reply = if (sent) "Waking $targetLabel. Unlock with your fingerprint or face."
        else "Termux is not available. Install Termux and allow RUN_COMMAND."
        PipelineTraceBus.log(TraceCategory.ACTION, "ADB wake: KEYCODE_WAKEUP", mode, phoneId = phoneId)
        return AdbCommandResult(sent, reply, phoneId)
    }

    fun sleepPhone(usePhone2: Boolean, mode: UltronMode): AdbCommandResult {
        val (phoneId, err) = resolvePhoneId(usePhone2)
        if (err != null) return AdbCommandResult(false, err, "", detail = err)
        val sent = runTermuxAdb(phoneId, "input keyevent KEYCODE_SLEEP")
        val targetLabel = if (usePhone2) "phone 2" else "the screen"
        val reply = if (sent) "Turning off $targetLabel."
        else "Termux is not available. Install Termux and allow RUN_COMMAND."
        PipelineTraceBus.log(TraceCategory.ACTION, "ADB sleep: KEYCODE_SLEEP", mode, phoneId = phoneId)
        return AdbCommandResult(sent, reply, phoneId)
    }

    /**
     * Unlocks the target phone via ADB using the owner's encrypted PIN/password/pattern stored in Settings.
     * Caller MUST verify the owner's enrolled voice profile before calling this.
     * Never logs the credential in plaintext.
     */
    fun unlockPhoneWithSavedCredential(usePhone2: Boolean, mode: UltronMode): AdbCommandResult {
        val (phoneId, err) = resolvePhoneId(usePhone2)
        if (err != null) return AdbCommandResult(false, err, "", detail = err)

        val cred = prefs.deviceUnlockCredential
        val credType = prefs.unlockCredentialType
        if (cred.isBlank()) {
            val msg = "No unlock password or pattern is saved in Ultron Settings."
            PipelineTraceBus.log(TraceCategory.SECURITY, "ADB unlock blocked: no saved credential", mode, phoneId = phoneId)
            return AdbCommandResult(false, msg, phoneId)
        }

        val shellCmd = when (credType) {
            "pattern" -> buildPatternUnlockCommand(cred)
            else -> {
                val escaped = shellEscapeForInputText(cred)
                "input keyevent KEYCODE_WAKEUP && sleep 0.4 && input swipe 540 1800 540 500 250 && sleep 0.35 && input text $escaped && sleep 0.15 && input keyevent KEYCODE_ENTER"
            }
        }
        val sent = runTermuxAdb(phoneId, shellCmd)
        PipelineTraceBus.log(
            TraceCategory.SECURITY,
            if (sent) "ADB unlock sequence sent ($credType, redacted)" else "ADB unlock failed to launch Termux",
            mode,
            phoneId = phoneId
        )
        val targetLabel = if (usePhone2) "phone 2" else "the phone"
        return AdbCommandResult(
            sent,
            if (sent) "Unlocking $targetLabel." else "Termux is not available for ADB unlock.",
            phoneId
        )
    }

    private fun buildPatternUnlockCommand(patternDigits: String): String {
        // Maps digits 1..9 onto standard 3x3 lockscreen grid normalized around 1080x2400
        val coords = mapOf(
            '1' to Pair(270, 1260), '2' to Pair(540, 1260), '3' to Pair(810, 1260),
            '4' to Pair(270, 1530), '5' to Pair(540, 1530), '6' to Pair(810, 1530),
            '7' to Pair(270, 1800), '8' to Pair(540, 1800), '9' to Pair(810, 1800)
        )
        val points = patternDigits.filter { it in '1'..'9' }.mapNotNull { coords[it] }
        if (points.size < 2) {
            return "input keyevent KEYCODE_WAKEUP && sleep 0.4 && input swipe 540 1800 540 500 250"
        }
        // Chain swipe segments quickly across the pattern nodes
        val segs = mutableListOf(
            "input keyevent KEYCODE_WAKEUP",
            "sleep 0.4",
            "input swipe 540 1800 540 500 250",
            "sleep 0.4"
        )
        for (i in 0 until points.size - 1) {
            val a = points[i]
            val b = points[i + 1]
            segs.add("input swipe ${a.first} ${a.second} ${b.first} ${b.second} 120")
        }
        return segs.joinToString(" && ")
    }

    private fun shellEscapeForInputText(raw: String): String {
        // Escape spaces as %s for Android `input text` and shell-quote safely
        val spaced = raw.replace(" ", "%s")
        return "'" + spaced.replace("'", "'\\''") + "'"
    }

    fun openApp(appNameOrPackage: String, usePhone2: Boolean, mode: UltronMode): AdbCommandResult {
        val pkg = resolvePackageName(appNameOrPackage)
        if (!usePhone2 && prefs.phone1AdbId.isBlank()) {
            // Local launch fallback for Phone 1 if no ADB ID is set
            val launch = appContext.packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                appContext.startActivity(launch)
                PipelineTraceBus.log(TraceCategory.ACTION, "Opened app locally: $pkg", mode)
                return AdbCommandResult(true, "Opening $appNameOrPackage.", "local")
            }
        }
        val (phoneId, err) = resolvePhoneId(usePhone2)
        if (err != null) return AdbCommandResult(false, err, "", detail = err)
        val cmd = "monkey -p $pkg -c android.intent.category.LAUNCHER 1"
        val sent = runTermuxAdb(phoneId, cmd)
        PipelineTraceBus.log(TraceCategory.ACTION, "ADB open app: $pkg", mode, phoneId = phoneId)
        val reply = if (sent) "Opening $appNameOrPackage." else "Termux is not available to open apps."
        return AdbCommandResult(sent, reply, phoneId)
    }

    fun closeApp(appNameOrPackage: String, usePhone2: Boolean, mode: UltronMode): AdbCommandResult {
        val (phoneId, err) = resolvePhoneId(usePhone2)
        if (err != null) return AdbCommandResult(false, err, "", detail = err)
        val pkg = resolvePackageName(appNameOrPackage)
        val cmd = "am force-stop $pkg"
        val sent = runTermuxAdb(phoneId, cmd)
        PipelineTraceBus.log(TraceCategory.ACTION, "ADB close app: $pkg", mode, phoneId = phoneId)
        val reply = if (sent) "Closing $appNameOrPackage." else "Termux is not available to close apps."
        return AdbCommandResult(sent, reply, phoneId)
    }

    /**
     * Volume range 0-15. Relative step is 3 of 15. Never reports a percentage.
     */
    fun adjustVolume(delta: Int?, absoluteLevel: Int?, usePhone2: Boolean, mode: UltronMode): AdbCommandResult {
        val (phoneId, err) = resolvePhoneId(usePhone2)
        if (err != null) return AdbCommandResult(false, err, "", detail = err)

        val current = getCurrentVolumeLevel(phoneId, usePhone2)
        val newLevel = when {
            absoluteLevel != null -> absoluteLevel.coerceIn(0, 15)
            delta != null -> (current + delta).coerceIn(0, 15)
            else -> current
        }
        lastVolumeByPhone[phoneId] = newLevel

        val cmd = "cmd media_session volume --stream 3 --set $newLevel"
        val sent = runTermuxAdb(phoneId, cmd)

        // Also update local AudioManager stream when targeting Phone 1 (phone in hand)
        if (!usePhone2) {
            try {
                val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val mapped = ((newLevel / 15.0) * maxVol).roundToInt().coerceIn(0, maxVol)
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, mapped, 0)
            } catch (_: Exception) {
            }
        }

        val reply = "Volume is now at level $newLevel of 15."
        PipelineTraceBus.log(
            TraceCategory.ACTION,
            "ADB volume ${if (sent) "sent" else "local only"}: $cmd",
            mode,
            phoneId = phoneId,
            currentLevel = "$current/15",
            newLevel = "$newLevel/15"
        )
        return AdbCommandResult(true, reply, phoneId, currentLevel = "$current/15", newLevel = "$newLevel/15")
    }

    private fun getCurrentVolumeLevel(phoneId: String, usePhone2: Boolean): Int {
        if (!usePhone2) {
            return try {
                val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                ((cur.toDouble() / max) * 15.0).roundToInt().coerceIn(0, 15)
            } catch (_: Exception) {
                lastVolumeByPhone[phoneId] ?: 7
            }
        }
        return lastVolumeByPhone[phoneId] ?: 8
    }

    /**
     * Brightness range 0-255. Relative step is 25, floor 20, ceiling 255.
     * Absolute percentage is converted to 0-255 (50 -> 128).
     */
    fun adjustBrightness(
        delta: Int?,
        absolutePercent: Int?,
        usePhone2: Boolean,
        mode: UltronMode
    ): AdbCommandResult {
        val (phoneId, err) = resolvePhoneId(usePhone2)
        if (err != null) return AdbCommandResult(false, err, "", detail = err)

        val current = getCurrentBrightnessLevel(phoneId, usePhone2)
        val newLevel = when {
            absolutePercent != null -> {
                ((absolutePercent.coerceIn(0, 100) * 255.0) / 100.0).roundToInt().coerceIn(0, 255)
            }
            delta != null -> {
                (current + delta).coerceIn(20, 255)
            }
            else -> current
        }
        lastBrightnessByPhone[phoneId] = newLevel

        val shellCmd = buildString {
            append("settings get system screen_brightness >/dev/null; ")
            append("settings put system screen_brightness_mode 0; ")
            append("settings put system screen_brightness ")
            append(newLevel)
        }
        val sent = runTermuxAdb(phoneId, shellCmd)
        val reply = "Brightness is now at level $newLevel of 255."
        PipelineTraceBus.log(
            TraceCategory.ACTION,
            if (sent) "ADB brightness updated (auto off)" else "Termux missing for ADB brightness",
            mode,
            phoneId = phoneId,
            currentLevel = "$current/255",
            newLevel = "$newLevel/255"
        )
        return AdbCommandResult(
            sent || !usePhone2,
            if (sent) reply else "Termux is not available to change brightness via ADB.",
            phoneId,
            currentLevel = "$current/255",
            newLevel = "$newLevel/255"
        )
    }

    private fun getCurrentBrightnessLevel(phoneId: String, usePhone2: Boolean): Int {
        if (!usePhone2) {
            return try {
                Settings.System.getInt(appContext.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
                    .coerceIn(20, 255)
            } catch (_: Exception) {
                lastBrightnessByPhone[phoneId] ?: 128
            }
        }
        return lastBrightnessByPhone[phoneId] ?: 128
    }

    fun runCustomShell(rawShell: String, usePhone2: Boolean, mode: UltronMode): AdbCommandResult {
        val (phoneId, err) = resolvePhoneId(usePhone2)
        if (err != null) return AdbCommandResult(false, err, "", detail = err)
        val cleaned = rawShell.trim()
        if (cleaned.isEmpty()) return AdbCommandResult(false, "Tell me which ADB command to run.", phoneId)
        val sent = runTermuxAdb(phoneId, cleaned)
        PipelineTraceBus.log(TraceCategory.ACTION, "ADB shell: $cleaned", mode, phoneId = phoneId)
        val targetLabel = if (usePhone2) "phone 2" else "phone 1"
        return AdbCommandResult(
            sent,
            if (sent) "Sent command to $targetLabel." else "Termux is not available to run ADB.",
            phoneId
        )
    }

    private fun resolvePackageName(input: String): String {
        val lower = input.trim().lowercase()
        val known = mapOf(
            "whatsapp" to "com.whatsapp",
            "youtube" to "com.google.android.youtube",
            "chrome" to "com.android.chrome",
            "camera" to "com.android.camera",
            "instagram" to "com.instagram.android",
            "termux" to "com.termux",
            "settings" to "com.android.settings",
            "maps" to "com.google.android.apps.maps",
            "spotify" to "com.spotify.music",
            "gmail" to "com.google.android.gm",
            "telegram" to "org.telegram.messenger",
            "claude" to "com.anthropic.claude",
            "play store" to "com.android.vending",
            "gallery" to "com.google.android.apps.photos",
            "photos" to "com.google.android.apps.photos",
            "phone" to "com.google.android.dialer",
            "messages" to "com.google.android.apps.messaging",
            "clock" to "com.google.android.deskclock",
            "calculator" to "com.google.android.calculator",
            "free fire" to "com.dts.freefireth",
            "bgmi" to "com.pubg.imobile"
        )
        known[lower]?.let { return it }
        if (lower.contains(".") && !lower.contains(" ")) return lower

        // Try dynamic match against installed app labels
        return try {
            val pm = appContext.packageManager
            val apps = pm.getInstalledApplications(0)
            apps.firstOrNull { app ->
                val label = pm.getApplicationLabel(app).toString().lowercase()
                label == lower || label.contains(lower)
            }?.packageName ?: lower.replace(" ", "")
        } catch (_: Exception) {
            lower.replace(" ", "")
        }
    }
}
