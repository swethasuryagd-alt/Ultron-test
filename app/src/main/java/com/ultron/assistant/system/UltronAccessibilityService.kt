package com.ultron.assistant.system

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Accessibility helper for:
 * - GLOBAL_ACTION_HOME ("Go to home")
 * - GLOBAL_ACTION_LOCK_SCREEN fallback on API 28+ when Shizuku isn't active ("Turn off the screen")
 * - Finding Play button for "Play a song"
 * - Reading visible screen text when owner asks "What's on the screen"
 *
 * NEVER unlocks the phone or taps lock-screen digits.
 */
class UltronAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Passive only — we read screen content ONLY when owner explicitly asks.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun lockScreenFallback(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            false
        }
    }

    fun readVisibleScreenText(maxChars: Int = 1800): String {
        val root = rootInActiveWindow ?: return ""
        val sb = StringBuilder()
        collectText(root, sb, maxChars)
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    fun clickPlayButtonIfVisible(): Boolean {
        val root = rootInActiveWindow ?: return false
        val labels = listOf("play", "resume", "shuffle play")
        return findAndClick(root, labels)
    }

    private fun collectText(node: AccessibilityNodeInfo?, sb: StringBuilder, maxChars: Int) {
        if (node == null || sb.length >= maxChars) return
        val txt = node.text?.toString()?.trim()
        val desc = node.contentDescription?.toString()?.trim()
        if (!txt.isNullOrEmpty() && !node.isPassword) {
            sb.append(txt).append(". ")
        } else if (!desc.isNullOrEmpty() && !node.isPassword) {
            sb.append(desc).append(". ")
        }
        for (i in 0 until node.childCount) {
            collectText(node.getChild(i), sb, maxChars)
            if (sb.length >= maxChars) break
        }
    }

    private fun findAndClick(node: AccessibilityNodeInfo?, labels: List<String>): Boolean {
        if (node == null) return false
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        val text = node.text?.toString()?.lowercase().orEmpty()
        if (node.isClickable && labels.any { desc.contains(it) || text == it }) {
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        for (i in 0 until node.childCount) {
            if (findAndClick(node.getChild(i), labels)) return true
        }
        return false
    }

    companion object {
        @Volatile
        var instance: UltronAccessibilityService? = null

        fun isEnabled(): Boolean = instance != null
    }
}
