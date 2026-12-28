package com.ultron.assistant.core

import com.ultron.assistant.data.db.TaskEntity
import com.ultron.assistant.data.db.UltronDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs every command as an independent coroutine task so long tasks (like web search)
 * continue while new commands execute concurrently.
 */
class TaskManager(
    private val db: UltronDatabase,
    private val trace: TraceLogger,
    private val onTasksChanged: () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()

    fun submit(
        command: String,
        category: String,
        block: suspend (taskId: String) -> String
    ): String {
        val taskId = UUID.randomUUID().toString().take(8)
        val preview = if (command.length > 80) command.take(77) + "..." else command
        val entity = TaskEntity(
            taskId = taskId,
            command = preview,
            category = category,
            status = "RUNNING",
            createdAt = System.currentTimeMillis()
        )
        val job = scope.launch {
            db.dao().upsertTask(entity)
            trace.log("Task", "Started [$category] id=$taskId")
            onTasksChanged()
            try {
                val result = block(taskId)
                db.dao().updateTaskStatus(taskId, "DONE", result.take(180), System.currentTimeMillis())
                trace.log("Task", "Completed id=$taskId")
            } catch (_: CancellationException) {
                db.dao().updateTaskStatus(taskId, "CANCELLED", "Cancelled by owner", System.currentTimeMillis())
                trace.log("Task", "Cancelled id=$taskId")
            } catch (e: Exception) {
                val msg = e.message?.take(120) ?: "Task error"
                db.dao().updateTaskStatus(taskId, "FAILED", msg, System.currentTimeMillis())
                trace.log("Task", "Failed id=$taskId", errorText = msg)
            } finally {
                activeJobs.remove(taskId)
                onTasksChanged()
            }
        }
        activeJobs[taskId] = job
        return taskId
    }

    fun cancel(taskId: String): Boolean {
        val job = activeJobs[taskId] ?: return false
        job.cancel()
        return true
    }

    fun cancelAll() {
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
    }

    fun activeCount(): Int = activeJobs.size
}
