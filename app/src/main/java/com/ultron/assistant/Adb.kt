package com.ultron.assistant

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

/**
 * Dispatches ADB commands through Termux RUN_COMMAND exclusively to the owner's
 * saved Phone 1 or Phone 2 ADB ID.
 *
 * Supported ADB shell commands:
 *  - Screen on:   input keyevent KEYCODE_WAKEUP
 *  - Screen off:  input keyevent KEYCODE_SLEEP
 *  - Close app:   am force-stop <package>
 *  - Open app:    monkey -p <package> -c android.intent.category.LAUNCHER 1
 *  - Volume:      cmd media_session volume --stream 3 --set <level>
 *  - Brightness:  settings put system screen_brightness <0-255>
 *
 * Strictly forbids:
 *  - controlling any ADB device ID not configured in Settings
 *  - unlocking the phone, entering PIN/passwords, or disabling lockscreen
 *  - launching Ultron Settings to bypass fingerprint authentication
 */
object Adb {

    private const val TERMUX_PACKAGE = "com.termux"
    private const val TERMUX_SERVICE = "com.termux.app.RunCommandService"
    private const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"

    private const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"

    private const val SH_PATH = "/data/data/com.termux/files/usr/bin/sh"
    private const val TERMUX_HOME = "/data/data/com.termux/files/home"

    enum class TargetPhone {
        PHONE_1,
        PHONE_2
    }

    data class Result(val ok: Boolean, val message: String, val command: String = "")

    private val SAFE_ADB_ID = Regex("^[a-zA-Z0-9.:_\\-]+$")
    private val SAFE_PACKAGE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

    private val BLOCKED_PATTERNS = listOf(
        "locksettings",
        "keyguard",
        "disable_keyguard",
        "input text",
        "SettingsActivity",
        "com.ultron.assistant/.SettingsActivity"
    )

    fun screenOn(context: Context, target: TargetPhone = TargetPhone.PHONE_1): Result =
        runAdbShell(context, target, "input keyevent KEYCODE_WAKEUP", "Turned screen on (lock screen shown)")

    fun screenOff(context: Context, target: TargetPhone = TargetPhone.PHONE_1): Result =
        runAdbShell(context, target, "input keyevent KEYCODE_SLEEP", "Turned screen off")

    fun closeApp(context: Context, packageName: String, target: TargetPhone = TargetPhone.PHONE_1): Result {
        if (!SAFE_PACKAGE.matches(packageName)) {
            return Result(false, "Invalid app package name.")
        }
        return runAdbShell(context, target, "am force-stop $packageName", "Closed $packageName")
    }

    fun openApp(context: Context, packageName: String, target: TargetPhone = TargetPhone.PHONE_1): Result {
        if (!SAFE_PACKAGE.matches(packageName)) {
            return Result(false, "Invalid app package name.")
        }
        return runAdbShell(
            context,
            target,
            "monkey -p $packageName -c android.intent.category.LAUNCHER 1",
            "Opened $packageName"
        )
    }

    fun setVolume(
        context: Context,
        level: Int,
        maxLevel: Int,
        target: TargetPhone = TargetPhone.PHONE_1
    ): Result {
        val clamped = level.coerceIn(0, maxLevel)
        return runAdbShell(
            context,
            target,
            "cmd media_session volume --stream 3 --set $clamped",
            "Volume is now at level $clamped of $maxLevel"
        )
    }

    fun setBrightness(
        context: Context,
        level: Int,
        target: TargetPhone = TargetPhone.PHONE_1
    ): Result {
        val clamped = level.coerceIn(0, 255)
        return runAdbShell(
            context,
            target,
            "settings put system screen_brightness $clamped",
            "Brightness is now at level $clamped of 255"
        )
    }

    fun runAdbShell(
        context: Context,
        target: TargetPhone,
        shellCommand: String,
        successLabel: String
    ): Result {
        val deviceId = when (target) {
            TargetPhone.PHONE_1 -> Prefs.getPhone1AdbId(context)
            TargetPhone.PHONE_2 -> Prefs.getPhone2AdbId(context)
        }
        val slotLabel = if (target == TargetPhone.PHONE_1) "Phone 1" else "Phone 2"

        if (deviceId.isEmpty()) {
            return Result(
                false,
                "$slotLabel ADB ID is not set. Add it in Ultron Settings."
            )
        }
        if (!SAFE_ADB_ID.matches(deviceId)) {
            return Result(false, "$slotLabel ADB ID contains invalid characters.")
        }

        val lower = shellCommand.lowercase()
        for (blocked in BLOCKED_PATTERNS) {
            if (lower.contains(blocked.lowercase())) {
                return Result(
                    false,
                    "Blocked: Ultron never unlocks the phone, types passwords, or bypasses Settings lock."
                )
            }
        }

        val p1 = Prefs.getPhone1AdbId(context)
        val p2 = Prefs.getPhone2AdbId(context)
        if (deviceId != p1 && deviceId != p2) {
            return Result(false, "Blocked: ADB device is not saved in Ultron Settings.")
        }

        val fullCmd = "adb -s $deviceId shell $shellCommand"
        val sent = dispatchToTermux(context, fullCmd, background = true)
        return if (sent.ok) {
            Result(true, "$successLabel.", fullCmd)
        } else {
            Result(false, sent.message, fullCmd)
        }
    }

    fun runTermuxCommand(context: Context, command: String): Result {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return Result(false, "Command is empty.")
        val lower = trimmed.lowercase()
        for (blocked in BLOCKED_PATTERNS) {
            if (lower.contains(blocked.lowercase())) {
                return Result(
                    false,
                    "Blocked: Ultron cannot run lockscreen, password, or Settings-bypass commands."
                )
            }
        }
        val sent = dispatchToTermux(context, trimmed, background = false)
        return if (sent.ok) {
            Result(true, "Sent command to Termux.", trimmed)
        } else {
            Result(false, sent.message, trimmed)
        }
    }

    private fun dispatchToTermux(context: Context, command: String, background: Boolean): Result {
        if (!isTermuxInstalled(context)) {
            return Result(false, "Termux is not installed on this phone.")
        }
        val hasPerm = ContextCompat.checkSelfPermission(
            context, "com.termux.permission.RUN_COMMAND"
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            return Result(
                false,
                "Termux RUN_COMMAND permission is not granted."
            )
        }
        return try {
            val intent = Intent(ACTION_RUN_COMMAND).apply {
                setClassName(TERMUX_PACKAGE, TERMUX_SERVICE)
                putExtra(EXTRA_COMMAND_PATH, SH_PATH)
                putExtra(EXTRA_ARGUMENTS, arrayOf("-c", command))
                putExtra(EXTRA_WORKDIR, TERMUX_HOME)
                putExtra(EXTRA_BACKGROUND, background)
                putExtra(EXTRA_SESSION_ACTION, "0")
            }
            context.startService(intent)
            Result(true, "Dispatched to Termux", command)
        } catch (e: Exception) {
            Result(false, "Could not reach Termux right now.", command)
        }
    }

    private fun isTermuxInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        true
    } catch (_: Exception) {
        false
    }
}
