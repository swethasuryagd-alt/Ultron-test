package com.ultron.assistant.core

/**
 * Holds a single pending owner confirmation for sensitive actions:
 * - uploading a photo to Gemini ("What is this")
 * - sending OCR text to Gemini to select key points
 * - calling or texting a contact
 * - replying to a notification
 * - sending an email draft
 */
class ConfirmationManager {
    data class PendingAction(
        val id: String,
        val kind: String,
        val promptText: String,
        val createdAt: Long = System.currentTimeMillis(),
        val onConfirm: suspend () -> String,
        val onDecline: suspend () -> String = { "Okay, cancelled." }
    )

    @Volatile
    private var current: PendingAction? = null

    fun set(action: PendingAction) {
        current = action
    }

    fun peek(): PendingAction? {
        val item = current ?: return null
        // Expire stale confirmations after 2 minutes
        if (System.currentTimeMillis() - item.createdAt > 120_000L) {
            current = null
            return null
        }
        return item
    }

    fun consume(): PendingAction? {
        val item = peek()
        current = null
        return item
    }

    fun clear() {
        current = null
    }
}
