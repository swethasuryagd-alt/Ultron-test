package com.ultron.assistant.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface UltronDao {
    // Conversations
    @Insert
    suspend fun insertConversation(item: ConversationEntity): Long

    @Query("SELECT * FROM conversations ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecentConversations(limit: Int = 100): List<ConversationEntity>

    @Query("DELETE FROM conversations")
    suspend fun clearConversations()

    // Memory
    @Insert
    suspend fun insertMemory(item: MemoryEntity): Long

    @Query("SELECT * FROM memories ORDER BY createdAt DESC")
    suspend fun getAllMemories(): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE keyLabel LIKE '%' || :query || '%' OR content LIKE '%' || :query || '%' ORDER BY createdAt DESC")
    suspend fun searchMemories(query: String): List<MemoryEntity>

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun deleteMemory(id: Long)

    @Query("DELETE FROM memories")
    suspend fun clearMemories()

    // Voice profile
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveVoiceProfile(profile: VoiceProfileEntity)

    @Query("SELECT * FROM voice_profiles WHERE id = 1 LIMIT 1")
    suspend fun getVoiceProfile(): VoiceProfileEntity?

    @Query("DELETE FROM voice_profiles")
    suspend fun clearVoiceProfile()

    // Notifications
    @Insert
    suspend fun insertNotification(item: NotificationEntity): Long

    @Query("SELECT * FROM notifications ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getNotifications(limit: Int = 100): List<NotificationEntity>

    @Query("SELECT COUNT(*) FROM notifications WHERE unread = 1")
    suspend fun getUnreadNotificationCount(): Int

    @Query("UPDATE notifications SET unread = 0 WHERE id = :id")
    suspend fun markNotificationRead(id: Long)

    @Query("UPDATE notifications SET unread = 0")
    suspend fun markAllNotificationsRead()

    @Query("DELETE FROM notifications")
    suspend fun clearNotifications()

    // Data sent logs
    @Insert
    suspend fun insertDataSent(item: DataSentEntity): Long

    @Query("SELECT * FROM data_sent_logs ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getDataSentLogs(limit: Int = 200): List<DataSentEntity>

    @Query("DELETE FROM data_sent_logs")
    suspend fun clearDataSentLogs()

    // Tasks
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTask(task: TaskEntity)

    @Query("SELECT * FROM tasks ORDER BY createdAt DESC LIMIT :limit")
    suspend fun getTasks(limit: Int = 100): List<TaskEntity>

    @Query("UPDATE tasks SET status = :status, resultSummary = :result, finishedAt = :finishedAt WHERE taskId = :taskId")
    suspend fun updateTaskStatus(taskId: String, status: String, result: String, finishedAt: Long?)

    @Query("DELETE FROM tasks")
    suspend fun clearTasks()

    // Device settings
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putSetting(item: DeviceSettingEntity)

    @Query("SELECT settingValue FROM device_settings WHERE settingKey = :key LIMIT 1")
    suspend fun getSetting(key: String): String?

    @Query("SELECT * FROM device_settings")
    suspend fun getAllSettings(): List<DeviceSettingEntity>

    @Query("DELETE FROM device_settings")
    suspend fun clearSettings()

    // Reminders
    @Insert
    suspend fun insertReminder(item: ReminderEntity): Long

    @Query("SELECT * FROM reminders WHERE completed = 0 ORDER BY triggerAt ASC")
    suspend fun getActiveReminders(): List<ReminderEntity>

    @Query("SELECT * FROM reminders ORDER BY triggerAt DESC LIMIT 50")
    suspend fun getAllReminders(): List<ReminderEntity>

    @Query("UPDATE reminders SET completed = 1 WHERE id = :id")
    suspend fun completeReminder(id: Long)

    @Query("DELETE FROM reminders")
    suspend fun clearReminders()

    // Trace logs
    @Insert
    suspend fun insertTrace(item: TraceEntity): Long

    @Query("SELECT * FROM trace_logs ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getTraceLogs(limit: Int = 250): List<TraceEntity>

    @Query("DELETE FROM trace_logs")
    suspend fun clearTraceLogs()
}
