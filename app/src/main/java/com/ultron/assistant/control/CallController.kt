package com.ultron.assistant.control

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.telecom.TelecomManager
import com.ultron.assistant.core.UltronDatabase
import com.ultron.assistant.core.UltronLogger
import com.ultron.assistant.voice.UltronSpeaker
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rule 21: Handles answering calls with speakerphone, greeting caller,
 * relaying owner speech sentence by sentence, mute/unmute, and hanging up.
 */
class CallController(
    private val context: Context,
    private val db: UltronDatabase,
    private val shell: ShellExecutor,
    private val speaker: UltronSpeaker
) {
    private val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val inCallMode = AtomicBoolean(false)

    @SuppressLint("MissingPermission")
    fun attendCall(): String {
        val ownerName = db.getSetting(UltronDatabase.KEY_OWNER_NAME, "Surya").ifBlank { "Surya" }
        var answered = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                telecom?.acceptRingingCall()
                answered = true
            }
        } catch (e: SecurityException) {
            UltronLogger.warn("CALL", "Missing ANSWER_PHONE_CALLS permission; trying shell fallback.")
        } catch (_: Exception) {
        }

        if (!answered) {
            val res = shell.execOnSlot(1, "input keyevent KEYCODE_HEADSETHOOK")
            answered = res.ok
        }

        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = true
        } catch (_: Exception) {
        }

        inCallMode.set(true)
        speaker.setMuted(false)
        speaker.setCallMode(true)
        val greeting = "This is $ownerName's assistant. $ownerName is busy. Please call later."
        speaker.speak(greeting, queueAdd = false, forceEvenIfMuted = true)
        UltronLogger.log("CALL", "Answered call on speakerphone and delivered assistant greeting.")
        return greeting
    }

    fun relayOwnerWords(text: String) {
        if (!inCallMode.get() || speaker.muted.get()) return
        speaker.speakSentenceBySentence(text)
    }

    fun mute(): String {
        speaker.setMuted(true)
        return "Ultron is muted until you say unmute."
    }

    fun unmute(): String {
        speaker.setMuted(false)
        return "Unmuted. I am ready to speak again."
    }

    @SuppressLint("MissingPermission")
    fun endCall(): String {
        var ended = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ended = telecom?.endCall() == true
            }
        } catch (e: SecurityException) {
            UltronLogger.warn("CALL", "Missing permission for TelecomManager.endCall(); trying shell fallback.")
        } catch (_: Exception) {
        }

        if (!ended) {
            val res = shell.execOnSlot(1, "input keyevent KEYCODE_ENDCALL")
            ended = res.ok
        }

        inCallMode.set(false)
        speaker.setCallMode(false)
        speaker.setMuted(false)
        try {
            audioManager.mode = AudioManager.MODE_NORMAL
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
        } catch (_: Exception) {
        }
        return if (ended) "Call ended." else "I tried ending the call, please check the screen."
    }
}
