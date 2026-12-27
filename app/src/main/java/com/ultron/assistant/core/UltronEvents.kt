package com.ultron.assistant.core

import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Lightweight in-process event bus connecting background services to the WebView UI.
 */
object UltronEvents {
    private val listeners = CopyOnWriteArrayList<(String, JSONObject) -> Unit>()

    fun addListener(listener: (String, JSONObject) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (String, JSONObject) -> Unit) {
        listeners.remove(listener)
    }

    fun emit(event: String, payload: JSONObject = JSONObject()) {
        for (l in listeners) {
            try {
                l(event, payload)
            } catch (_: Exception) {
            }
        }
    }

    fun emitState(state: String, detail: String = "") {
        emit("state", JSONObject().apply {
            put("state", state)
            put("detail", detail)
        })
    }

    fun emitChat(role: String, text: String, photoBase64: String? = null, photoPath: String? = null) {
        emit("chat", JSONObject().apply {
            put("role", role)
            put("text", text)
            put("timestamp", System.currentTimeMillis())
            if (!photoBase64.isNullOrEmpty()) put("photoBase64", photoBase64)
            if (!photoPath.isNullOrEmpty()) put("photoPath", photoPath)
        })
    }

    fun emitConfirmation(prompt: String, kind: String) {
        emit("confirmation", JSONObject().apply {
            put("prompt", prompt)
            put("kind", kind)
        })
    }

    fun emitEnrolProgress(done: Int, total: Int, status: String) {
        emit("enrol", JSONObject().apply {
            put("done", done)
            put("total", total)
            put("status", status)
        })
    }

    fun emitDataSentChanged() {
        emit("data_sent_changed", JSONObject())
    }

    fun emitMemoryChanged() {
        emit("memory_changed", JSONObject())
    }
}
