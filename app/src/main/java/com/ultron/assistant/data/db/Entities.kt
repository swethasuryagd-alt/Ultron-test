package com.ultron.assistant.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val role: String, // "user", "assistant", "system"
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val linksJson: String = "[]",
    val photoPath: String? = null,
    val mode: String = "NORMAL"
)

@Entity(tableName = "memories")
data class MemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val keyLabel: String,
    val content: String,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "voice_profiles")
data class VoiceProfileEntity(
    @PrimaryKey val id: Int = 1,
    val phrase: String,
    val sampleCount: Int,
    val featureVectorCsv: String,
    val varianceVectorCsv: String,
    val threshold: Float,
    val enrolledAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "notifications")
data class NotificationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val notifKey: String,
    val packageName: String,
    val appLabel: String,
    val sender: String,
    val preview: String,
    val timestamp: Long,
    val unread: Boolean = true,
    val canReply: Boolean = false
)

@Entity(tableName = "data_sent_logs")
data class DataSentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long = System.currentTimeMillis(),
    val summary: String,
    val model: String,
    val status: String
)

@Entity(tableName = "tasks")
data class TaskEntity(
    @PrimaryKey val taskId: String,
    val command: String,
    val category: String,
    val status: String, // "RUNNING", "DONE", "CANCELLED", "FAILED"
    val resultSummary: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val finishedAt: Long? = null
)

@Entity(tableName = "device_settings")
data class DeviceSettingEntity(
    @PrimaryKey val settingKey: String,
    val settingValue: String
)

@Entity(tableName = "reminders")
data class ReminderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val text: String,
    val triggerAt: Long,
    val completed: Boolean = false
)

@Entity(tableName = "trace_logs")
data class TraceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long = System.currentTimeMillis(),
    val category: String, // Input, Route, Action, Security, Battery, Gemini, Phone, Task, Latency
    val detail: String,
    val model: String = "",
    val httpStatus: Int? = null,
    val errorText: String = "",
    val durationMs: Long? = null,
    val retryCount: Int = 0
)
