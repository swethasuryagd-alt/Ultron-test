package com.ultron.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Persistent background foreground service (microphone type) that:
 *  - Keeps listening when the app is closed, swiped away, or the screen is off
 *  - Never makes a start beep (uses raw AudioRecord directly)
 *  - Returns START_STICKY, sets android:stopWithTask="false", schedules restart in onTaskRemoved
 *  - Runs a 15-minute AlarmManager watchdog via BootReceiver
 *  - Stops only on "Ultron, stop listening" or battery <= 30%
 *  - Verifies owner voice profile (pitch, energy, spectral features) BEFORE transcribing
 *  - Streams full pipeline steps to the WebView UI:
 *      Record -> Detect Speech -> Owner Check -> Transcribe -> Route -> Speak
 *  - Uses a male TTS voice and starts speaking before the full Gemini reply finishes
 */
class UltronService : Service(), TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private val ttsReady = AtomicBoolean(false)
    private val isSpeaking = AtomicBoolean(false)

    private val running = AtomicBoolean(false)
    private var listenThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val commandExecutor = Executors.newSingleThreadExecutor()

    private val routerCallbacks = object : Router.Callbacks {
        override fun onSpeakStreamChunk(chunk: String) {
            speakQueued(chunk)
        }

        override fun onSpeakBlocking(text: String) {
            speakBlockingInternal(text)
        }

        override fun onStopListening() {
            stopByUser()
        }

        override fun onStartListening() {
            startListeningLoop()
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        Events.setMode(Prefs.getMode(this))
        createNotificationChannel()
        tts = TextToSpeech(this, this)
        acquireWakeLock()
        BootReceiver.scheduleWatchdog(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        val reason = intent?.getStringExtra("reason") ?: "start"

        when (action) {
            ACTION_STOP -> {
                stopByUser()
                return START_NOT_STICKY
            }
            ACTION_HANDLE_TEXT -> {
                startAsForeground(getString(R.string.notif_listening_text))
                val text = intent?.getStringExtra("text").orEmpty()
                if (text.isNotEmpty()) {
                    commandExecutor.execute {
                        Events.logStep("Input", "[${Events.currentMode.label}] Typed: \"$text\"", "ok")
                        Events.addChat("user", text)
                        Router.route(this, text, routerCallbacks)
                    }
                }
                return START_STICKY
            }
            ACTION_APPLY_VOICE -> {
                applyVoiceSettings()
                return START_STICKY
            }
            ACTION_CONFIRM_PENDING -> {
                val id = intent?.getStringExtra("id").orEmpty()
                commandExecutor.execute {
                    Router.confirmPendingById(this, id, routerCallbacks)
                }
                return START_STICKY
            }
            ACTION_SPEAK -> {
                val text = intent?.getStringExtra("text").orEmpty()
                if (text.isNotEmpty()) speakQueued(text)
                return START_STICKY
            }
            ACTION_START -> {
                Prefs.setListeningStoppedByUser(this, false)
                if (isBatteryTooLow(this)) {
                    startAsForeground(getString(R.string.notif_low_battery_text))
                    Events.setState(Events.UiState.LOW_BATTERY, "Battery is at or below 30%")
                    Events.logStep("Battery", "Paused listening (battery <= 30%)", "warn")
                    return START_STICKY
                }
                startAsForeground(getString(R.string.notif_listening_text))
                Events.logStep("Service", "Started ($reason)", "ok")
                startListeningLoop()
                return START_STICKY
            }
            else -> {
                startAsForeground(getString(R.string.notif_listening_text))
                startListeningLoop()
                return START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Must survive swiping the app away
        if (!Prefs.isListeningStoppedByUser(this) && !isBatteryTooLow(this)) {
            BootReceiver.scheduleRestart(this, 1200L)
            BootReceiver.scheduleWatchdog(this)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        running.set(false)
        listenThread?.interrupt()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        releaseWakeLock()
        if (instance === this) instance = null
        commandExecutor.shutdownNow()
        if (!Prefs.isListeningStoppedByUser(this) && !isBatteryTooLow(this)) {
            BootReceiver.scheduleRestart(this, 2000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopByUser() {
        Prefs.setListeningStoppedByUser(this, true)
        running.set(false)
        listenThread?.interrupt()
        Events.setState(Events.UiState.STOPPED, "Stopped by owner")
        Events.logStep("Service", "Listening stopped by owner", "warn")
        updateNotification(getString(R.string.notif_stopped_text))
    }

    private fun startAsForeground(text: String) {
        val notif = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {
            try {
                startForeground(NOTIF_ID, notif)
            } catch (_: Exception) {
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val pi = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Ultron")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_ultron)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pi)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun startListeningLoop() {
        if (listenThread?.isAlive == true && running.get()) return
        val hasMic = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            Events.setState(Events.UiState.IDLE, "Microphone permission required")
            Events.logStep("Record", "Microphone permission not granted", "error")
            return
        }

        running.set(true)
        listenThread = Thread({
            Events.setState(Events.UiState.LISTENING, "Listening for your voice…")
            updateNotification(getString(R.string.notif_listening_text))
            runContinuousRecorder()
        }, "UltronMicLoop").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun runContinuousRecorder() {
        val sampleRate = VoiceProfile.SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = max(minBuf * 2, sampleRate) // >= 0.5s buffer
        val frameSamples = 1600 // 100 ms per read

        while (running.get()) {
            // Stop automatically if battery drops to 30% or below
            if (isBatteryTooLow(this)) {
                running.set(false)
                Events.setState(Events.UiState.LOW_BATTERY, "Paused — battery <= 30%")
                Events.logStep("Battery", "Battery at or below 30%. Listening paused.", "warn")
                updateNotification(getString(R.string.notif_low_battery_text))
                break
            }

            // Pause mic reading while SettingsActivity is recording owner voice enrollment
            if (isEnrolling.get()) {
                Thread.sleep(150)
                continue
            }

            var recorder: AudioRecord? = null
            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    Events.logStep("Record", "Mic init failed — retrying…", "warn")
                    recorder.release()
                    Thread.sleep(1000)
                    continue
                }
                recorder.startRecording()
                Events.logStep("Record", "Mic active (no start beep)", "ok")

                val readBuf = ShortArray(frameSamples)
                val utterance = ArrayList<Short>(sampleRate * 8)
                var noiseFloor = 0.012
                var speechActive = false
                var silentFrames = 0
                var voicedFrames = 0
                val maxUtteranceSamples = sampleRate * 90 // up to 90s long command (chunked by Transcriber)

                while (running.get() && !isEnrolling.get()) {
                    if (isBatteryTooLow(this)) break

                    val n = recorder.read(readBuf, 0, frameSamples)
                    if (n < 0) {
                        Events.logStep("Record", "AudioRecord read error ($n) — restarting", "warn")
                        break
                    }
                    if (n == 0) continue

                    // Avoid self-hearing while Ultron speaks
                    if (isSpeaking.get()) {
                        Thread.sleep(40)
                        continue
                    }

                    val rms = computeRms(readBuf, n)
                    val level = ((rms - noiseFloor * 0.6) / 0.14).toFloat().coerceIn(0f, 1f)
                    Events.emitLevel(level)

                    val startThresh = max(0.024, noiseFloor * 2.6)
                    val continueThresh = max(0.016, noiseFloor * 1.8)

                    if (!speechActive) {
                        // Slowly track ambient noise floor when quiet
                        noiseFloor = (noiseFloor * 0.96 + min(rms, 0.06) * 0.04).coerceIn(0.006, 0.05)
                        if (rms >= startThresh) {
                            speechActive = true
                            voicedFrames = 1
                            silentFrames = 0
                            utterance.clear()
                            for (i in 0 until n) utterance.add(readBuf[i])
                            Events.setState(Events.UiState.HEARD_YOU, "Hearing speech…")
                            Events.logStep("Detect Speech", "Speech started (rms=${"%.3f".format(rms)})", "active")
                        }
                    } else {
                        for (i in 0 until n) utterance.add(readBuf[i])
                        if (rms >= continueThresh) {
                            voicedFrames++
                            silentFrames = 0
                        } else {
                            silentFrames++
                        }

                        // End of utterance after ~1.1s of silence or max length reached
                        if (silentFrames >= 11 || utterance.size >= maxUtteranceSamples) {
                            speechActive = false
                            val pcm = utterance.toShortArray()
                            utterance.clear()

                            if (voicedFrames >= 3 && pcm.size >= sampleRate / 2) {
                                handleCapturedUtterance(pcm)
                            } else {
                                Events.setState(Events.UiState.LISTENING, "Listening for your voice…")
                            }
                            voicedFrames = 0
                            silentFrames = 0
                        }
                    }
                }
            } catch (e: InterruptedException) {
                if (!running.get()) break
            } catch (e: Exception) {
                Events.logStep("Record", "Mic error: ${e.message ?: "unknown"} — restarting", "warn")
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                }
            } finally {
                try {
                    recorder?.stop()
                } catch (_: Exception) {
                }
                try {
                    recorder?.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun handleCapturedUtterance(pcm: ShortArray) {
        val durationSec = pcm.size.toFloat() / VoiceProfile.SAMPLE_RATE
        Events.logStep("Detect Speech", "Captured ${"%.1f".format(durationSec)}s of audio", "ok")

        // OWNER VOICE ONLY gate: check BEFORE transcribing!
        val ownerProfile = UltronDb.get(this).getOwnerProfile()
        if (ownerProfile != null) {
            val features = VoiceProfile.extract(pcm, VoiceProfile.SAMPLE_RATE)
            if (features == null) {
                Events.logStep("Security", "[${Events.currentMode.label}] Ignored: unclear audio features", "warn")
                Events.setState(Events.UiState.LISTENING, "Listening...")
                return
            }
            val match = VoiceProfile.verify(ownerProfile, features)
            if (!match.matched) {
                // MUST ignore all non-owner speech: do not transcribe, act, or reply
                Events.logStep("Security", "[${Events.currentMode.label}] Ignored non-owner voice — ${match.reason}", "warn")
                Events.setState(Events.UiState.LISTENING, "Ignored non-owner voice")
                return
            }
            Events.logStep("Security", "[${Events.currentMode.label}] ${match.reason}", "ok")
        } else {
            Events.logStep("Security", "No owner voice enrolled yet (enrol in Settings)", "warn")
        }

        Events.setState(Events.UiState.THINKING, "Transcribing...")
        Events.logStep("Input", "[${Events.currentMode.label}] Sending ${"%.1f".format(durationSec)}s audio to Gemini...", "active")

        val tr = Transcriber.transcribe(this, pcm)
        if (!tr.ok) {
            // Exact model + HTTP code ONLY in Live Pipeline Trace
            Events.logStep("Action", "[${Events.currentMode.label}] Transcribe failed — ${tr.traceDetail}", "error")
            Events.addChat("system", tr.text)
            // Speak plain-language error ONCE (unless in Game/Class quiet mode)
            if (Events.currentMode != Events.Mode.CLASS && Events.currentMode != Events.Mode.GAME) {
                speakQueued(tr.text)
            }
            Events.setState(Events.UiState.LISTENING, tr.text)
            return
        }

        val chunkInfo = if (tr.chunksProcessed > 1) " (${tr.chunksProcessed} chunks)" else ""
        Events.logStep("Input", "[${Events.currentMode.label}] Heard: \"${tr.text}\"$chunkInfo — ${tr.traceDetail}", "ok")
        Events.addChat("user", tr.text)

        Router.route(this, tr.text, routerCallbacks)

        // Return ring to Listening once done (wait briefly for TTS to drain)
        Thread {
            var waited = 0
            while (isSpeaking.get() && waited < 40_000) {
                Thread.sleep(200)
                waited += 200
            }
            if (running.get() && !isBatteryTooLow(this)) {
                Events.setState(Events.UiState.LISTENING, "Listening...")
            }
        }.start()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val engine = tts ?: return
            engine.language = Locale("en", "IN")
            selectMaleVoice(engine)
            applyVoiceSettings()
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    isSpeaking.set(true)
                    Events.setState(Events.UiState.SPEAKING, "Speaking…")
                }

                override fun onDone(utteranceId: String?) {
                    isSpeaking.set(false)
                    if (running.get() && !isBatteryTooLow(this@UltronService)) {
                        Events.setState(Events.UiState.LISTENING, "Listening for your voice…")
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    isSpeaking.set(false)
                }
            })
            ttsReady.set(true)
        }
    }

    private fun selectMaleVoice(engine: TextToSpeech) {
        try {
            val voices = engine.voices ?: return
            val englishVoices = voices.filter { it.locale.language.equals("en", ignoreCase = true) }
            // Prefer explicit male voice tags in Google TTS (e.g. -x-end-local, -x-ene-local, male)
            val male = englishVoices.firstOrNull {
                val n = it.name.lowercase()
                n.contains("male") && !n.contains("female")
            } ?: englishVoices.firstOrNull {
                val n = it.name.lowercase()
                n.contains("en-in-x-ene") || n.contains("en-in-x-end") ||
                    n.contains("en-us-x-iom") || n.contains("en-gb-x-gbd") ||
                    n.contains("en-gb-x-rjs")
            }
            if (male != null) {
                engine.voice = male
            }
        } catch (_: Exception) {
        }
    }

    private fun speakQueued(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || !ttsReady.get()) return
        isSpeaking.set(true)
        val id = "ultron_${UUID.randomUUID()}"
        val params = Bundle()
        tts?.speak(clean, TextToSpeech.QUEUE_ADD, params, id)
    }

    private fun speakBlockingInternal(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || !ttsReady.get()) return
        val latch = CountDownLatch(1)
        val targetId = "ultron_call_${UUID.randomUUID()}"
        val prev = tts
        prev?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                isSpeaking.set(true)
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId == targetId) {
                    isSpeaking.set(false)
                    latch.countDown()
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId == targetId) {
                    isSpeaking.set(false)
                    latch.countDown()
                }
            }
        })
        prev?.speak(clean, TextToSpeech.QUEUE_FLUSH, Bundle(), targetId)
        latch.await(25, TimeUnit.SECONDS)
        // Restore default listener
        prev?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                isSpeaking.set(true)
                Events.setState(Events.UiState.SPEAKING, "Speaking…")
            }

            override fun onDone(utteranceId: String?) {
                isSpeaking.set(false)
                if (running.get() && !isBatteryTooLow(this@UltronService)) {
                    Events.setState(Events.UiState.LISTENING, "Listening for your voice…")
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                isSpeaking.set(false)
            }
        })
    }

    private fun applyVoiceSettings() {
        try {
            tts?.setPitch(Prefs.getVoicePitch(this))
            tts?.setSpeechRate(Prefs.getVoiceRate(this))
        } catch (_: Exception) {
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ultron::ListeningWakeLock")
                .apply {
                    setReferenceCounted(false)
                    acquire(12 * 60 * 60 * 1000L)
                }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val ACTION_START = "com.ultron.assistant.ACTION_START"
        const val ACTION_STOP = "com.ultron.assistant.ACTION_STOP"
        const val ACTION_HANDLE_TEXT = "com.ultron.assistant.ACTION_HANDLE_TEXT"
        const val ACTION_CONFIRM_PENDING = "com.ultron.assistant.ACTION_CONFIRM_PENDING"
        const val ACTION_SPEAK = "com.ultron.assistant.ACTION_SPEAK"
        const val ACTION_APPLY_VOICE = "com.ultron.assistant.ACTION_APPLY_VOICE"

        private const val CHANNEL_ID = "ultron_listening_channel"
        private const val NOTIF_ID = 1001
        private const val LOW_BATTERY_THRESHOLD = 30

        @Volatile
        private var instance: UltronService? = null

        val isEnrolling = AtomicBoolean(false)

        fun isListeningThreadAlive(): Boolean {
            val svc = instance ?: return false
            return svc.running.get() && svc.listenThread?.isAlive == true
        }

        fun isBatteryTooLow(context: Context): Boolean {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return false
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            if (charging) return false
            if (level < 0 || scale <= 0) return false
            val pct = (level * 100) / scale
            return pct <= LOW_BATTERY_THRESHOLD
        }

        fun computeRms(buf: ShortArray, len: Int): Double {
            if (len <= 0) return 0.0
            var sum = 0.0
            for (i in 0 until len) {
                val s = buf[i] / 32768.0
                sum += s * s
            }
            return sqrt(sum / len)
        }
    }
}
