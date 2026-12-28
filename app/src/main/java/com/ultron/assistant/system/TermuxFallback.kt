package com.ultron.assistant.system

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

/**
 * Termux RUN_COMMAND fallback used ONLY when Shizuku is NOT running.
 * Strictly allow-listed — never accepts arbitrary commands from JavaScript.
 */
object TermuxFallback {
    private const val TERMUX_PACKAGE = "com.termux"
    private const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
    private const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"
    private val PACKAGE_REGEX = Regex("^[a-zA-Z0-9._]{3,120}$")

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        true
    } catch (_: Exception) {
        false
    }

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, PERMISSION_RUN_COMMAND) == PackageManager.PERMISSION_GRANTED

    fun statusSummary(context: Context): String = when {
        !isInstalled(context) -> "Termux not installed (optional fallback)"
        !hasPermission(context) -> "Termux installed (RUN_COMMAND permission not granted)"
        ShizukuBridge.hasPermission() -> "Standby (Shizuku is active)"
        else -> "Ready as fallback (requires Termux allow-external-apps=true)"
    }

    fun sendKeyEventIfNeeded(context: Context, keyCode: Int): Pair<Boolean, String> {
        if (ShizukuBridge.hasPermission()) return false to "Shizuku active; fallback not needed."
        if (keyCode != 223 && keyCode != 224) return false to "Key event blocked."
        return dispatch(context, "/system/bin/input", arrayOf("keyevent", keyCode.toString()))
    }

    fun forceStopIfNeeded(context: Context, packageName: String): Pair<Boolean, String> {
        if (ShizukuBridge.hasPermission()) return false to "Shizuku active; fallback not needed."
        if (!PACKAGE_REGEX.matches(packageName)) return false to "Invalid package name."
        return dispatch(context, "/system/bin/am", arrayOf("force-stop", packageName))
    }

    private fun dispatch(context: Context, path: String, args: Array<String>): Pair<Boolean, String> {
        if (!isInstalled(context)) return false to "Termux is not installed."
        if (!hasPermission(context)) return false to "Termux RUN_COMMAND permission is missing."
        return try {
            val intent = Intent(ACTION_RUN_COMMAND).apply {
                setClassName(TERMUX_PACKAGE, "com.termux.app.RunCommandService")
                putExtra(EXTRA_COMMAND_PATH, path)
                putExtra(EXTRA_ARGUMENTS, args)
                putExtra(EXTRA_BACKGROUND, true)
            }
            context.startService(intent)
            true to "Sent to Termux fallback."
        } catch (e: Exception) {
            false to (e.message ?: "Termux fallback failed")
        }
    }
}
