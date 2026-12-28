package com.ultron.assistant.system

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import com.ultron.assistant.voice.VoiceSpeaker

/**
 * Telecom API call controller:
 * - Answers ringing call where Android allows (ANSWER_PHONE_CALLS)
 * - Turns on speakerphone
 * - Speaks: "This is Surya's assistant. Surya is busy at the moment. Please call later."
 * - Then relays owner's words one sentence at a time
 * - Mute/unmute controls Ultron's speech only
 * - End call hangs up via TelecomManager.endCall() (API 28+)
 * - NEVER records or uploads call audio!
 */
class CallManager(
    private val context: Context,
    private val speaker: VoiceSpeaker
) {
    @Suppress("DEPRECATION")
    fun attendCall(): Pair<Boolean, String> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return false to "Answer Phone Calls permission is not granted."
        }
        val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            ?: return false to "Telecom service is unavailable on this device."
        return try {
            tm.acceptRingingCall()
            enableSpeaker(true)
            speaker.speakSentences(BUSY_MESSAGE, tag = "call_greeting")
            true to "Answered the call, turned on speaker, and delivered your message."
        } catch (e: SecurityException) {
            false to "Android blocked answering this call (${e.message ?: "security limit"})."
        } catch (e: Exception) {
            false to "Could not answer the call on this phone."
        }
    }

    @Suppress("DEPRECATION")
    fun endCall(): Pair<Boolean, String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return false to "Ending calls requires Android 9 or newer."
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return false to "Answer Phone Calls permission is not granted."
        }
        val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            ?: return false to "Telecom service is unavailable."
        return try {
            val ended = tm.endCall()
            if (ended) true to "Call ended."
            else false to "No active call could be ended."
        } catch (_: Exception) {
            false to "This phone did not allow ending the call."
        }
    }

    fun speakDuringCall(ownerWords: String): String {
        val clean = ownerWords.trim()
        if (clean.isEmpty()) return "Tell me what you want me to say."
        enableSpeaker(true)
        speaker.speakSentences(clean, tag = "call_relay")
        return "Speaking your words one sentence at a time."
    }

    @Suppress("DEPRECATION")
    private fun enableSpeaker(enabled: Boolean) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.mode = if (enabled) AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL
            am.isSpeakerphoneOn = enabled
        } catch (_: Exception) {
        }
    }

    companion object {
        const val BUSY_MESSAGE = "This is Surya's assistant. Surya is busy at the moment. Please call later."
    }
}
