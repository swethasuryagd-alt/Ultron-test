package com.ultron.assistant.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.ultron.assistant.UltronApp
import com.ultron.assistant.core.UltronLogger

/**
 * Rules 24, 25, 27:
 * - Press Home (GLOBAL_ACTION_HOME)
 * - Press Play in music apps
 * - Read visible screen text locally (never uploaded unless rule 3 allows + owner confirms)
 */
class UltronAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: UltronAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        UltronLogger.log("A11Y", "Accessibility service connected.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // We intentionally do NOT scrape every screen continuously for privacy.
        // Visible text is read on demand only when the owner asks "what's on the screen".
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /**
     * Reads visible screen text on demand and stores it ONLY in the local database (rule 27).
     */
    fun readScreenText(): String {
        val root = rootInActiveWindow ?: return ""
        val pkg = root.packageName?.toString() ?: "unknown"
        val collected = mutableListOf<String>()
        collectText(root, collected, 0)
        root.recycle()
        val result = collected.distinct().joinToString("\n").take(5000)
        if (result.isNotBlank()) {
            try {
                UltronApp.instance.db.saveScreenSnapshot(pkg, result)
            } catch (_: Exception) {
            }
            UltronLogger.log("A11Y", "Captured local screen snapshot (${result.length} chars) from $pkg.")
        }
        return result
    }

    /**
     * Searches visible nodes for a Play button and triggers ACTION_CLICK (rule 25).
     */
    fun pressPlayButton(): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = findPlayNode(root)
        val clicked = target?.let { node ->
            var cur: AccessibilityNodeInfo? = node
            var ok = false
            while (cur != null && !ok) {
                if (cur.isClickable) {
                    ok = cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                cur = cur.parent
            }
            ok
        } ?: false
        root.recycle()
        return clicked
    }

    private fun collectText(node: AccessibilityNodeInfo?, out: MutableList<String>, depth: Int) {
        if (node == null || depth > 24 || out.size > 180) return
        val t = node.text?.toString()?.trim()
        if (!t.isNullOrEmpty() && t.length <= 300) {
            out.add(t)
        } else {
            val desc = node.contentDescription?.toString()?.trim()
            if (!desc.isNullOrEmpty() && desc.length <= 160) {
                out.add(desc)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectText(child, out, depth + 1)
            child.recycle()
        }
    }

    private fun findPlayNode(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 20) return null
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val txt = node.text?.toString()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""
        val looksLikePlay = desc == "play" || desc.contains("play track") || desc.contains("play music") ||
            txt == "play" || (viewId.contains("play") && !viewId.contains("playlist") && !viewId.contains("player"))
        if (looksLikePlay && node.isEnabled) return node

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findPlayNode(child, depth + 1)
            if (found != null) return found
            child.recycle()
        }
        return null
    }
}
