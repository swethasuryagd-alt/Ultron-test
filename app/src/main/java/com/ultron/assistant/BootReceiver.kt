package com.ultron.assistant

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * Keeps UltronService alive across:
 *  - Device reboot (BOOT_COMPLETED / LOCKED_BOOT_COMPLETED)
 *  - App update (MY_PACKAGE_REPLACED)
 *  - Task removal restart (ACTION_RESTART_SERVICE)
 *  - 15-minute AlarmManager watchdog (ACTION_WATCHDOG)
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val hasMic = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasMic) return

        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Prefs.setListeningStoppedByUser(context, false)
                scheduleWatchdog(context)
                startUltronService(context, "boot")
            }

            ACTION_RESTART_SERVICE -> {
                if (!Prefs.isListeningStoppedByUser(context) && !UltronService.isBatteryTooLow(context)) {
                    scheduleWatchdog(context)
                    startUltronService(context, "task_removed_restart")
                }
            }

            ACTION_WATCHDOG -> {
                scheduleWatchdog(context)
                if (Prefs.isListeningStoppedByUser(context)) return
                if (UltronService.isBatteryTooLow(context)) return
                if (!UltronService.isListeningThreadAlive()) {
                    startUltronService(context, "watchdog")
                }
            }
        }
    }

    companion object {
        const val ACTION_WATCHDOG = "com.ultron.assistant.ACTION_WATCHDOG"
        const val ACTION_RESTART_SERVICE = "com.ultron.assistant.ACTION_RESTART_SERVICE"
        private const val WATCHDOG_INTERVAL_MS = 15L * 60L * 1000L // 15 minutes
        private const val WATCHDOG_REQ_CODE = 4015
        private const val RESTART_REQ_CODE = 4016

        fun scheduleWatchdog(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, BootReceiver::class.java).apply {
                action = ACTION_WATCHDOG
            }
            val pi = PendingIntent.getBroadcast(
                context,
                WATCHDOG_REQ_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val triggerAt = SystemClock.elapsedRealtime() + WATCHDOG_INTERVAL_MS
            try {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } catch (_: Exception) {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }

        fun scheduleRestart(context: Context, delayMs: Long = 1500L) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, BootReceiver::class.java).apply {
                action = ACTION_RESTART_SERVICE
            }
            val pi = PendingIntent.getBroadcast(
                context,
                RESTART_REQ_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val triggerAt = SystemClock.elapsedRealtime() + delayMs
            try {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } catch (_: Exception) {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }

        fun startUltronService(context: Context, reason: String) {
            val svc = Intent(context, UltronService::class.java).apply {
                action = UltronService.ACTION_START
                putExtra("reason", reason)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svc)
                } else {
                    context.startService(svc)
                }
            } catch (_: Exception) {
            }
        }
    }
}
