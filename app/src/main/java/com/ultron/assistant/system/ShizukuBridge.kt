package com.ultron.assistant.system

import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method

/**
 * Safe, allow-listed Shizuku runner.
 * NEVER accepts arbitrary shell strings from JavaScript.
 *
 * Uses reflection only for Shizuku.newProcess (private/hidden in some Shizuku API releases)
 * with graceful error reporting if unavailable.
 */
object ShizukuBridge {
    private val PACKAGE_REGEX = Regex("^[a-zA-Z0-9._]{3,120}$")

    fun isAvailable(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun hasPermission(): Boolean = try {
        isAvailable() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun requestPermission(requestCode: Int = 9001): Boolean {
        return try {
            if (!isAvailable()) return false
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                Shizuku.requestPermission(requestCode)
            } else {
                Shizuku.requestPermission(requestCode)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun statusSummary(): String = when {
        !isAvailable() -> "Not running (start Shizuku via Wireless Debugging)"
        !hasPermission() -> "Running (permission not granted to Ultron)"
        else -> "Active and authorized"
    }

    fun sendKeyEvent(keyCode: Int): Pair<Boolean, String> {
        // Strict allow-list: ONLY KEYCODE_SLEEP (223) and KEYCODE_WAKEUP (224).
        if (keyCode != 223 && keyCode != 224) {
            return false to "Key event blocked by safety policy."
        }
        return execAllowListed(arrayOf("input", "keyevent", keyCode.toString()))
    }

    fun forceStopPackage(packageName: String): Pair<Boolean, String> {
        if (!PACKAGE_REGEX.matches(packageName)) {
            return false to "Invalid package name."
        }
        return execAllowListed(arrayOf("am", "force-stop", packageName))
    }

    fun pingTest(): Pair<Boolean, String> {
        return execAllowListed(arrayOf("echo", "ultron_ok"))
    }

    private fun execAllowListed(cmd: Array<String>): Pair<Boolean, String> {
        if (!hasPermission()) return false to "Shizuku not active or not permitted."
        return try {
            val method: Method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            val process = method.invoke(null, cmd, null, null) as Process
            val out = BufferedReader(InputStreamReader(process.inputStream)).readText().trim()
            val err = BufferedReader(InputStreamReader(process.errorStream)).readText().trim()
            val exit = process.waitFor()
            if (exit == 0) {
                true to out.ifEmpty { "OK" }
            } else {
                false to err.ifEmpty { "Exit $exit" }
            }
        } catch (e: Throwable) {
            false to (e.message ?: "Shizuku execution failed")
        }
    }
}
