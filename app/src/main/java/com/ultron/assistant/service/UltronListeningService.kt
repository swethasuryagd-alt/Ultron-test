package com.ultron.assistant.service

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.ultron.assistant.MainActivity
import com.ultron.assistant.R
import com.ultron.assistant.UltronApp
import com.ultron.assistant.ai.GeminiClient
import com.ultron.assistant.camera.CameraActivity
import com.ultron.assistant.control.CallController
import com.ultron.assistant.control.DeviceController
import com.ultron.assistant.control.ShellExecutor
import com.ultron.assistant.core.UltronCommandEngine
import com.ultron.assistant.core.UltronDatabase
import com.ultron.assistant.core.UltronEvents
import com.ultron.assistant.core.UltronLogger
import com.ultron.assistant.voice.UltronSpeaker
import com.ultron.assistant.voice.VoiceProfileEngine
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class UltronListeningService : Service() {

    companion object {
        const val ACTION_START = "com.ultron.assistant.action.START_LISTENING"
        const val ACTION_STOP = "com.ultron.assistant.action.STOP_LISTENING"
        private const val FOREGROUND_ID = 4401

        @Volatile
        var instance: UltronListeningService? = null
            private set

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, UltronListeningService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, UltronListeningService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }

    private lateinit var db: UltronDatabase
    private lateinit var voiceEngine: VoiceProfileEngine
    lateinit var speaker: UltronSpeaker
        private set
    lateinit var shell: ShellExecutor
        private set
    lateinit var device: DeviceController
        private set
    lateinit var calls: CallController
        private set
    lateinit var gemini: GeminiClient
        private set
    lateinit var commands: UltronCommandEngine
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val loopActive = AtomicBoolean(false)
    private val transcribing = AtomicBoolean(false)
    private val enrolMode = AtomicBoolean(false)
    private val enrolStep = AtomicInteger(0)
    private val manualStop = AtomicBoolean(false)

    private var audioThread: Thread? = null
    private var speechRecognizer: SpeechRecognizer? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        db = UltronApp.instance.db
        voiceEngine = VoiceProfileEngine(db)
        speaker = UltronSpeaker(this)
        shell = ShellExecutor(this, db)
        device = DeviceController(this, db, shell)
        calls = CallController(this, db, shell, speaker)
        gemini = GeminiClient(db)
        commands = UltronCommandEngine(this, db, shell, device, calls, gemini, speaker)
        UltronLogger.log("SVC", "Ultron background service created.")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            manualStop.set(true)
            db.setSetting(UltronDatabase.KEY_LISTENING_ENABLED, "false")
            stopAudioLoop()
            UltronEvents.emitState("stopped", "Paused")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        manualStop.set(false)
        db.setSetting(UltronDatabase.KEY_LISTENING_ENABLED, "true")
        enterForeground()
        isRunning = true
        beginAudioLoop()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!manualStop.get() && db.getSetting(UltronDatabase.KEY_LISTENING_ENABLED, "true") == "true") {
            queueWatchdogRestart(1500L)
        }
    }

    override fun onDestroy() {
        isRunning = false
        stopAudioLoop()
        mainHandler.post {
            speechRecognizer?.destroy()
            speechRecognizer = null
        }
        speaker.shutdown()
        instance = null
        if (!manualStop.get() && db.getSetting(UltronDatabase.KEY_LISTENING_ENABLED, "true") == "true") {
            queueWatchdogRestart(2500L)
        }
        super.onDestroy()
    }

    private fun enterForeground() {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, UltronListeningService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val note: Notification = NotificationCompat.Builder(this, UltronApp.CHANNEL_LISTENING)
            .setSmallIcon(R.drawable.ic_ultron_notify)
            .setContentTitle(getString(R.string.notification_listening_title))
            .setContentText(getString(R.string.notification_listening_text))
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.action_stop_listening), stopIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(FOREGROUND_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(FOREGROUND_ID, note)
        }
    }

    fun startEnrolment() {
        db.clearVoiceProfile()
        enrolStep.set(1)
        enrolMode.set(true)
        UltronEvents.emitEnrolProgress(0, 5, "Speak your short phrase (1 of 5).")
        UltronLogger.log("VOICE", "Owner voice enrolment initiated (0/5).")
        if (!loopActive.get()) beginAudioLoop()
    }

    fun cancelEnrolment() {
        enrolMode.set(false)
        enrolStep.set(0)
        UltronEvents.emitEnrolProgress(db.getVoiceSamples().size, 5, "Enrolment cancelled.")
    }

    fun beginAudioLoop() {
        if (loopActive.getAndSet(true)) return
        audioThread = Thread({ runCaptureLoop() }, "ultron-mic-loop").apply {
            isDaemon = true
            start()
        }
        UltronEvents.emitState("listening", if (db.isVoiceEnrolled()) "Owner guard active" else "Enrol voice first")
    }

    private fun stopAudioLoop() {
        loopActive.set(false)
        audioThread?.interrupt()
        audioThread = null
    }

    @SuppressLint("MissingPermission")
    private fun runCaptureLoop() {
        val sr = VoiceProfileEngine.SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(
            sr,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(sr / 2)

        val chunk = ShortArray(sr / 10) // 100 ms blocks
        val utterance = ArrayList<Short>(sr * 4)
        var speakingNow = false
        var silenceBlocks = 0
        var activeBlocks = 0

        while (loopActive.get()) {
            var recorder: AudioRecord? = null
            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sr,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    UltronLogger.error("MIC", "Microphone unavailable; retrying shortly.")
                    Thread.sleep(2000L)
                    continue
                }
                recorder.startRecording()

                while (loopActive.get()) {
                    if (transcribing.get() || speaker.speaking.get()) {
                        Thread.sleep(80L)
                        continue
                    }

                    val count = recorder.read(chunk, 0, chunk.size)
                    if (count <= 0) continue

                    val rms = voiceEngine.computeRms(chunk, count)
                    val threshold = if (enrolMode.get()) 0.018 else 0.024

                    if (rms >= threshold) {
                        speakingNow = true
                        silenceBlocks = 0
                        activeBlocks++
                        for (i in 0 until count) utterance.add(chunk[i])
                    } else if (speakingNow) {
                        silenceBlocks++
                        for (i in 0 until count) utterance.add(chunk[i])
                    }

                    val tooLong = utterance.size >= sr * 8
                    val phraseDone = speakingNow && (silenceBlocks >= 6 || tooLong)

                    if (phraseDone) {
                        val clip = utterance.toShortArray()
                        val hadEnoughSpeech = activeBlocks >= 4
                        utterance.clear()
                        speakingNow = false
                        silenceBlocks = 0
                        activeBlocks = 0

                        if (hadEnoughSpeech) {
                            handleCapturedClip(clip)
                        }
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (e: Throwable) {
                UltronLogger.error("MIC", "Audio loop issue: ${e.javaClass.simpleName}. Restarting.")
                try {
                    Thread.sleep(1500L)
                } catch (_: InterruptedException) {
                    break
                }
            } finally {
                try {
                    recorder?.stop()
                } catch (_: Throwable) {
                }
                try {
                    recorder?.release()
                } catch (_: Throwable) {
                }
            }
        }
        loopActive.set(false)
    }

    private fun handleCapturedClip(pcm: ShortArray) {
        if (enrolMode.get()) {
            val idx = enrolStep.get()
            val (saved, feedback) = voiceEngine.saveEnrolmentSample(idx, pcm)
            if (saved) {
                if (idx >= 5) {
                    enrolMode.set(false)
                    enrolStep.set(0)
                    UltronEvents.emitEnrolProgress(5, 5, "Voice profile saved locally.")
                    UltronEvents.emitState("listening", "Owner voice locked")
                    UltronLogger.security("VOICE", "Owner voice enrolment finished (5/5).")
                    speaker.speak("Voice enrolment is complete. I will now respond only to your voice.")
                } else {
                    val next = idx + 1
                    enrolStep.set(next)
                    UltronEvents.emitEnrolProgress(idx, 5, "Saved $idx/5. Repeat your phrase ($next of 5).")
                }
            } else {
                UltronEvents.emitEnrolProgress(idx - 1, 5, feedback)
            }
            return
        }

        // Rule 7: answer nothing until enrolment completes
        if (!db.isVoiceEnrolled()) {
            UltronLogger.security("VOICE", "Ignored audio: owner voice profile not enrolled.")
            return
        }

        // Rule 8, 9, 10: verify against owner profile BEFORE any transcription
        UltronEvents.emitState("verifying", "Checking voice")
        val check = voiceEngine.verify(pcm)
        if (!check.matched) {
            if (check.isBackgroundNoise) {
                UltronLogger.log("VOICE", "Background sound ignored.")
            } else {
                // Rule 9: exact trace string, zero speech, zero transcription, zero saved words
                UltronLogger.security("VOICE", "Voice not recognised, ignored")
            }
            UltronEvents.emitState("listening", "Owner guard active")
            return
        }

        UltronLogger.security("VOICE", "Owner voice confirmed.")
        transcribeVerifiedClip(pcm)
    }

    private fun transcribeVerifiedClip(pcm: ShortArray) {
        if (!transcribing.compareAndSet(false, true)) return

        mainHandler.post {
            try {
                if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                    transcribing.set(false)
                    UltronLogger.warn("STT", "Speech recognition service unavailable on device.")
                    return@post
                }

                speechRecognizer?.destroy()
                val sr = SpeechRecognizer.createSpeechRecognizer(this)
                speechRecognizer = sr

                var pipeWrite: ParcelFileDescriptor? = null
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                }

                // Android 13+: feed the exact verified PCM audio clip directly through a pipe
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val pipe = ParcelFileDescriptor.createPipe()
                    val readEnd = pipe[0]
                    pipeWrite = pipe[1]
                    intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readEnd)
                    intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, VoiceProfileEngine.SAMPLE_RATE)
                }

                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}

                    override fun onError(error: Int) {
                        transcribing.set(false)
                        UltronLogger.log("STT", "No command transcribed ($error).")
                        UltronEvents.emitState("listening", "")
                    }

                    override fun onResults(results: Bundle?) {
                        transcribing.set(false)
                        val text = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        if (text.isNotEmpty()) {
                            UltronEvents.emitChat("owner", text)
                            commands.processCommandAsync(text, fromVoice = true) { outcome ->
                                mainHandler.post {
                                    if (outcome.openCamera) {
                                        CameraActivity.launch(this@UltronListeningService, forQuestion = false)
                                    } else if (outcome.capturePhotoForQuestion) {
                                        CameraActivity.launch(this@UltronListeningService, forQuestion = true)
                                    }
                                    if (outcome.stopListening) {
                                        stop(this@UltronListeningService)
                                    }
                                }
                            }
                        } else {
                            UltronEvents.emitState("listening", "")
                        }
                    }
                })

                sr.startListening(intent)

                if (pipeWrite != null) {
                    val outFd = pipeWrite
                    Thread({
                        try {
                            ParcelFileDescriptor.AutoCloseOutputStream(outFd).use { stream ->
                                val buf = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                                for (sample in pcm) buf.putShort(sample)
                                stream.write(buf.array())
                                stream.flush()
                            }
                        } catch (_: Exception) {
                        }
                    }, "ultron-pcm-pipe").start()
                }
            } catch (e: Exception) {
                transcribing.set(false)
                UltronLogger.error("STT", "Recognizer failed: ${e.javaClass.simpleName}")
                UltronEvents.emitState("listening", "")
            }
        }
    }

    private fun queueWatchdogRestart(delayMs: Long) {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(
                this,
                77,
                Intent(this, ServiceRestartReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMs, pi)
        } catch (_: Exception) {
        }
    }
}
