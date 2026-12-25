package com.ultron.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

object Adb {
    private const val TERMUX_PACKAGE = "com.termux"
    private const val TERMUX_RUN_SERVICE = "com.termux.app.RunCommandService"
    private const val TERMUX_RUN_ACTION = "com.termux.RUN_COMMAND"

    private const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"

    private const val TERMUX_BASH_PATH = "/data/data/com.termux/files/usr/bin/bash"
    private const val TERMUX_HOME = "/data/data/com.termux/files/home"

    fun isTermuxInstalled(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    TERMUX_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Runs an ADB command via Termux RUN_COMMAND service.
     * If deviceId is provided (for a second phone), automatically prefixes `-s <deviceId>`.
     */
    fun run(context: Context, rawAdbCommand: String, deviceId: String? = null): String {
        if (!isTermuxInstalled(context)) {
            return "Termux is not installed. Install Termux and Termux:API/adb tools to run ADB commands."
        }

        val cleaned = rawAdbCommand
            .trim()
            .removePrefix("adb ")
            .trim()
        if (cleaned.isEmpty()) {
            return "Provide an ADB command, e.g. 'adb devices' or 'adb shell input keyevent 26'."
        }

        val target = deviceId?.trim()?.takeIf { it.isNotEmpty() }
            ?: ""
        val fullCmd = if (target.isNotEmpty() && !cleaned.startsWith("-s ")) {
            "adb -s ${shellQuote(target)} $cleaned"
        } else {
            "adb $cleaned"
        }

        return runTermuxShell(context, fullCmd, background = cleaned != "devices")
    }

    fun runOnSecondPhone(context: Context, rawAdbCommand: String, explicitId: String? = null): String {
        val id = explicitId?.trim()?.takeIf { it.isNotEmpty() }
            ?: UltronService.getSecondPhoneId(context)
        if (id.isBlank()) {
            return "No second phone ADB ID configured. Set it in Settings or say: 'device <id> <command>'."
        }
        return run(context, rawAdbCommand, id)
    }

    private fun runTermuxShell(context: Context, script: String, background: Boolean): String {
        return try {
            val intent = Intent().apply {
                setClassName(TERMUX_PACKAGE, TERMUX_RUN_SERVICE)
                action = TERMUX_RUN_ACTION
                putExtra(EXTRA_COMMAND_PATH, TERMUX_BASH_PATH)
                putExtra(EXTRA_ARGUMENTS, arrayOf("-lc", script))
                putExtra(EXTRA_WORKDIR, TERMUX_HOME)
                putExtra(EXTRA_BACKGROUND, background)
                putExtra(EXTRA_SESSION_ACTION, "0")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            "Dispatched via Termux: $script"
        } catch (se: SecurityException) {
            "Termux denied RUN_COMMAND permission. Enable 'allow-external-apps = true' in ~/.termux/termux.properties and grant Termux permission in Android Settings."
        } catch (e: Exception) {
            "Failed to dispatch ADB command via Termux: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun shellQuote(arg: String): String {
        return "'" + arg.replace("'", "'\"'\"'") + "'"
    }
}
