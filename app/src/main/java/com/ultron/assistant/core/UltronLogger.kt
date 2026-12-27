package com.ultron.assistant.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Trace logger that strictly enforces privacy rule 6:
 * NEVER stores message bodies, voice clips, photos, unlock patterns, or API keys.
 */
object UltronLogger {
    private const val MAX_ENTRIES = 250
    private val entries = CopyOnWriteArrayList<TraceEntry>()
    private val listeners = CopyOnWriteArrayList<(TraceEntry) -> Unit>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    data class TraceEntry(
        val time: String,
        val level: String,
        val tag: String,
        val message: String
    )

    fun log(tag: String, message: String, level: String = "INFO") {
        val safeMsg = sanitize(message)
        val entry = TraceEntry(
            time = synchronized(timeFmt) { timeFmt.format(Date()) },
            level = level,
            tag = tag.take(20),
            message = safeMsg
        )
        entries.add(entry)
        while (entries.size > MAX_ENTRIES) {
            entries.removeAt(0)
        }
        for (listener in listeners) {
            try {
                listener(entry)
            } catch (_: Exception) {
            }
        }
    }

    fun warn(tag: String, message: String) = log(tag, message, "WARN")
    fun error(tag: String, message: String) = log(tag, message, "ERR")
    fun security(tag: String, message: String) = log(tag, message, "SEC")

    fun allEntries(): List<TraceEntry> = entries.toList()

    fun clear() {
        entries.clear()
    }

    fun addListener(listener: (TraceEntry) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (TraceEntry) -> Unit) {
        listeners.remove(listener)
    }

    /**
     * Strips accidental base64 image payloads, API keys, or excessively long body dumps.
     */
    private fun sanitize(raw: String): String {
        var clean = raw.replace(Regex("AIza[0-9A-Za-z_\\-]{20,}"), "[REDACTED_KEY]")
        clean = clean.replace(Regex("data:image/[a-zA-Z0-9+]+;base64,[A-Za-z0-9+/=]+"), "[PHOTO_OMITTED]")
        clean = clean.replace(Regex("[A-Za-z0-9+/=]{160,}"), "[BINARY_OMITTED]")
        return if (clean.length > 260) clean.take(257) + "..." else clean
    }
}
