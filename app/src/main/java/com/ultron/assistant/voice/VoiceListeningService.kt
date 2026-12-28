package com.ultron.assistant.voice

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.ultron.assistant.MainActivity
import com.ultron.assistant.R
import com.ultron.assistant.UltronApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Foreground microphone listener service:
 * - Adaptive loudness threshold + ~400 ms silence detection
 * - Runs owner-voice check on a short clip BEFORE any transcription (in parallel!)
 * - Non-matching audio is dropped immediately with Trace: "Voice not recognised, ignored"
 * - On-device SpeechRecognizer for short commands after owner check passes
 * - Stops cleanly on "Ultron, stop listening"
 * - Auto-restarts on recoverable errors
 */
class VoiceListeningService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var audioJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var speechRecognizer: SpeechRecognizer? = null

    @Volatile
    private var isCapturingSpeech = false

    @Volatile
    private var isRecognizerBusy = false

    @Volatile
    private var stopping = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        UltronApp.instance.traceLogger.log("Action", "Background listening service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        if (!hasMicPermission()) {
            UltronApp.instance.traceLogger.log("Security", "RECORD_AUDIO permission missing; listener stopped")
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundCompat()
        startAdaptiveAudioLoop()
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingOpen = PendingIntent.getActivity(
            this,
            10,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = Intent(this, VoiceListeningService::class.java).apply { action = ACTION_STOP }
        val pendingStop = PendingIntent.getService(
            this,
            11,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, UltronApp.CHANNEL_VOICE)
            .setContentTitle("Ultron is listening for Surya")
            .setContentText("Owner voice protection active • Say \"Ultron, stop listening\" to pause")
            .setSmallIcon(R.drawable.ic_ultron_logo)
            .setContentIntent(pendingOpen)
            .setOngoing(true)
            .addAction(0, "Stop", pendingStop)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startAdaptiveAudioLoop() {
        if (audioJob?.isActive == true) return
        audioJob = scope.launch {
            val sampleRate = SpeakerVerifier.SAMPLE_RATE
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(sampleRate / 2)

            var noiseFloor = 450.0
            val chunkSize = 1024 // ~64 ms chunks for fast response
            val readBuf = ShortArray(chunkSize)

            while (isActive && !stopping) {
                try {
                    val recorder = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf
                    )
                    if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                        recorder.release()
                        UltronApp.instance.traceLogger.log("Action", "AudioRecord init failed; retrying")
                        delay(1500)
                        continue
                    }
                    audioRecord = recorder
                    recorder.startRecording()

                    val clipBuffer = ArrayList<Short>(sampleRate * 2)
                    var silenceMs = 0L
                    var speechActive = false
                    var speechStartedAt = 0L

                    while (isActive && !stopping) {
                        val read = recorder.read(readBuf, 0, readBuf.size)
                        if (read <= 0) {
                            delay(20)
                            continue
                        }
                        if (isRecognizerBusy || isEnrolling) {
                            delay(30)
                            continue
                        }

                        val rms = UltronApp.instance.speakerVerifier.calculateRms(readBuf, read)
                        val chunkMs = (read * 1000L) / sampleRate
                        val threshold = (noiseFloor * 2.6).coerceIn(750.0, 3800.0)

                        if (!speechActive) {
                            // Slowly track ambient noise floor when idle
                            noiseFloor = (noiseFloor * 0.94) + (rms.coerceAtMost(2000.0) * 0.06)
                            if (rms > threshold) {
                                speechActive = true
                                isCapturingSpeech = true
                                speechStartedAt = System.currentTimeMillis()
                                silenceMs = 0L
                                clipBuffer.clear()
                                for (i in 0 until read) clipBuffer.add(readBuf[i])
                            }
                        } else {
                            for (i in 0 until read) clipBuffer.add(readBuf[i])
                            if (rms < threshold * 0.72) {
                                silenceMs += chunkMs
                            } else {
                                silenceMs = 0L
                            }

                            val elapsed = System.currentTimeMillis() - speechStartedAt
                            // ~400 ms silence wait OR max 1.8 s sample for fast owner-voice check
                            if (silenceMs >= 400L || elapsed >= 1800L) {
                                val snapshot = clipBuffer.toShortArray()
                                val heardAt = speechStartedAt
                                speechActive = false
                                isCapturingSpeech = false
                                clipBuffer.clear()
                                silenceMs = 0L

                                // Process clip in parallel so listening resumes immediately
                                scope.launch {
                                    verifyAndMaybeTranscribe(snapshot, heardAt)
                                }
                            }
                        }
                    }

                    recorder.stop()
                    recorder.release()
                    audioRecord = null
                } catch (e: SecurityException) {
                    UltronApp.instance.traceLogger.log("Security", "Mic access blocked: ${e.message}")
                    delay(2500)
                } catch (e: Exception) {
                    UltronApp.instance.traceLogger.log("Action", "Listener recoverable error; restarting", errorText = e.message.orEmpty())
                    try {
                        audioRecord?.release()
                    } catch (_: Exception) {
                    }
                    audioRecord = null
                    delay(1200)
                }
            }
        }
    }

    private suspend fun verifyAndMaybeTranscribe(pcm: ShortArray, heardAtMs: Long) {
        val app = UltronApp.instance
        val profile = app.database.dao().getVoiceProfile()
        val result = app.speakerVerifier.verify(pcm, profile)
        if (!result.matched) {
            app.traceLogger.log("Security", "Voice not recognised, ignored")
            app.notifyListenerState("Voice ignored (not owner)")
            return
        }

        // Owner matched! Trigger fast on-device speech recognition for the command.
        app.traceLogger.log("Security", result.reason)
        triggerOnDeviceTranscription(heardAtMs)
    }

    private fun triggerOnDeviceTranscription(heardAtMs: Long) {
        if (isRecognizerBusy || stopping) return
        isRecognizerBusy = true
        mainHandler.post {
            try {
                if (speechRecognizer == null) {
                    speechRecognizer = createBestSpeechRecognizer()
                    speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            UltronApp.instance.notifyListenerState("Listening for command...")
                        }

                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {}

                        override fun onError(error: Int) {
                            isRecognizerBusy = false
                            UltronApp.instance.notifyListenerState("Standby (owner protected)")
                        }

                        override fun onResults(results: Bundle?) {
                            isRecognizerBusy = false
                            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()?.trim().orEmpty()
                            if (text.isNotEmpty()) {
                                handleRecognizedSpeech(text, heardAtMs)
                            }
                            UltronApp.instance.notifyListenerState("Standby (owner protected)")
                        }

                        override fun onPartialResults(partialResults: Bundle?) {}
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                }

                val recIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, UltronApp.instance.voiceSpeaker.currentLanguageTag)
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 400L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 400L)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                }
                speechRecognizer?.startListening(recIntent)
            } catch (e: Exception) {
                isRecognizerBusy = false
                UltronApp.instance.traceLogger.log("Action", "SpeechRecognizer error", errorText = e.message.orEmpty())
            }
        }
    }

    private fun createBestSpeechRecognizer(): SpeechRecognizer {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        ) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
        } else {
            SpeechRecognizer.createSpeechRecognizer(this)
        }
    }

    private fun handleRecognizedSpeech(rawText: String, heardAtMs: Long) {
        val lower = rawText.lowercase(Locale.ROOT)
        if (lower.contains("ultron, stop listening") || lower.contains("ultron stop listening")) {
            UltronApp.instance.voiceSpeaker.speak("Stopping listening now, Surya.", tag = "stop")
            stopSelfCleanly()
            return
        }

        // Check wake word "Ultron" (or allow direct yes/no when awaiting confirmation)
        val hasPendingConfirm = UltronApp.instance.confirmationManager.peek() != null
        val cleaned = when {
            lower.startsWith("ultron") -> rawText.removePrefix("Ultron").removePrefix("ultron").trim(' ', ',', '.')
            lower.contains("ultron") -> rawText.substringAfter("ultron", rawText).trim(' ', ',', '.')
            hasPendingConfirm -> rawText
            else -> return // Ignore speech without wake word unless confirming a prompt
        }

        if (cleaned.isNotEmpty()) {
            UltronApp.instance.handleCommand(cleaned, source = "voice", heardAtMs = heardAtMs)
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun stopSelfCleanly() {
        stopping = true
        audioJob?.cancel()
        mainHandler.post {
            try {
                speechRecognizer?.destroy()
                speechRecognizer = null
            } catch (_: Exception) {
            }
        }
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopping = true
        isRunning = false
        audioJob?.cancel()
        scope.cancel()
        mainHandler.post {
            try {
                speechRecognizer?.destroy()
            } catch (_: Exception) {
            }
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        UltronApp.instance.notifyListenerState("Stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.ultron.assistant.action.START_LISTENING"
        const val ACTION_STOP = "com.ultron.assistant.action.STOP_LISTENING"
        const val NOTIFICATION_ID = 7001

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var isEnrolling: Boolean = false

        fun start(context: Context) {
            val intent = Intent(context, VoiceListeningService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, VoiceListeningService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        /**
         * Captures one short PCM clip (~2.2 s) strictly for local 5-sample owner voice enrolment.
         * Audio stays purely in RAM during feature extraction and is never saved or uploaded.
         */
        fun recordEnrollmentSample(durationMs: Long = 2200L): ShortArray? {
            val sampleRate = SpeakerVerifier.SAMPLE_RATE
            val totalSamples = ((sampleRate * durationMs) / 1000L).toInt()
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(sampleRate / 2)

            return try {
                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    recorder.release()
                    return null
                }
                isEnrolling = true
                recorder.startRecording()
                val out = ShortArray(totalSamples)
                var pos = 0
                while (pos < totalSamples) {
                    val read = recorder.read(out, pos, minOf(1024, totalSamples - pos))
                    if (read <= 0) break
                    pos += read
                }
                recorder.stop()
                recorder.release()
                isEnrolling = false
                if (pos < sampleRate / 2) null else out.copyOf(pos)
            } catch (_: Exception) {
                isEnrolling = false
                null
            }
        }

        fun canWorkInBackground(context: Context): Pair<Boolean, String> {
            val hasMic = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) return false to "Microphone permission not granted."
            val onDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            } else {
                SpeechRecognizer.isRecognitionAvailable(context)
            }
            val msg = if (onDevice) {
                "Background listening supported (on-device recognition available)."
            } else {
                "Foreground listening works; on-device speech pack recommended in Android settings."
            }
            return true to msg
        }
    }
}
