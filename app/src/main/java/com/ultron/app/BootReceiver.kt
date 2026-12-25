package com.ultron.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            if (UltronService.isAutoStartOnBoot(context) && UltronService.isBackgroundListeningEnabled(context)) {
                UltronService.start(context, UltronService.ACTION_START)
            }
        }
    }
}
