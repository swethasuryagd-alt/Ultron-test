package com.ultron.assistant

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != ACTION_WATCHDOG && action != ACTION_RESTART_SERVICE) return

        val prefs = UltronPrefs(context)
        if (!prefs.listeningEnabled) return

        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) return

        if (action == ACTION_RESTART_SERVICE || !UltronService.isLoopAlive) {
            UltronService.start(context)
            PipelineTraceBus.log(
                TraceCategory.BATTERY,
                "Watchdog restarted UltronService",
                prefs.currentMode
            )
        }
        UltronService.scheduleWatchdog(context)
    }

    companion object {
        const val ACTION_WATCHDOG = "com.ultron.assistant.action.watchdog"
        const val ACTION_RESTART_SERVICE = "com.ultron.assistant.action.restart_service"
    }
}
