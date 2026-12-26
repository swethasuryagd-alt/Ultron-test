package com.ultron.assistant

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Tracks recent notifications (caller/message info) locally for context.
 */
class NotifListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        connected = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName == packageName) return
        val extras = sbn.notification.extras ?: return
        val title = extras.getString(Notification.EXTRA_TITLE).orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        synchronized(recent) {
            recent.add(0, "${sbn.packageName}: $title — $text")
            while (recent.size > 20) recent.removeAt(recent.size - 1)
        }
    }

    companion object {
        @Volatile
        var connected: Boolean = false
            private set

        private val recent = mutableListOf<String>()

        fun getRecent(limit: Int = 5): List<String> = synchronized(recent) {
            recent.take(limit)
        }
    }
}
