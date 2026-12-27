package com.ultron.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

enum class TraceCategory(val label: String) {
    INPUT("Input"),
    ROUTE("Route"),
    ACTION("Action"),
    SECURITY("Security"),
    BATTERY("Battery")
}

data class TraceEvent(
    val timestamp: String,
    val category: TraceCategory,
    val message: String,
    val mode: String,
    val model: String = "",
    val httpCode: Int = 0,
    val durationMs: Long = 0L,
    val phoneId: String = "",
    val currentLevel: String = "",
    val newLevel: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("timestamp", timestamp)
        .put("category", category.label)
        .put("message", message)
        .put("mode", mode)
        .put("model", model)
        .put("httpCode", httpCode)
        .put("durationMs", durationMs)
        .put("phoneId", phoneId)
        .put("currentLevel", currentLevel)
        .put("newLevel", newLevel)
}

object PipelineTraceBus {
    private const val MAX_EVENTS = 120
    private val events = CopyOnWriteArrayList<TraceEvent>()
    private val listeners = CopyOnWriteArrayList<(TraceEvent) -> Unit>()
    private val chatListeners = CopyOnWriteArrayList<(role: String, text: String, mode: String, ts: Long) -> Unit>()
    private val stateListeners = CopyOnWriteArrayList<(state: String, status: String, amplitude: Float) -> Unit>()
    private val timeFormat = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }

    fun addTraceListener(listener: (TraceEvent) -> Unit) {
        listeners.add(listener)
    }

    fun removeTraceListener(listener: (TraceEvent) -> Unit) {
        listeners.remove(listener)
    }

    fun addChatListener(listener: (role: String, text: String, mode: String, ts: Long) -> Unit) {
        chatListeners.add(listener)
    }

    fun removeChatListener(listener: (role: String, text: String, mode: String, ts: Long) -> Unit) {
        chatListeners.remove(listener)
    }

    fun addStateListener(listener: (state: String, status: String, amplitude: Float) -> Unit) {
        stateListeners.add(listener)
    }

    fun removeStateListener(listener: (state: String, status: String, amplitude: Float) -> Unit) {
        stateListeners.remove(listener)
    }

    fun log(
        category: TraceCategory,
        message: String,
        mode: UltronMode,
        model: String = "",
        httpCode: Int = 0,
        durationMs: Long = 0L,
        phoneId: String = "",
        currentLevel: String = "",
        newLevel: String = ""
    ): TraceEvent {
        val ts = timeFormat.get()?.format(Date()) ?: ""
        val event = TraceEvent(
            timestamp = ts,
            category = category,
            message = message,
            mode = mode.id,
            model = model,
            httpCode = httpCode,
            durationMs = durationMs,
            phoneId = phoneId,
            currentLevel = currentLevel,
            newLevel = newLevel
        )
        events.add(event)
        while (events.size > MAX_EVENTS) {
            events.removeAt(0)
        }
        listeners.forEach { it(event) }
        return event
    }

    fun emitChat(role: String, text: String, mode: UltronMode) {
        val ts = System.currentTimeMillis()
        chatListeners.forEach { it(role, text, mode.id, ts) }
    }

    fun emitState(state: String, status: String, amplitude: Float = 0f) {
        stateListeners.forEach { it(state, status, amplitude) }
    }

    fun snapshotJson(): JSONArray {
        val arr = JSONArray()
        events.forEach { arr.put(it.toJson()) }
        return arr
    }

    fun clear() {
        events.clear()
    }
}
