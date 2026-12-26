package com.ultron.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * In-process event hub bridging UltronService / Router / Brain with assets/ultron.html.
 */
object Events {

    enum class UiState(val label: String) {
        IDLE("Idle"),
        LISTENING("Listening..."),
        HEARD_YOU("Heard you"),
        THINKING("Thinking"),
        SPEAKING("Speaking"),
        STOPPED("Stopped"),
        LOW_BATTERY("Paused (≤30% battery)")
    }

    enum class Mode(val label: String, val statusLine: String) {
        NORMAL("NORMAL", "Normal mode — voice and text active"),
        GAME("GAME MODE", "Game mode — quiet; emergencies only"),
        CLASS("CLASS MODE", "Class mode — text only, no speech"),
        PROFESSIONAL("PROFESSIONAL MODE", "Professional mode — formal, verified answers"),
        FRIEND("FRIEND MODE", "Friend mode — drafts replies, waits for approval")
    }

    data class PipelineStep(
        val stage: String, // Input, Route, Action, Security, Battery, Record, Detect Speech, Owner Check, Transcribe, Brain, Speak
        val detail: String,
        val status: String, // "ok" | "active" | "warn" | "error"
        val time: String = nowTime()
    )

    data class ChatMessage(
        val role: String, // "user" | "assistant" | "system"
        val text: String,
        val time: String = nowTime()
    )

    data class PendingConfirmation(
        val id: String,
        val title: String,
        val detail: String,
        val kind: String // "whatsapp" | "file_share" | "termux" | "friend_reply"
    )

    interface Listener {
        fun onState(state: UiState, detail: String) {}
        fun onMode(mode: Mode) {}
        fun onLevel(level: Float) {}
        fun onStep(step: PipelineStep) {}
        fun onChat(msg: ChatMessage) {}
        fun onAssistantStream(chunk: String, reset: Boolean) {}
        fun onPending(pending: PendingConfirmation?) {}
        fun onOpenSettingsRequest() {}
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val steps = CopyOnWriteArrayList<PipelineStep>()
    private val messages = CopyOnWriteArrayList<ChatMessage>()

    @Volatile
    var currentState: UiState = UiState.IDLE
        private set

    @Volatile
    var currentDetail: String = ""
        private set

    @Volatile
    var currentMode: Mode = Mode.NORMAL
        private set

    @Volatile
    var currentPending: PendingConfirmation? = null
        private set

    @Volatile
    var isAppInForeground: Boolean = false

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun setState(state: UiState, detail: String = "") {
        currentState = state
        currentDetail = detail
        listeners.forEach { it.onState(state, detail) }
    }

    fun setMode(mode: Mode) {
        currentMode = mode
        listeners.forEach { it.onMode(mode) }
    }

    fun emitLevel(level: Float) {
        val clamped = level.coerceIn(0f, 1f)
        listeners.forEach { it.onLevel(clamped) }
    }

    fun logStep(stage: String, detail: String, status: String = "ok") {
        val step = PipelineStep(stage, detail, status)
        steps.add(step)
        while (steps.size > 60) steps.removeAt(0)
        listeners.forEach { it.onStep(step) }
    }

    fun clearSteps() {
        steps.clear()
    }

    fun addChat(role: String, text: String) {
        val msg = ChatMessage(role, text)
        messages.add(msg)
        while (messages.size > 120) messages.removeAt(0)
        listeners.forEach { it.onChat(msg) }
    }

    fun emitAssistantStream(chunk: String, reset: Boolean = false) {
        listeners.forEach { it.onAssistantStream(chunk, reset) }
    }

    fun setPending(pending: PendingConfirmation?) {
        currentPending = pending
        listeners.forEach { it.onPending(pending) }
    }

    fun requestOpenSettings() {
        listeners.forEach { it.onOpenSettingsRequest() }
    }

    fun snapshotJson(): String {
        val obj = JSONObject()
        obj.put("state", currentState.name)
        obj.put("label", currentState.label)
        obj.put("detail", currentDetail)
        obj.put("mode", currentMode.name)
        obj.put("modeLabel", currentMode.label)
        obj.put("modeStatus", currentMode.statusLine)

        val stepsArr = JSONArray()
        steps.forEach { s ->
            stepsArr.put(
                JSONObject()
                    .put("stage", s.stage)
                    .put("detail", s.detail)
                    .put("status", s.status)
                    .put("time", s.time)
            )
        }
        obj.put("steps", stepsArr)

        val chatArr = JSONArray()
        messages.forEach { m ->
            chatArr.put(
                JSONObject()
                    .put("role", m.role)
                    .put("text", m.text)
                    .put("time", m.time)
            )
        }
        obj.put("messages", chatArr)

        currentPending?.let { p ->
            obj.put(
                "pending",
                JSONObject()
                    .put("id", p.id)
                    .put("title", p.title)
                    .put("detail", p.detail)
                    .put("kind", p.kind)
            )
        }
        return obj.toString()
    }

    private fun nowTime(): String =
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
}
