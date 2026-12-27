package com.ultron.assistant

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.ultron.assistant.core.UltronDatabase
import com.ultron.assistant.core.UltronLogger

class UltronApp : Application() {

    lateinit var db: UltronDatabase
        private set

    companion object {
        const val CHANNEL_LISTENING = "ultron_listening_channel"
        lateinit var instance: UltronApp
            private set
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        db = UltronDatabase(this)
        createNotificationChannels()
        UltronLogger.log("APP", "Ultron initialized locally. No cloud sync or analytics enabled.")
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_LISTENING,
                getString(R.string.notification_channel_listening),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }
}
