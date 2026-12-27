package com.ultron.assistant.service

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.ultron.assistant.UltronApp
import com.ultron.assistant.core.UltronLogger
import java.util.concurrent.ConcurrentHashMap

/**
 * Rule 22: Reads WhatsApp and Instagram notifications locally into SQLite.
 * Privacy rule 6: NEVER logs message bodies or sender message text!
 */
class UltronNotificationListener : NotificationListenerService() {

    companion object {
        private val SUPPORTED_PACKAGES = mapOf(
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp Business",
            "com.instagram.android" to "Instagram"
        )

        @Volatile
        var instance: UltronNotificationListener? = null
            private set

        private val replyActions = ConcurrentHashMap<String, Notification.Action>()

        fun sendReply(notificationKey: String, replyText: String): Boolean {
            val listener = instance ?: return false
            val action = replyActions[notificationKey] ?: return false
            val remoteInputs = action.remoteInputs ?: return false
            if (remoteInputs.isEmpty()) return false

            val intent = Intent()
            val bundle = Bundle()
            for (ri in remoteInputs) {
                bundle.putCharSequence(ri.resultKey, replyText)
            }
            RemoteInput.addResultsToIntent(remoteInputs, intent, bundle)
            return try {
                action.actionIntent.send(listener, 0, intent)
                UltronLogger.log("MSG", "Notification reply dispatched.")
                true
            } catch (_: Exception) {
                UltronLogger.warn("MSG", "Failed to dispatch notification reply.")
                false
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        UltronLogger.log("MSG", "Notification listener connected (WhatsApp & Instagram only).")
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val appName = SUPPORTED_PACKAGES[sbn.packageName] ?: return
        val extras = sbn.notification?.extras ?: return
        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: return
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim() ?: return

        if (sender.isEmpty() || text.isEmpty()) return
        if (text.equals("Checking for new messages", ignoreCase = true)) return

        // Cache reply action if present so rule 22 "reply" works after owner confirmation
        sbn.notification.actions?.firstOrNull { !it.remoteInputs.isNullOrEmpty() }?.let { action ->
            replyActions[sbn.key] = action
        }

        try {
            UltronApp.instance.db.saveNotification(
                appPackage = sbn.packageName,
                appName = appName,
                sender = sender,
                body = text,
                key = sbn.key
            )
            // Rule 6: Do NOT log sender message body
            UltronLogger.log("MSG", "Cached new $appName notification locally.")
        } catch (_: Exception) {
        }
    }
}
