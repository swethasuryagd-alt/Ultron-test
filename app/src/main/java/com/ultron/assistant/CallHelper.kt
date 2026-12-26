package com.ultron.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat

/**
 * Handles answering an incoming call, enabling speakerphone, speaking the
 * assistant notice + owner's saved message, and ending the call.
 *
 * Note: Android apps cannot inject directly into the cellular uplink stream;
 * the caller hears the speakerphone voice through the mic, and audio routing
 * depends on the phone model.
 */
object CallHelper {

    const val INTRO_MESSAGE = "This is Surya's assistant. Surya is busy. Please call later."
    const val ROUTING_NOTE =
        "Note: the caller hears the speakerphone voice, and routing depends on the phone."

    fun attendIncomingCall(
        context: Context,
        speakBlocking: (String) -> Unit,
        onStatus: (String) -> Unit
    ) {
        val hasAnswerPerm = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ANSWER_PHONE_CALLS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasAnswerPerm) {
            onStatus("Phone call permission is missing. Grant it in Android Settings.")
            return
        }

        val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        try {
            @Suppress("DEPRECATION")
            telecom.acceptRingingCall()
            onStatus("Answered incoming call. Turning on speakerphone. $ROUTING_NOTE")
        } catch (e: Exception) {
            onStatus("Could not answer call: ${e.message}")
            return
        }

        // Wait briefly for call audio route to establish
        Thread.sleep(1500)

        enableSpeakerphone(audio)

        val ownerMessage = Prefs.getCallMessage(context)
        val fullSpeech = "$INTRO_MESSAGE $ownerMessage"
        Events.logStep("Call", "Speaking on speakerphone: \"$fullSpeech\"", "active")
        speakBlocking(fullSpeech)

        Thread.sleep(700)

        try {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                telecom.endCall()
            }
            onStatus("Call ended after playing your message. $ROUTING_NOTE")
        } catch (e: Exception) {
            onStatus("Finished speaking, but could not end call: ${e.message}")
        } finally {
            disableSpeakerphone(audio)
        }
    }

    private fun enableSpeakerphone(audio: AudioManager) {
        try {
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = audio.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) {
                    audio.setCommunicationDevice(speaker)
                } else {
                    @Suppress("DEPRECATION")
                    audio.isSpeakerphoneOn = true
                }
            } else {
                @Suppress("DEPRECATION")
                audio.isSpeakerphoneOn = true
            }
            // Raise call/speaker volume so caller hears clearly
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, (max * 0.9).toInt(), 0)
        } catch (_: Exception) {
        }
    }

    private fun disableSpeakerphone(audio: AudioManager) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audio.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audio.isSpeakerphoneOn = false
            }
            audio.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
    }
}
