package com.ultron.assistant

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Accessibility helper strictly scoped to WhatsApp.
 * Taps the Send button ONLY when Ultron explicitly arms a single-shot auto-send
 * after the owner has confirmed the WhatsApp message.
 * Never unlocks the phone and never types passwords.
 */
class UltronAccessibility : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg != "com.whatsapp" && pkg != "com.whatsapp.w4b") return

        if (!isSendArmed()) return

        val root = rootInActiveWindow ?: return
        if (tryClickWhatsAppSend(root)) {
            disarmSend()
            Events.logStep("Accessibility", "Tapped WhatsApp Send button.", "ok")
        }
    }

    private fun tryClickWhatsAppSend(root: AccessibilityNodeInfo): Boolean {
        val ids = listOf("com.whatsapp:id/send", "com.whatsapp.w4b:id/send")
        for (id in ids) {
            val nodes = root.findAccessibilityNodeInfosByViewId(id)
            if (!nodes.isNullOrEmpty()) {
                for (node in nodes) {
                    if (node.isClickable && node.isEnabled) {
                        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                    node.parent?.let { p ->
                        if (p.isClickable && p.isEnabled) {
                            return p.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        }
                    }
                }
            }
        }
        val byText = root.findAccessibilityNodeInfosByText("Send")
        if (!byText.isNullOrEmpty()) {
            for (node in byText) {
                val desc = node.contentDescription?.toString().orEmpty()
                if (desc.equals("Send", ignoreCase = true) && node.isClickable) {
                    return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
            }
        }
        return false
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
    }

    companion object {
        @Volatile
        var instance: UltronAccessibility? = null
            private set

        @Volatile
        private var armedUntilElapsed: Long = 0L

        fun armWhatsAppSend(timeoutMs: Long = 15_000L) {
            armedUntilElapsed = SystemClock.elapsedRealtime() + timeoutMs
        }

        fun disarmSend() {
            armedUntilElapsed = 0L
        }

        fun isSendArmed(): Boolean =
            armedUntilElapsed > 0L && SystemClock.elapsedRealtime() < armedUntilElapsed

        fun isEnabled(): Boolean = instance != null
    }
}
