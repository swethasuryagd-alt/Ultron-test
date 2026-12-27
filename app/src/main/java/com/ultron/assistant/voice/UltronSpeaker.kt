package com.ultron.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.ultron.assistant.core.UltronEvents
import com.ultron.assistant.core.UltronLogger
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local Android TextToSpeech controller with mute support for calls (rule 21).
 */
class UltronSpeaker(context: Context) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    private val ready = AtomicBoolean(false)
    val muted = AtomicBoolean(false)
    val speaking = AtomicBoolean(false)
    @Volatile
    private var inCallAudio = false

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale.getDefault())
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(Locale.US)
            }
            tts?.setSpeechRate(1.0f)
            tts?.setPitch(0.92f)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    speaking.set(true)
                    UltronEvents.emitState("speaking", "Speaking")
                }

                override fun onDone(utteranceId: String?) {
                    speaking.set(false)
                    UltronEvents.emitState(if (muted.get()) "muted" else "listening", "")
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    speaking.set(false)
                    UltronEvents.emitState("listening", "")
                }
            })
            ready.set(true)
            UltronLogger.log("TTS", "Speech engine ready.")
        } else {
            UltronLogger.warn("TTS", "Speech engine initialization failed ($status).")
        }
    }

    fun setCallMode(enabled: Boolean) {
        inCallAudio = enabled
        val usage = if (enabled) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT
        val attrs = AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        tts?.setAudioAttributes(attrs)
    }

    fun setMuted(value: Boolean) {
        muted.set(value)
        if (value) stop()
        UltronEvents.emitState(if (value) "muted" else "listening", if (value) "Muted" else "")
    }

    fun speak(text: String, queueAdd: Boolean = false, forceEvenIfMuted: Boolean = false) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (muted.get() && !forceEvenIfMuted) return
        if (!ready.get()) {
            UltronLogger.warn("TTS", "Speech engine not ready yet.")
            return
        }
        val mode = if (queueAdd) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
        tts?.speak(clean, mode, null, UUID.randomUUID().toString())
    }

    /**
     * Speaks text one sentence at a time during calls (rule 21).
     */
    fun speakSentenceBySentence(text: String) {
        if (muted.get()) return
        val sentences = text.split(Regex("(?<=[.!?])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        sentences.forEachIndexed { idx, sentence ->
            speak(sentence, queueAdd = idx > 0)
        }
    }

    fun stop() {
        speaking.set(false)
        tts?.stop()
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        ready.set(false)
    }
}
