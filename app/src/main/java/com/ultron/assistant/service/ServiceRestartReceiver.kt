package com.ultron.assistant.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.ultron.assistant.UltronApp
import com.ultron.assistant.core.UltronDatabase
import com.ultron.assistant.core.UltronLogger

class ServiceRestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val enabled = try {
            UltronApp.instance.db.getSetting(UltronDatabase.KEY_LISTENING_ENABLED, "true") == "true"
        } catch (_: Exception) {
            false
        }
        if (enabled) {
            UltronLogger.log("WATCHDOG", "Auto-restarting listening service.")
            UltronListeningService.start(context)
        }
    }
}
