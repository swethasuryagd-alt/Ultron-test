package com.ultron.app

import android.content.Intent
import android.provider.Settings
import android.webkit.JavascriptInterface
import org.json.JSONObject

class Bridge(private val activity: MainActivity) {

    @JavascriptInterface
    fun send(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        UltronService.start(activity, UltronService.ACTION_PROCESS_TEXT, clean)
    }

    @JavascriptInterface
    fun setMode(name: String) {
        val mode = UltronService.normalizeMode(name)
        UltronService.setMode(activity, mode)
        UltronService.start(activity, UltronService.ACTION_MODE_CHANGED)
        val note = when (mode) {
            UltronService.MODE_GAME -> "Game mode active — speech muted."
            UltronService.MODE_CLASS -> "Class mode active — text only."
            UltronService.MODE_FRIEND -> "Friend mode active — drafts require approval."
            UltronService.MODE_PROFESSIONAL -> "Professional mode active — formal + search."
            else -> "Normal mode active."
        }
        UltronService.updateStatus(note)
    }

    @JavascriptInterface
    fun startService() {
        activity.runOnUiThread {
            activity.ensureMicAndStartService()
        }
    }

    @JavascriptInterface
    fun openSettings() {
        activity.runOnUiThread {
            activity.startActivity(Intent(activity, SettingsActivity::class.java))
        }
    }

    @JavascriptInterface
    fun action(name: String) {
        val key = name.trim().lowercase()
        when {
            key == "toggle_mic" || key == "mic" -> {
                activity.runOnUiThread {
                    activity.toggleListeningFromUi()
                }
            }
            key == "auto_scroll" -> {
                val acc = UltronAccessibility.instance
                if (acc == null) {
                    UltronService.addChatMessage(
                        activity,
                        "system",
                        "Enable Ultron Accessibility in Settings to use Auto Scroll."
                    )
                    activity.runOnUiThread {
                        activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                } else {
                    val active = acc.toggleAutoScroll()
                    UltronService.updateStatus(if (active) "Auto Scroll active" else "Auto Scroll stopped")
                }
            }
            key == "flashlight" -> {
                val msg = Router.toggleFlashlight(activity)
                UltronService.addChatMessage(activity, "ultron", msg)
            }
            key == "lock_screen" -> {
                val msg = Router.lockScreen(activity)
                UltronService.addChatMessage(activity, "ultron", msg)
            }
            key == "back" -> {
                UltronAccessibility.instance?.goBack()
            }
            key == "home_sys" -> {
                UltronAccessibility.instance?.goHome()
            }
            key == "recents" -> {
                UltronAccessibility.instance?.openRecents()
            }
            key == "spotify_play" -> {
                val res = Router.handle(activity, "spotify play")
                UltronService.addChatMessage(activity, "ultron", res.reply)
            }
            key == "adb_devices" -> {
                val msg = Adb.run(activity, "devices")
                UltronService.addChatMessage(activity, "ultron", msg)
            }
            key == "clear_chat" -> {
                UltronService.clearChatHistory(activity)
            }
            key == "stop_service" -> {
                UltronService.start(activity, UltronService.ACTION_STOP)
            }
            key.startsWith("approve_draft:") -> {
                val payload = name.substringAfter("approve_draft:")
                val id = payload.substringBefore("|")
                val overrideText = if (payload.contains("|")) payload.substringAfter("|") else null
                val res = NotifListener.sendApprovedDraft(activity, id, overrideText)
                UltronService.addChatMessage(activity, "ultron", res, UltronService.MODE_FRIEND)
            }
            key.startsWith("dismiss_draft:") -> {
                val id = name.substringAfter("dismiss_draft:")
                val res = NotifListener.dismissDraft(id)
                UltronService.addChatMessage(activity, "system", res, UltronService.MODE_FRIEND)
            }
            key == "refresh_state" -> {
                activity.pushEvent("snapshot", UltronService.buildStateSnapshot(activity))
            }
            key == "accessibility_settings" -> {
                activity.runOnUiThread {
                    activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
            key == "notif_settings" -> {
                activity.runOnUiThread {
                    activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
            }
            else -> {
                UltronService.emit("info", JSONObject().put("message", "Unknown action: $name"))
            }
        }
    }

    @JavascriptInterface
    fun getState(): String = UltronService.buildStateSnapshot(activity).toString()
}
