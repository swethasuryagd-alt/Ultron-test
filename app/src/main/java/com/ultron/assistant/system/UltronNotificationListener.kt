package com.ultron.assistant.system

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.ultron.assistant.UltronApp
import com.ultron.assistant.data.db.NotificationEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Reads metadata for WhatsApp, Instagram, SMS, and Gmail notifications.
 * Stores metadata locally in Room; NEVER reads aloud automatically and NEVER logs bodies to Trace.
 * Holds RemoteInput reply actions in memory ONLY so replies can be sent strictly after owner "yes".
 */
class UltronNotificationListener : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    data class ReplyActionHandle(
        val pendingIntent: PendingIntent,
        val remoteInput: RemoteInput,
        val sender: String,
        val appLabel: String
    )

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return
        val appLabel = SUPPORTED_PACKAGES[pkg] ?: return
        val extras = sbn.notification.extras ?: return
        val sender = (extras.getCharSequence(Notification.EXTRA_TITLE) ?: appLabel).toString().trim()
        val preview = (extras.getCharSequence(Notification.EXTRA_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: "").toString().trim()
        if (preview.isEmpty() && sender.isEmpty()) return

        val key = sbn.key
        val replyHandle = extractReplyAction(sbn.notification, sender, appLabel)
        if (replyHandle != null) {
            replyActions[key] = replyHandle
        }

        val app = UltronApp.instance
        scope.launch {
            app.database.dao().insertNotification(
                NotificationEntity(
                    notifKey = key,
                    packageName = pkg,
                    appLabel = appLabel,
                    sender = sender.take(80),
                    preview = preview.take(240),
                    timestamp = sbn.postTime,
                    unread = true,
                    canReply = replyHandle != null
                )
            )
            // Trace records ONLY metadata count/app — NEVER message body!
            app.traceLogger.log("Action", "Notification stored from $appLabel")
            app.notifyDataChanged("notifications")
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn?.key?.let { replyActions.remove(it) }
    }

    private fun extractReplyAction(
        notification: Notification,
        sender: String,
        appLabel: String
    ): ReplyActionHandle? {
        val actions = notification.actions ?: return null
        for (action in actions) {
            val inputs = action.remoteInputs ?: continue
            val textInput = inputs.firstOrNull { it.allowFreeFormInput } ?: continue
            if (action.actionIntent != null) {
                return ReplyActionHandle(action.actionIntent, textInput, sender, appLabel)
            }
        }
        return null
    }

    companion object {
        private val SUPPORTED_PACKAGES = mapOf(
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp Business",
            "com.instagram.android" to "Instagram",
            "com.google.android.gm" to "Gmail",
            "com.google.android.apps.messaging" to "SMS",
            "com.android.mms" to "SMS",
            "com.samsung.android.messaging" to "SMS"
        )

        val replyActions = ConcurrentHashMap<String, ReplyActionHandle>()

        fun isPermissionGranted(context: Context): Boolean {
            return NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)
        }

        fun sendConfirmedReply(context: Context, notifKey: String, replyText: String): Pair<Boolean, String> {
            val handle = replyActions[notifKey]
                ?: return false to "No active reply action found for that notification."
            return try {
                val intent = Intent()
                val bundle = Bundle().apply {
                    putCharSequence(handle.remoteInput.resultKey, replyText)
                }
                RemoteInput.addResultsToIntent(arrayOf(handle.remoteInput), intent, bundle)
                handle.pendingIntent.send(context, 0, intent)
                true to "Reply sent to ${handle.sender} on ${handle.appLabel}."
            } catch (e: Exception) {
                false to "Could not send reply: ${e.message}"
            }
        }
    }
}
