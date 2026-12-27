package com.ultron.assistant.control

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.ultron.assistant.core.UltronDatabase
import com.ultron.assistant.core.UltronLogger
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method

data class ShellResult(
    val ok: Boolean,
    val output: String,
    val backend: String,
    val exitCode: Int
)

/**
 * Rule 16: Uses Shizuku for shell commands when it is running.
 * Falls back to Termux RUN_COMMAND ONLY when Shizuku is not running.
 * Rule 17: Supports 3 ADB slots (Phone 1 in hand, Phone 2, Phone 3).
 */
class ShellExecutor(
    private val context: Context,
    private val db: UltronDatabase
) {

    companion object {
        private const val SHIZUKU_REQ_CODE = 1044
        private const val TERMUX_PKG = "com.termux"
        private const val TERMUX_SERVICE = "com.termux.app.RunCommandService"
        private const val TERMUX_ACTION = "com.termux.RUN_COMMAND"
    }

    fun isShizukuRunning(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun hasShizukuPermission(): Boolean {
        return try {
            isShizukuRunning() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun requestShizukuPermission() {
        try {
            if (isShizukuRunning() && !hasShizukuPermission()) {
                Shizuku.requestPermission(SHIZUKU_REQ_CODE)
            }
        } catch (e: Throwable) {
            UltronLogger.warn("SHELL", "Could not request Shizuku permission: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Executes a shell command targeting a specific phone slot (1, 2, or 3).
     * Never broadcasts across devices; uses ONLY that slot's configured ID (rule 17).
     */
    fun execOnSlot(slot: Int, command: String, redactInLog: Boolean = false): ShellResult {
        val deviceId = db.getAdbSlot(slot)
        val loggedCmd = if (redactInLog) "[REDACTED_SECURE_COMMAND]" else command

        if (slot > 1 && deviceId.isEmpty()) {
            return ShellResult(
                ok = false,
                output = "Phone $slot has no device ID configured in Settings.",
                backend = "none",
                exitCode = -1
            )
        }

        val fullCommand = if (slot == 1 && (deviceId.isEmpty() || deviceId.equals("local", ignoreCase = true))) {
            command
        } else {
            // Quote safely for adb -s <id> shell
            val escaped = command.replace("'", "'\\''")
            "adb -s $deviceId shell '$escaped'"
        }

        if (isShizukuRunning()) {
            if (!hasShizukuPermission()) {
                return ShellResult(
                    ok = false,
                    output = "Shizuku is running but permission is not granted yet.",
                    backend = "shizuku",
                    exitCode = -1
                )
            }
            UltronLogger.log("SHELL", "Shizuku [Phone $slot]: $loggedCmd")
            return execViaShizuku(fullCommand)
        }

        // Fall back to Termux RUN_COMMAND ONLY when Shizuku is NOT running (rule 16)
        UltronLogger.log("SHELL", "Termux fallback [Phone $slot]: $loggedCmd")
        return execViaTermux(fullCommand)
    }

    /**
     * Checks connection status for each of the 3 ADB slots (rule 17).
     */
    fun checkSlotStatus(slot: Int): Boolean {
        val id = db.getAdbSlot(slot)
        if (slot == 1 && (id.isEmpty() || id.equals("local", ignoreCase = true))) {
            return isShizukuRunning() && hasShizukuPermission()
        }
        if (id.isEmpty()) return false
        if (!isShizukuRunning() || !hasShizukuPermission()) return false
        val res = execViaShizuku("adb -s $id get-state")
        return res.ok && res.output.trim().equals("device", ignoreCase = true)
    }

    private fun execViaShizuku(command: String): ShellResult {
        return try {
            // Shizuku.newProcess is package/private in some versions, so invoke reflectively cleanly
            val newProcessMethod: Method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }

            val process = newProcessMethod.invoke(
                null,
                arrayOf("sh", "-c", command),
                null,
                null
            ) as Process

            val stdout = BufferedReader(InputStreamReader(process.inputStream)).use { it.readText() }
            val stderr = BufferedReader(InputStreamReader(process.errorStream)).use { it.readText() }
            val exitCode = process.waitFor()
            val combined = (stdout + if (stderr.isNotBlank()) "\n$stderr" else "").trim()
            ShellResult(exitCode == 0, combined, "shizuku", exitCode)
        } catch (e: Throwable) {
            UltronLogger.error("SHELL", "Shizuku exec failed: ${e.javaClass.simpleName}")
            ShellResult(false, e.message ?: "Shizuku error", "shizuku", -1)
        }
    }

    private fun execViaTermux(command: String): ShellResult {
        return try {
            val intent = Intent(TERMUX_ACTION).apply {
                setClassName(TERMUX_PKG, TERMUX_SERVICE)
                putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/sh")
                putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-c", command))
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            }
            context.startService(intent)
            ShellResult(true, "Dispatched to Termux", "termux", 0)
        } catch (e: Throwable) {
            UltronLogger.warn("SHELL", "Termux fallback unavailable: ${e.javaClass.simpleName}")
            ShellResult(
                ok = false,
                output = "Neither Shizuku nor Termux RUN_COMMAND is available.",
                backend = "none",
                exitCode = -1
            )
        }
    }
}
