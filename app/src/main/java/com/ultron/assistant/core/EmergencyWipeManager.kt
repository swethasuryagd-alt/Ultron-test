package com.ultron.assistant.core

import android.content.Context
import com.ultron.assistant.UltronApp
import com.ultron.assistant.system.UltronNotificationListener
import com.ultron.assistant.voice.VoiceListeningService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Emergency wipe removes ALL local Ultron-owned data:
 * - stops listening first
 * - cancels all running tasks
 * - clears conversations, memory, voice profile, notifications, data-sent logs, tasks, settings, reminders, trace logs
 * - wipes API key, OAuth tokens, and ADB/pairing IDs
 * - deletes Ultron's internal photos and temp/cache files
 * NEVER deletes the owner's device gallery or other apps' data.
 */
object EmergencyWipeManager {
    suspend fun wipeAll(context: Context): String = withContext(Dispatchers.IO) {
        val app = UltronApp.instance
        // 1. Stop listening first
        try {
            VoiceListeningService.stop(context)
        } catch (_: Exception) {
        }
        // 2. Stop speech and cancel running tasks
        app.voiceSpeaker.stopSpeaking()
        app.taskManager.cancelAll()
        app.confirmationManager.clear()
        UltronNotificationListener.replyActions.clear()

        // 3. Clear Room database
        app.database.wipeAllTables()

        // 4. Clear encrypted keys, OAuth tokens, ADB IDs, pairing tokens
        app.secureStore.wipeAll()

        // 5. Clear Ultron internal photos & temp cache ONLY (never external MediaStore gallery!)
        val internalPhotos = File(context.filesDir, "ultron_photos")
        if (internalPhotos.exists()) internalPhotos.deleteRecursively()
        val internalCache = File(context.cacheDir, "ultron_cache")
        if (internalCache.exists()) internalCache.deleteRecursively()
        context.cacheDir.listFiles()?.forEach { f ->
            try {
                f.deleteRecursively()
            } catch (_: Exception) {
            }
        }

        app.notifyAllRefreshed()
        "Emergency wipe completed. Listening stopped and all Ultron data cleared. Your device gallery was not touched."
    }
}
