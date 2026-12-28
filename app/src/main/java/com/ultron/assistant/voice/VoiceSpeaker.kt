package com.ultron.assistant.voice

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID

/**
 * Calm male Jarvis-style TextToSpeech engine.
 * All utterances pass through a single sequential coroutine queue so replies never overlap.
 */
class VoiceSpeaker(
    context: Context,
    private val onFirstSpeechCallback: ((utteranceTag: String, timestampMs: Long) -> Unit)? = null
) {
    private data class SpeechItem(
        val text: String,
        val tag: String,
        val allowWhenCallMuted: Boolean
    )

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queue = Channel<SpeechItem>(Channel.UNLIMITED)

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var ready = false

    @Volatile
    var isMuted = false

    @Volatile
    var speechRate = 0.96f

    @Volatile
    var pitch = 0.86f

    @Volatile
    var preferredVoiceName: String = ""

    @Volatile
    var currentLanguageTag: String = "en-IN"

    @Volatile
    private var currentDeferred: CompletableDeferred<Unit>? = null

    init {
        initTts()
        scope.launch {
            for (item in queue) {
                if (isMuted && !item.allowWhenCallMuted) continue
                if (!ready) {
                    // Brief wait for TTS warmup on first command
                    var waited = 0
                    while (!ready && waited < 2000) {
                        kotlinx.coroutines.delay(50)
                        waited += 50
                    }
                }
                if (!ready) continue
                speakBlocking(item)
            }
        }
    }

    private fun initTts() {
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                applyBestMaleVoice()
                ready = true
            }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId != null) {
                    val tag = utteranceId.substringBefore("|")
                    onFirstSpeechCallback?.invoke(tag, System.currentTimeMillis())
                }
            }

            override fun onDone(utteranceId: String?) {
                currentDeferred?.complete(Unit)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                currentDeferred?.complete(Unit)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                currentDeferred?.complete(Unit)
            }
        })
    }

    fun applyBestMaleVoice() {
        val engine = tts ?: return
        try {
            val locale = Locale.forLanguageTag(currentLanguageTag.ifBlank { "en-IN" })
            engine.language = locale
            val voices = engine.voices.orEmpty()
            val selected: Voice? = if (preferredVoiceName.isNotBlank()) {
                voices.firstOrNull { it.name == preferredVoiceName }
            } else {
                pickCalmEnglishMaleVoice(voices, locale)
            }
            if (selected != null) {
                engine.voice = selected
            }
            engine.setSpeechRate(speechRate.coerceIn(0.6f, 1.5f))
            engine.setPitch(pitch.coerceIn(0.6f, 1.3f))
        } catch (_: Exception) {
            // Keep default voice safely
        }
    }

    private fun pickCalmEnglishMaleVoice(voices: Set<Voice>, preferredLocale: Locale): Voice? {
        val english = voices.filter { it.locale.language.equals("en", ignoreCase = true) }
        if (english.isEmpty()) return null

        fun score(v: Voice): Int {
            var s = 0
            val name = v.name.lowercase(Locale.ROOT)
            val feats = v.features.joinToString(" ").lowercase(Locale.ROOT)
            if (!v.isNetworkConnectionRequired) s += 40
            if (v.locale.country.equals(preferredLocale.country, ignoreCase = true)) s += 20
            else if (v.locale.country.equals("GB", ignoreCase = true)) s += 16
            else if (v.locale.country.equals("US", ignoreCase = true)) s += 12
            if (name.contains("male") || feats.contains("male")) s += 35
            if (name.contains("enc") || name.contains("iom") || name.contains("rjs") ||
                name.contains("tpd") || name.contains("gba") || name.contains("eng-ind-d")
            ) s += 15
            if (name.contains("female") || feats.contains("female")) s -= 40
            return s
        }
        return english.maxByOrNull { score(it) }
    }

    fun getAvailableVoices(): List<String> {
        val engine = tts ?: return emptyList()
        return try {
            engine.voices.orEmpty()
                .filter { it.locale.language.equals("en", ignoreCase = true) }
                .sortedBy { it.name }
                .map { it.name }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getActiveVoiceName(): String {
        return try {
            tts?.voice?.name ?: "system default"
        } catch (_: Exception) {
            "system default"
        }
    }

    fun speak(text: String, tag: String = "cmd", interrupt: Boolean = false) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (interrupt) stopSpeaking()
        queue.trySend(SpeechItem(clean, tag, allowWhenCallMuted = false))
    }

    fun speakSentences(text: String, tag: String = "stream") {
        val parts = text.split(Regex("(?<=[.!?])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (parts.isEmpty()) return
        for (p in parts) {
            queue.trySend(SpeechItem(p, tag, allowWhenCallMuted = false))
        }
    }

    fun stopSpeaking() {
        while (queue.tryReceive().isSuccess) {
            // Drain pending queued phrases
        }
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        currentDeferred?.complete(Unit)
    }

    fun mute() {
        isMuted = true
        stopSpeaking()
    }

    fun unmute() {
        isMuted = false
    }

    private suspend fun speakBlocking(item: SpeechItem) {
        val engine = tts ?: return
        val deferred = CompletableDeferred<Unit>()
        currentDeferred = deferred
        val id = "${item.tag}|${UUID.randomUUID()}"
        val params = Bundle()
        try {
            engine.setSpeechRate(speechRate.coerceIn(0.6f, 1.5f))
            engine.setPitch(pitch.coerceIn(0.6f, 1.3f))
            engine.speak(item.text, TextToSpeech.QUEUE_FLUSH, params, id)
        } catch (_: Exception) {
            deferred.complete(Unit)
        }
        // Safety timeout so queue never deadlocks even if TTS callback is dropped
        val timeoutMs = (item.text.length * 140L).coerceIn(3500L, 28_000L)
        withTimeoutOrNull(timeoutMs) {
            deferred.await()
        }
        currentDeferred = null
    }

    fun shutdown() {
        stopSpeaking()
        queue.close()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }
}
