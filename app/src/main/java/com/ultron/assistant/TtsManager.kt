package com.ultron.assistant

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class TtsManager(context: Context) : TextToSpeech.OnInitListener {
    private val appContext = context.applicationContext
    private val prefs = UltronPrefs(appContext)
    private var tts: TextToSpeech? = null
    @Volatile private var ready = false
    @Volatile var isSpeaking = false
        private set

    private val speakingListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private val pendingCallbacks = mutableMapOf<String, () -> Unit>()

    init {
        try {
            tts = TextToSpeech(appContext, this)
        } catch (_: Exception) {
            ready = false
        }
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            ready = false
            return
        }
        val engine = tts ?: return
        try {
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
        } catch (_: Exception) {
        }
        selectMaleEnglishVoice(engine)
        applyPitchAndRate()
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                isSpeaking = true
                speakingListeners.forEach { it(true) }
            }

            override fun onDone(utteranceId: String?) {
                isSpeaking = false
                speakingListeners.forEach { it(false) }
                utteranceId?.let { id ->
                    val cb = synchronized(pendingCallbacks) { pendingCallbacks.remove(id) }
                    cb?.invoke()
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                isSpeaking = false
                speakingListeners.forEach { it(false) }
                utteranceId?.let { id ->
                    val cb = synchronized(pendingCallbacks) { pendingCallbacks.remove(id) }
                    cb?.invoke()
                }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                isSpeaking = false
                speakingListeners.forEach { it(false) }
                utteranceId?.let { id ->
                    val cb = synchronized(pendingCallbacks) { pendingCallbacks.remove(id) }
                    cb?.invoke()
                }
            }
        })
        ready = true
    }

    private fun selectMaleEnglishVoice(engine: TextToSpeech) {
        try {
            val preferredLocale = Locale("en", "IN")
            val voices = engine.voices?.toList().orEmpty()
            val maleHints = listOf("male", "-m-", "_m_", "iod", "iol", "sfg", "tpd", "iom", "rjs", "en-in-x-ene", "en-us-x-iom", "en-us-x-tpd", "en-gb-x-rjs")
            val femaleHints = listOf("female", "-f-", "_f_", "iob", "iog", "sfb", "tpc")

            val englishVoices = voices.filter { v ->
                v.locale.language.equals("en", ignoreCase = true) && !v.isNetworkConnectionRequired
            }.ifEmpty {
                voices.filter { it.locale.language.equals("en", ignoreCase = true) }
            }

            val chosen: Voice? = englishVoices.maxByOrNull { v ->
                val name = v.name.lowercase(Locale.US)
                var score = 0
                if (maleHints.any { name.contains(it) }) score += 50
                if (femaleHints.any { name.contains(it) }) score -= 40
                if (v.locale.country.equals("IN", ignoreCase = true)) score += 15
                if (v.locale.country.equals("US", ignoreCase = true) || v.locale.country.equals("GB", ignoreCase = true)) score += 8
                score += v.quality / 100
                score
            }

            if (chosen != null) {
                engine.voice = chosen
            } else {
                val res = engine.setLanguage(preferredLocale)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    engine.setLanguage(Locale.US)
                }
            }
        } catch (_: Exception) {
            try {
                engine.setLanguage(Locale.US)
            } catch (_: Exception) {
            }
        }
    }

    fun applyPitchAndRate() {
        val engine = tts ?: return
        try {
            engine.setPitch(prefs.voicePitch)
            engine.setSpeechRate(prefs.voiceRate)
        } catch (_: Exception) {
        }
    }

    fun addSpeakingListener(listener: (Boolean) -> Unit) {
        speakingListeners.add(listener)
    }

    fun removeSpeakingListener(listener: (Boolean) -> Unit) {
        speakingListeners.remove(listener)
    }

    fun speak(
        text: String,
        flush: Boolean = true,
        forceSpeak: Boolean = false,
        onDone: (() -> Unit)? = null
    ) {
        val cleaned = text.replace(Regex("[*_`#]+"), "").trim()
        if (cleaned.isEmpty()) {
            onDone?.invoke()
            return
        }
        val mode = prefs.currentMode
        if (!forceSpeak && (mode == UltronMode.CLASS || mode == UltronMode.GAME)) {
            onDone?.invoke()
            return
        }
        if (!ready) {
            onDone?.invoke()
            return
        }
        val engine = tts ?: run {
            onDone?.invoke()
            return
        }
        applyPitchAndRate()
        val id = UUID.randomUUID().toString()
        if (onDone != null) {
            synchronized(pendingCallbacks) {
                pendingCallbacks[id] = onDone
            }
        }
        val params = Bundle()
        val modeQueue = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val result = engine.speak(cleaned, modeQueue, params, id)
        if (result == TextToSpeech.ERROR) {
            synchronized(pendingCallbacks) {
                pendingCallbacks.remove(id)
            }
            onDone?.invoke()
        }
    }

    fun speakForCall(text: String, onDone: (() -> Unit)? = null) {
        val cleaned = text.replace(Regex("[*_`#]+"), "").trim()
        if (cleaned.isEmpty() || !ready) {
            onDone?.invoke()
            return
        }
        val engine = tts ?: run {
            onDone?.invoke()
            return
        }
        try {
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            applyPitchAndRate()
            val id = "call_" + UUID.randomUUID().toString()
            if (onDone != null) {
                synchronized(pendingCallbacks) {
                    pendingCallbacks[id] = onDone
                }
            }
            engine.speak(cleaned, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
        } catch (_: Exception) {
            onDone?.invoke()
        } finally {
            try {
                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        isSpeaking = false
    }

    fun shutdown() {
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ready = false
    }

    companion object {
        @Volatile
        private var instance: TtsManager? = null

        fun getInstance(context: Context): TtsManager {
            return instance ?: synchronized(this) {
                instance ?: TtsManager(context).also { instance = it }
            }
        }
    }
}
