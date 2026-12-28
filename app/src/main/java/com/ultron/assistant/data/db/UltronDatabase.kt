package com.ultron.assistant.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ConversationEntity::class,
        MemoryEntity::class,
        VoiceProfileEntity::class,
        NotificationEntity::class,
        DataSentEntity::class,
        TaskEntity::class,
        DeviceSettingEntity::class,
        ReminderEntity::class,
        TraceEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class UltronDatabase : RoomDatabase() {
    abstract fun dao(): UltronDao

    suspend fun wipeAllTables() {
        val d = dao()
        d.clearConversations()
        d.clearMemories()
        d.clearVoiceProfile()
        d.clearNotifications()
        d.clearDataSentLogs()
        d.clearTasks()
        d.clearSettings()
        d.clearReminders()
        d.clearTraceLogs()
    }

    companion object {
        @Volatile
        private var INSTANCE: UltronDatabase? = null

        fun getInstance(context: Context): UltronDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    UltronDatabase::class.java,
                    "ultron_local.db"
                ).fallbackToDestructiveMigration().build().also { INSTANCE = it }
            }
        }
    }
}
