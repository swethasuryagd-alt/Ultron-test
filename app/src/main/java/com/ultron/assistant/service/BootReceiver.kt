package com.ultron.assistant.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.ultron.assistant.UltronApp
import com.ultron.assistant.core.UltronDatabase
import com.ultron.assistant.core.UltronLogger

/**
 * Restarts the foreground listening service after device reboot or app update (rule 33).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val enabled = try {
                UltronApp.instance.db.getSetting(UltronDatabase.KEY_LISTENING_ENABLED, "true") == "true"
            } catch (_: Exception) {
                true
            }
            if (enabled) {
                UltronLogger.log("BOOT", "Restarting listening service after $action")
                UltronListeningService.start(context)
            }
        }
    }
}
