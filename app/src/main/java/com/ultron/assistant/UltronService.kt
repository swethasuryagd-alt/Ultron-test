package com.ultron.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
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
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class UltronService : Service() {

    private lateinit var prefs: UltronPrefs
    private lateinit var tts: TtsManager
    private lateinit var gemini: GeminiClient
    private lateinit var voiceManager: VoiceProfileManager
    lateinit var router: CommandRouter
        private set

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var running = false
    private var recorderThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastMismatchSpokenMs = 0L

    private val speakingListener: (Boolean) -> Unit = { speaking ->
        if (speaking) {
            PipelineTraceBus.emitState("speaking", "Speaking", 0.5f)
        } else if (running) {
            PipelineTraceBus.emitState("listening", "Listening", 0.05f)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = UltronPrefs(this)
        tts = TtsManager.getInstance(this)
        gemini = GeminiClient(this)
        voiceManager = VoiceProfileManager(this)
        router = CommandRouter(this).apply {
            onRequestOpenSettings = {
                MainActivity.requestBiometricSettingsOpen()
            }
            onRequestStopListening = {
                stopListeningLoop()
                stopSelf()
            }
            onModeChanged = { newMode ->
                MainActivity.pushModeUpdate(newMode)
            }
        }
        tts.addSpeakingListener(speakingListener)
        createNotificationChannel()
        scheduleWatchdog(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSafely()

        when (intent?.action) {
            ACTION_STOP -> {
                prefs.listeningEnabled = false
                stopListeningLoop()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_ENROLL -> {
                val reset = intent.getBooleanExtra(EXTRA_RESET_ENROLL, true)
                voiceManager.startEnrollment(resetExisting = reset)
                PipelineTraceBus.log(
                    TraceCategory.SECURITY,
                    "Voice enrolment started (say your short phrase 5 times)",
                    prefs.currentMode
                )
                tts.speak("Voice enrolment started. Say your short phrase five times. Say it now.", flush = true, forceSpeak = true)
            }
        }

        if (prefs.listeningEnabled) {
            ensureListeningLoop()
        } else {
            PipelineTraceBus.emitState("idle", "Paused", 0f)
        }
        return START_STICKY
    }

    private fun startForegroundSafely() {
        val notification = buildSilentNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                }
                if (type != 0) {
                    startForeground(NOTIFICATION_ID, notification, type)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (_: Exception) {
            }
        }
    }

    private fun buildSilentNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_ultron_launcher)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ultron::ListenLock")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(10 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun ensureListeningLoop() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            PipelineTraceBus.log(TraceCategory.SECURITY, "Microphone permission missing", prefs.currentMode)
            PipelineTraceBus.emitState("idle", "Allow microphone", 0f)
            return
        }
        if (running && recorderThread?.isAlive == true) return
        running = true
        isLoopAlive = true
        acquireWakeLock()

        recorderThread = Thread({
            runAudioRecordLoop()
        }, "UltronAudioLoop").apply {
            isDaemon = true
            start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun runAudioRecordLoop() {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(sampleRate / 5 * 2)

        val readSize = 1600 // 100ms frame at 16kHz
        val frameBuf = ShortArray(readSize)
        var lastBatteryCheckMs = 0L

        while (running && prefs.listeningEnabled) {
            var recorder: AudioRecord? = null
            try {
                recorder = createRecorder(sampleRate, minBuf * 2)
                if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
                    PipelineTraceBus.log(TraceCategory.INPUT, "AudioRecord init failed; retrying", prefs.currentMode)
                    Thread.sleep(1500)
                    continue
                }

                recorder.startRecording()
                PipelineTraceBus.emitState("listening", "Listening", 0.05f)
                PipelineTraceBus.log(TraceCategory.INPUT, "Background AudioRecord started (no beep)", prefs.currentMode)

                var noiseFloor = 380.0
                var inSpeech = false
                var silenceFrames = 0
                var speechChunk = ShortArray(0)
                val maxChunkSamples = sampleRate * 12 // split long speech at 12 seconds
                val preRoll = ArrayDeque<ShortArray>(4)
                var chunkPartIndex = 0
                var lastUiPushMs = 0L

                while (running && prefs.listeningEnabled) {
                    val now = System.currentTimeMillis()
                    if (now - lastBatteryCheckMs > 30_000L) {
                        lastBatteryCheckMs = now
                        val (pct, charging) = readBattery()
                        if (pct in 1..30 && !charging) {
                            PipelineTraceBus.log(
                                TraceCategory.BATTERY,
                                "Battery dropped to $pct% (not charging); stopping listener",
                                prefs.currentMode
                            )
                            prefs.listeningEnabled = false
                            running = false
                            PipelineTraceBus.emitState("idle", "Battery $pct% paused", 0f)
                            break
                        }
                        // Renew partial wakelock safely
                        acquireWakeLock()
                    }

                    val read = recorder.read(frameBuf, 0, frameBuf.size)
                    if (read <= 0) {
                        Thread.sleep(40)
                        continue
                    }

                    // Avoid recording Ultron's own TTS playback
                    if (tts.isSpeaking) {
                        inSpeech = false
                        silenceFrames = 0
                        speechChunk = ShortArray(0)
                        preRoll.clear()
                        continue
                    }

                    val frame = if (read == frameBuf.size) frameBuf.copyOf() else frameBuf.copyOf(read)
                    val rms = computeRms(frame)

                    if (!inSpeech) {
                        // Slowly track ambient noise floor
                        noiseFloor = (noiseFloor * 0.94 + min(rms, 1200.0) * 0.06).coerceIn(220.0, 1400.0)
                    }

                    val speechThreshold = max(650.0, noiseFloor * 2.45)
                    val normAmp = ((rms - noiseFloor) / 3000.0).toFloat().coerceIn(0f, 1f)
                    if (now - lastUiPushMs > 110L) {
                        lastUiPushMs = now
                        PipelineTraceBus.emitState(
                            if (inSpeech) "heard" else "listening",
                            if (inSpeech) "Heard you" else "Listening",
                            normAmp
                        )
                    }

                    if (rms >= speechThreshold) {
                        if (!inSpeech) {
                            inSpeech = true
                            silenceFrames = 0
                            chunkPartIndex = 0
                            // Prepend pre-roll so initial syllable is never clipped
                            var preSize = 0
                            preRoll.forEach { preSize += it.size }
                            val merged = ShortArray(preSize + frame.size)
                            var offset = 0
                            preRoll.forEach {
                                System.arraycopy(it, 0, merged, offset, it.size)
                                offset += it.size
                            }
                            System.arraycopy(frame, 0, merged, offset, frame.size)
                            speechChunk = merged
                            preRoll.clear()
                            PipelineTraceBus.emitState("heard", "Heard you", normAmp)
                        } else {
                            silenceFrames = 0
                            speechChunk = appendShortArray(speechChunk, frame)
                        }

                        // Auto-split long utterances so long commands never fail
                        if (speechChunk.size >= maxChunkSamples) {
                            val toProcess = speechChunk
                            speechChunk = ShortArray(0)
                            chunkPartIndex++
                            val isLong = chunkPartIndex > 0
                            serviceScope.launch {
                                processSpeechSegment(toProcess, sampleRate, isLongAudio = isLong)
                            }
                        }
                    } else if (inSpeech) {
                        speechChunk = appendShortArray(speechChunk, frame)
                        silenceFrames++
                        // ~700ms silence ends utterance quickly
                        if (silenceFrames >= 7) {
                            val toProcess = speechChunk
                            inSpeech = false
                            silenceFrames = 0
                            speechChunk = ShortArray(0)
                            val wasLong = chunkPartIndex > 0 || toProcess.size > sampleRate * 7
                            chunkPartIndex = 0
                            if (toProcess.size >= sampleRate / 4) {
                                serviceScope.launch {
                                    processSpeechSegment(toProcess, sampleRate, isLongAudio = wasLong)
                                }
                            } else {
                                PipelineTraceBus.emitState("listening", "Listening", 0.05f)
                            }
                        }
                    } else {
                        if (preRoll.size >= 3) preRoll.removeFirst()
                        preRoll.addLast(frame)
                    }
                }
            } catch (e: Exception) {
                PipelineTraceBus.log(TraceCategory.INPUT, "Recorder error; restarting: ${e.javaClass.simpleName}", prefs.currentMode)
                try {
                    Thread.sleep(900)
                } catch (_: InterruptedException) {
                    break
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
        isLoopAlive = false
        running = false
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(sampleRate: Int, bufferBytes: Int): AudioRecord? {
        val sources = listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        for (src in sources) {
            try {
                val rec = AudioRecord(
                    src,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) return rec
                rec.release()
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun processSpeechSegment(pcm: ShortArray, sampleRate: Int, isLongAudio: Boolean) {
        val mode = prefs.currentMode
        val durSec = "%.1f".format(pcm.size.toDouble() / sampleRate)

        // Enrolment mode: collect 5 spoken phrase samples locally (no Gemini needed!)
        if (voiceManager.isEnrollmentActive()) {
            val (count, done) = voiceManager.addEnrollmentSample(pcm, sampleRate)
            PipelineTraceBus.log(TraceCategory.SECURITY, "Enrolment sample $count/${VoiceProfileManager.REQUIRED_ENROLLMENT_SAMPLES} (${durSec}s)", mode)
            MainActivity.pushEnrollmentStatus(count, done, voiceManager.getProfileSummary())
            if (done) {
                tts.speak("Voice profile saved. Ultron now responds only to you.", flush = true, forceSpeak = true)
            } else {
                tts.speak("Sample $count saved. Say the phrase again.", flush = true, forceSpeak = true)
            }
            PipelineTraceBus.emitState("listening", "Listening", 0.05f)
            return
        }

        // 1. Owner voice verification BEFORE transcribing or calling Gemini!
        val match = voiceManager.verifySpeaker(pcm, sampleRate)
        if (match.enrolled && !match.matched) {
            PipelineTraceBus.log(
                TraceCategory.SECURITY,
                "Voice mismatch ignored (${match.reason})",
                mode
            )
            val now = System.currentTimeMillis()
            if (now - lastMismatchSpokenMs > 4500L && mode != UltronMode.GAME && mode != UltronMode.CLASS) {
                lastMismatchSpokenMs = now
                tts.speak("This is not my boss ${prefs.ownerName}.", flush = true)
            }
            PipelineTraceBus.emitState("listening", "Listening", 0.05f)
            return
        }

        if (match.enrolled) {
            PipelineTraceBus.log(TraceCategory.SECURITY, "Owner voice matched (${match.reason})", mode)
        }

        // 2. Transcribe short WAV clip with Gemini
        PipelineTraceBus.emitState("thinking", "Thinking", 0.35f)
        PipelineTraceBus.log(TraceCategory.INPUT, "Recorded ${durSec}s speech; transcribing", mode)
        val wavBytes = VoiceProfileManager.pcmToWavBytes(pcm, sampleRate)
        val tRes = gemini.transcribeWav(wavBytes, isLongAudio, mode)

        if (!tRes.ok) {
            val err = tRes.errorMessage.ifBlank { "Gemini is not reachable right now." }
            // Speak error ONLY ONCE per request
            if (mode != UltronMode.GAME && mode != UltronMode.CLASS) {
                tts.speak(err, flush = true)
            }
            PipelineTraceBus.emitState("listening", "Listening", 0.05f)
            return
        }

        val transcript = tRes.text.trim()
        if (transcript.isBlank()) {
            PipelineTraceBus.emitState("listening", "Listening", 0.05f)
            return
        }

        // 3. Route command
        router.handleCommand(
            rawInput = transcript,
            fromVoice = true,
            voiceMatchedOwner = match.matched
        )

        if (!tts.isSpeaking && running) {
            PipelineTraceBus.emitState("listening", "Listening", 0.05f)
        }
    }

    private fun readBattery(): Pair<Int, Boolean> {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        return Pair(pct, charging)
    }

    private fun computeRms(buf: ShortArray): Double {
        if (buf.isEmpty()) return 0.0
        var sum = 0.0
        for (s in buf) {
            val d = s.toDouble()
            sum += d * d
        }
        return sqrt(sum / buf.size)
    }

    private fun appendShortArray(a: ShortArray, b: ShortArray): ShortArray {
        val out = ShortArray(a.size + b.size)
        System.arraycopy(a, 0, out, 0, a.size)
        System.arraycopy(b, 0, out, a.size, b.size)
        return out
    }

    private fun stopListeningLoop() {
        running = false
        isLoopAlive = false
        recorderThread?.interrupt()
        recorderThread = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        PipelineTraceBus.emitState("idle", "Stopped", 0f)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (prefs.listeningEnabled) {
            val restartIntent = Intent(applicationContext, WatchdogReceiver::class.java).apply {
                action = WatchdogReceiver.ACTION_RESTART_SERVICE
            }
            val pi = PendingIntent.getBroadcast(
                applicationContext,
                201,
                restartIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 1200L, pi)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        tts.removeSpeakingListener(speakingListener)
        stopListeningLoop()
        serviceScope.cancel()
        instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "ultron_listening_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.ultron.assistant.action.start"
        const val ACTION_STOP = "com.ultron.assistant.action.stop"
        const val ACTION_START_ENROLL = "com.ultron.assistant.action.enroll"
        const val EXTRA_RESET_ENROLL = "reset_enroll"

        @Volatile var isLoopAlive: Boolean = false
            private set

        @Volatile var instance: UltronService? = null
            private set

        fun start(context: Context) {
            val intent = Intent(context, UltronService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startEnrollment(context: Context, resetExisting: Boolean) {
            val intent = Intent(context, UltronService::class.java).apply {
                action = ACTION_START_ENROLL
                putExtra(EXTRA_RESET_ENROLL, resetExisting)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun scheduleWatchdog(context: Context) {
            val intent = Intent(context, WatchdogReceiver::class.java).apply {
                action = WatchdogReceiver.ACTION_WATCHDOG
            }
            val pi = PendingIntent.getBroadcast(
                context,
                200,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val interval = 15L * 60L * 1000L
            am.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + interval,
                interval,
                pi
            )
        }
    }
}
