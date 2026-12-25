package com.ultron.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class NotifListener : NotificationListenerService() {

    data class PendingDraft(
        val id: String = UUID.randomUUID().toString(),
        val notifKey: String,
        val appName: String,
        val packageName: String,
        val sender: String,
        val incomingText: String,
        var draftText: String,
        val timestamp: Long = System.currentTimeMillis()
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("notifKey", notifKey)
            put("appName", appName)
            put("packageName", packageName)
            put("sender", sender)
            put("incomingText", incomingText)
            put("draftText", draftText)
            put("timestamp", timestamp)
        }
    }

    private data class ReplyAction(
        val pendingIntent: PendingIntent,
        val remoteInput: RemoteInput
    )

    companion object {
        private const val DRAFT_CHANNEL_ID = "ultron_friend_drafts"
        private const val DRAFT_NOTIF_BASE = 2200

        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        var instance: NotifListener? = null
            private set

        private val pendingDrafts = LinkedHashMap<String, PendingDraft>()
        private val replyActions = ConcurrentHashMap<String, ReplyAction>()

        private val SUPPORTED_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.instagram.android",
            "org.telegram.messenger",
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.android.mms",
            "com.discord",
            "com.facebook.orca",
            "com.snapchat.android"
        )

        @Synchronized
        fun addDraft(draft: PendingDraft) {
            if (pendingDrafts.size >= 10) {
                val firstKey = pendingDrafts.keys.firstOrNull()
                if (firstKey != null) {
                    pendingDrafts.remove(firstKey)
                    replyActions.remove(firstKey)
                }
            }
            pendingDrafts[draft.id] = draft
            UltronService.emit("draft", draft.toJson())
        }

        @Synchronized
        fun getDraft(id: String?): PendingDraft? {
            if (id.isNullOrBlank()) return pendingDrafts.values.lastOrNull()
            return pendingDrafts[id]
        }

        @Synchronized
        fun getDraftsJson(): JSONArray {
            val arr = JSONArray()
            pendingDrafts.values.forEach { arr.put(it.toJson()) }
            return arr
        }

        @Synchronized
        private fun removeDraft(id: String): PendingDraft? {
            val removed = pendingDrafts.remove(id)
            if (removed != null) {
                UltronService.emit("draft_removed", JSONObject().put("id", id))
            }
            return removed
        }

        fun sendApprovedDraft(context: Context, draftId: String?, overrideText: String? = null): String {
            val draft = getDraft(draftId)
                ?: return "No pending Friend reply draft found."
            val textToSend = overrideText?.trim()?.takeIf { it.isNotEmpty() } ?: draft.draftText.trim()
            if (textToSend.isEmpty()) {
                return "Reply text is empty; nothing sent."
            }
            val replyTarget = replyActions[draft.id]
                ?: return "Reply action expired for ${draft.sender}. Open ${draft.appName} to reply manually."

            return try {
                val intent = Intent()
                val bundle = Bundle()
                bundle.putCharSequence(replyTarget.remoteInput.resultKey, textToSend)
                RemoteInput.addResultsToIntent(arrayOf(replyTarget.remoteInput), intent, bundle)
                replyTarget.pendingIntent.send(context, 0, intent)
                replyActions.remove(draft.id)
                removeDraft(draft.id)
                "Approved reply sent to ${draft.sender} on ${draft.appName}: \"$textToSend\""
            } catch (e: Exception) {
                "Failed to send reply to ${draft.sender}: ${e.message ?: e.javaClass.simpleName}"
            }
        }

        fun dismissDraft(draftId: String?): String {
            val draft = getDraft(draftId)
                ?: return "No pending draft to dismiss."
            replyActions.remove(draft.id)
            removeDraft(draft.id)
            return "Dismissed draft for ${draft.sender}."
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val seenHashes = LinkedHashSet<Int>()

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        instance = this
        createDraftChannel()
        UltronService.emit("notif_listener", JSONObject().put("enabled", true))
    }

    override fun onListenerDisconnected() {
        isConnected = false
        instance = null
        UltronService.emit("notif_listener", JSONObject().put("enabled", false))
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return

        val mode = UltronService.getMode(this)
        if (mode != UltronService.MODE_FRIEND && mode != UltronService.MODE_GAME) return

        val extras = sbn.notification.extras ?: return
        val isCall = sbn.notification.category == Notification.CATEGORY_CALL
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

        if (title.isBlank() || text.isBlank()) return

        val hash = "$pkg|$title|$text".hashCode()
        synchronized(seenHashes) {
            if (!seenHashes.add(hash)) return
            if (seenHashes.size > 100) {
                val iter = seenHashes.iterator()
                if (iter.hasNext()) {
                    iter.next()
                    iter.remove()
                }
            }
        }

        val appName = resolveAppName(pkg)

        if (mode == UltronService.MODE_GAME) {
            val label = if (isCall) "Incoming call" else "Message"
            UltronService.addChatMessage(
                this,
                "system",
                "GAME HUD • $label ($appName) from $title: $text",
                UltronService.MODE_GAME
            )
            return
        }

        val replyAction = findReplyAction(sbn.notification)
        if (replyAction == null && !SUPPORTED_PACKAGES.contains(pkg)) return

        executor.execute {
            val draftResp = Brain.draftFriendReply(this, appName, title, text)
            val suggested = if (draftResp.ok && draftResp.text.isNotBlank()) {
                draftResp.text.trim()
            } else {
                "Hey $title, I saw your message — will get back to you soon!"
            }

            val draft = PendingDraft(
                notifKey = sbn.key,
                appName = appName,
                packageName = pkg,
                sender = title,
                incomingText = text,
                draftText = suggested
            )
            if (replyAction != null) {
                replyActions[draft.id] = replyAction
            }
            addDraft(draft)

            val note = "Friend Mode • $appName from $title: \"$text\"\nDraft reply ready for approval: \"$suggested\""
            UltronService.addChatMessage(this, "ultron", note, UltronService.MODE_FRIEND)
            postApprovalNotification(draft)
            UltronService.instance?.speak("New message from $title on $appName. Draft ready for your approval.")
        }
    }

    private fun findReplyAction(notif: Notification): ReplyAction? {
        val actions = notif.actions ?: return null
        for (a in actions) {
            val inputs = a.remoteInputs ?: continue
            val pi = a.actionIntent ?: continue
            val firstInput = inputs.firstOrNull() ?: continue
            return ReplyAction(pi, firstInput)
        }
        return null
    }

    private fun resolveAppName(pkg: String): String {
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            pkg.substringAfterLast('.')
        }
    }

    private fun createDraftChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                DRAFT_CHANNEL_ID,
                getString(R.string.notif_draft_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = getString(R.string.notif_draft_channel_desc)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun postApprovalNotification(draft: PendingDraft) {
        try {
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            }
            val openPi = PendingIntent.getActivity(
                this,
                draft.id.hashCode(),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, DRAFT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_mic_notif)
                .setContentTitle("Approve reply to ${draft.sender} (${draft.appName})")
                .setContentText("Draft: ${draft.draftText}")
                .setStyle(NotificationCompat.BigTextStyle().bigText("From ${draft.sender}: ${draft.incomingText}\n\nDraft: ${draft.draftText}"))
                .setAutoCancel(true)
                .setContentIntent(openPi)
                .build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(DRAFT_NOTIF_BASE + (draft.id.hashCode() and 0x7FF), notif)
        } catch (_: Exception) {
        }
    }
}
