package com.ultron.assistant

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class UltronAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!pendingWhatsAppSend) return
        val pkg = event?.packageName?.toString() ?: return
        if (pkg != "com.whatsapp" && pkg != "com.whatsapp.w4b") return

        val now = System.currentTimeMillis()
        if (now - pendingRequestedAtMs > 12_000L) {
            pendingWhatsAppSend = false
            return
        }

        val root = rootInActiveWindow ?: return
        // Look for WhatsApp's Send button by view ID or content description
        val byId = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/send")
            .ifEmpty { root.findAccessibilityNodeInfosByViewId("com.whatsapp.w4b:id/send") }
        val sendNode = byId.firstOrNull { it.isClickable && it.isEnabled }
            ?: findNodeByContentDesc(root, "Send")

        if (sendNode != null) {
            pendingWhatsAppSend = false
            sendNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    private fun findNodeByContentDesc(node: AccessibilityNodeInfo?, target: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val desc = node.contentDescription?.toString()
        if (desc != null && desc.equals(target, ignoreCase = true) && node.isClickable && node.isEnabled) {
            return node
        }
        for (i in 0 until node.childCount) {
            val found = findNodeByContentDesc(node.getChild(i), target)
            if (found != null) return found
        }
        return null
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var instance: UltronAccessibilityService? = null

        @Volatile
        private var pendingWhatsAppSend: Boolean = false

        @Volatile
        private var pendingRequestedAtMs: Long = 0L

        fun isConnected(): Boolean = instance != null

        fun armWhatsAppAutoSend() {
            pendingWhatsAppSend = true
            pendingRequestedAtMs = System.currentTimeMillis()
        }
    }
}
