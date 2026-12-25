package com.ultron.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class UltronAccessibility : AccessibilityService() {

    companion object {
        @Volatile
        var instance: UltronAccessibility? = null
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private var autoScrollRunnable: Runnable? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        UltronService.emit("accessibility", org.json.JSONObject().put("enabled", true))
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand actions driven by Router / Bridge
    }

    override fun onInterrupt() {
        stopAutoScroll()
    }

    override fun onDestroy() {
        stopAutoScroll()
        instance = null
        UltronService.emit("accessibility", org.json.JSONObject().put("enabled", false))
        super.onDestroy()
    }

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun openRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    fun openNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    fun lockScreen(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            false
        }
    }

    fun scrollDown(): Boolean = performSwipe(fromFractionY = 0.78f, toFractionY = 0.25f)

    fun scrollUp(): Boolean = performSwipe(fromFractionY = 0.28f, toFractionY = 0.80f)

    fun toggleAutoScroll(): Boolean {
        return if (UltronService.isAutoScrollActive) {
            stopAutoScroll()
            false
        } else {
            startAutoScroll()
            true
        }
    }

    fun startAutoScroll(intervalMs: Long = 1600L) {
        stopAutoScroll()
        UltronService.updateAutoScroll(true)
        val r = object : Runnable {
            override fun run() {
                if (!UltronService.isAutoScrollActive) return
                scrollDown()
                handler.postDelayed(this, intervalMs)
            }
        }
        autoScrollRunnable = r
        handler.postDelayed(r, 350L)
    }

    fun stopAutoScroll() {
        autoScrollRunnable?.let { handler.removeCallbacks(it) }
        autoScrollRunnable = null
        UltronService.updateAutoScroll(false)
    }

    /**
     * Searches the active window (ideal for Spotify) for a Play button node and taps it.
     */
    fun tapSpotifyPlay(): Boolean {
        val root = rootInActiveWindow ?: return false
        val candidates = listOf(
            "com.spotify.music:id/play_pause_button",
            "com.spotify.music:id/big_play_button",
            "com.spotify.music:id/btn_play",
            "com.spotify.music:id/play_button"
        )
        for (viewId in candidates) {
            val nodes = root.findAccessibilityNodeInfosByViewId(viewId)
            for (node in nodes) {
                if (clickNodeOrParent(node)) return true
            }
        }

        // Fallback: search by content description / text containing "Play"
        return findAndClickByDescription(root, listOf("play", "resume", "pause"))
    }

    private fun findAndClickByDescription(node: AccessibilityNodeInfo?, keywords: List<String>): Boolean {
        if (node == null) return false
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        val text = node.text?.toString()?.lowercase().orEmpty()
        val combined = "$desc $text".trim()
        if (combined.isNotEmpty() && keywords.any { combined == it || combined.startsWith("$it ") || combined.contains("play track") }) {
            if (clickNodeOrParent(node)) return true
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (findAndClickByDescription(child, keywords)) return true
        }
        return false
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 4) {
            if (cur.isClickable && cur.isEnabled) {
                return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            cur = cur.parent
            depth++
        }
        return false
    }

    private fun performSwipe(fromFractionY: Float, toFractionY: Float, durationMs: Long = 380L): Boolean {
        val metrics: DisplayMetrics = resources.displayMetrics
        val x = metrics.widthPixels * 0.5f
        val startY = metrics.heightPixels * fromFractionY
        val endY = metrics.heightPixels * toFractionY

        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        return dispatchGesture(gesture, null, null)
    }
}
