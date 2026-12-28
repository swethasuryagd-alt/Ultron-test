package com.ultron.assistant.system

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.ultron.assistant.MainActivity
import com.ultron.assistant.R
import com.ultron.assistant.UltronApp

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val text = intent.getStringExtra("reminder_text") ?: "Scheduled reminder"
        val id = intent.getIntExtra("reminder_id", 1001)

        val openIntent = Intent(context, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            context,
            id,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notif = NotificationCompat.Builder(context, UltronApp.CHANNEL_REMINDERS)
            .setSmallIcon(R.drawable.ic_ultron_logo)
            .setContentTitle("Ultron Reminder")
            .setContentText(text)
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(id, notif)
        } catch (_: SecurityException) {
        }

        try {
            UltronApp.instance.voiceSpeaker.speak("Surya, reminder: $text", tag = "reminder")
        } catch (_: Exception) {
        }
    }
}
