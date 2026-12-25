package com.ultron.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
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
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

class UltronService : Service(), TextToSpeech.OnInitListener {

    interface UiListener {
        fun onEvent(type: String, payload: JSONObject)
    }

    companion object {
        const val CHANNEL_ID = "ultron_listener_channel"
        const val NOTIF_ID = 1001

        const val ACTION_START = "com.ultron.app.ACTION_START"
        const val ACTION_STOP = "com.ultron.app.ACTION_STOP"
        const val ACTION_TOGGLE_LISTEN = "com.ultron.app.ACTION_TOGGLE_LISTEN"
        const val ACTION_SPEAK = "com.ultron.app.ACTION_SPEAK"
        const val ACTION_MODE_CHANGED = "com.ultron.app.ACTION_MODE_CHANGED"
        const val ACTION_PROCESS_TEXT = "com.ultron.app.ACTION_PROCESS_TEXT"
        const val EXTRA_TEXT = "extra_text"

        const val MODE_NORMAL = "normal"
        const val MODE_GAME = "game"
        const val MODE_CLASS = "class"
        const val MODE_FRIEND = "friend"
        const val MODE_PROFESSIONAL = "professional"

        private const val BATTERY_SHUTDOWN_LEVEL = 30
        private const val PREFS_NAME = "ultron_prefs"
        private const val KEY_API = "gemini_api_key"
        private const val KEY_MODEL = "working_model"
        private const val KEY_API_VER = "working_api_version"
        private const val KEY_MODE = "current_mode"
        private const val KEY_BG_LISTEN = "background_listening"
        private const val KEY_BOOT = "auto_start_boot"
        private const val KEY_BATTERY_GUARD = "battery_guard_30"
        private const val KEY_WAKELOCK = "wake_lock_enabled"
        private const val KEY_VAD_THRESHOLD = "vad_threshold"
        private const val KEY_SECOND_PHONE = "second_phone_id"
        private const val KEY_CHAT = "chat_history"
        private const val MAX_CHAT = 60

        private val VALID_MODES = setOf(MODE_NORMAL, MODE_GAME, MODE_CLASS, MODE_FRIEND, MODE_PROFESSIONAL)
        private val listeners = CopyOnWriteArraySet<UiListener>()

        @Volatile var instance: UltronService? = null
            private set
        @Volatile var isListening: Boolean = false
        @Volatile var isBusy: Boolean = false
        @Volatile var isAutoScrollActive: Boolean = false
        @Volatile var lastBatteryPct: Int = 100
        @Volatile var lastCharging: Boolean = false
        @Volatile var lastStatus: String = "Standby"

        fun normalizeMode(raw: String?): String {
            val k = raw?.trim()?.lowercase() ?: return MODE_NORMAL
            return if (k in VALID_MODES) k else MODE_NORMAL
        }

        fun modeLabel(mode: String): String = when (normalizeMode(mode)) {
            MODE_GAME -> "Game"
            MODE_CLASS -> "Class"
            MODE_FRIEND -> "Friend"
            MODE_PROFESSIONAL -> "Professional"
            else -> "Normal"
        }

        fun modeAllowsSpeech(mode: String): Boolean {
            val m = normalizeMode(mode)
            return m != MODE_GAME && m != MODE_CLASS
        }

        private fun prefs(context: Context): SharedPreferences =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun addListener(listener: UiListener) {
            listeners.add(listener)
        }

        fun removeListener(listener: UiListener) {
            listeners.remove(listener)
        }

        fun emit(type: String, payload: JSONObject = JSONObject()) {
            for (l in listeners) {
                try {
                    l.onEvent(type, payload)
                } catch (_: Throwable) {
                }
            }
        }

        fun getApiKey(context: Context): String =
            prefs(context).getString(KEY_API, "")?.trim().orEmpty()

        fun setApiKey(context: Context, key: String) {
            prefs(context).edit()
                .putString(KEY_API, key.trim())
                .remove(KEY_MODEL)
                .remove(KEY_API_VER)
                .apply()
            Brain.clearCache()
        }

        fun getWorkingModel(context: Context): Pair<String, String>? {
            val p = prefs(context)
            val ver = p.getString(KEY_API_VER, null)?.takeIf { it.isNotBlank() } ?: return null
            val model = p.getString(KEY_MODEL, null)?.takeIf { it.isNotBlank() } ?: return null
            return ver to model
        }

        fun setWorkingModel(context: Context, apiVersion: String, model: String) {
            prefs(context).edit()
                .putString(KEY_API_VER, apiVersion)
                .putString(KEY_MODEL, model)
                .apply()
            emit("model", JSONObject().apply {
                put("apiVersion", apiVersion)
                put("model", model)
            })
        }

        fun clearWorkingModel(context: Context) {
            prefs(context).edit().remove(KEY_MODEL).remove(KEY_API_VER).apply()
        }

        fun getMode(context: Context): String =
            normalizeMode(prefs(context).getString(KEY_MODE, MODE_NORMAL))

        fun setMode(context: Context, mode: String) {
            val m = normalizeMode(mode)
            prefs(context).edit().putString(KEY_MODE, m).apply()
            emit("mode", JSONObject().apply {
                put("mode", m)
                put("label", modeLabel(m))
                put("allowsSpeech", modeAllowsSpeech(m))
            })
        }

        fun isBackgroundListeningEnabled(context: Context): Boolean =
            prefs(context).getBoolean(KEY_BG_LISTEN, true)

        fun setBackgroundListeningEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_BG_LISTEN, enabled).apply()
        }

        fun isAutoStartOnBoot(context: Context): Boolean =
            prefs(context).getBoolean(KEY_BOOT, true)

        fun setAutoStartOnBoot(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_BOOT, enabled).apply()
        }

        fun isBatteryGuardEnabled(context: Context): Boolean =
            prefs(context).getBoolean(KEY_BATTERY_GUARD, true)

        fun setBatteryGuardEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_BATTERY_GUARD, enabled).apply()
        }

        fun isWakeLockEnabled(context: Context): Boolean =
            prefs(context).getBoolean(KEY_WAKELOCK, true)

        fun setWakeLockEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_WAKELOCK, enabled).apply()
        }

        fun getVadThreshold(context: Context): Int =
            prefs(context).getInt(KEY_VAD_THRESHOLD, 950).coerceIn(300, 5000)

        fun setVadThreshold(context: Context, value: Int) {
            prefs(context).edit().putInt(KEY_VAD_THRESHOLD, value.coerceIn(300, 5000)).apply()
        }

        fun getSecondPhoneId(context: Context): String =
            prefs(context).getString(KEY_SECOND_PHONE, "")?.trim().orEmpty()

        fun setSecondPhoneId(context: Context, deviceId: String) {
            prefs(context).edit().putString(KEY_SECOND_PHONE, deviceId.trim()).apply()
        }

        @Synchronized
        fun addChatMessage(context: Context, role: String, text: String, mode: String = getMode(context)) {
            val clean = text.trim()
            if (clean.isEmpty()) return
            val entry = JSONObject().apply {
                put("id", UUID.randomUUID().toString())
                put("role", role)
                put("text", clean)
                put("mode", normalizeMode(mode))
                put("ts", System.currentTimeMillis())
            }
            val arr = getChatHistory(context)
            arr.put(entry)
            val trimmed = JSONArray()
            val start = (arr.length() - MAX_CHAT).coerceAtLeast(0)
            for (i in start until arr.length()) {
                trimmed.put(arr.get(i))
            }
            prefs(context).edit().putString(KEY_CHAT, trimmed.toString()).apply()
            emit("chat", entry)
        }

        @Synchronized
        fun getChatHistory(context: Context): JSONArray {
            val raw = prefs(context).getString(KEY_CHAT, null) ?: return JSONArray()
            return try {
                JSONArray(raw)
            } catch (_: Exception) {
                JSONArray()
            }
        }

        @Synchronized
        fun clearChatHistory(context: Context) {
            prefs(context).edit().remove(KEY_CHAT).apply()
            emit("chat_cleared", JSONObject())
        }

        fun updateStatus(status: String, listening: Boolean = isListening, busy: Boolean = isBusy) {
            lastStatus = status
            isListening = listening
            isBusy = busy
            emit("status", JSONObject().apply {
                put("status", status)
                put("listening", listening)
                put("busy", busy)
                put("autoScroll", isAutoScrollActive)
                put("battery", lastBatteryPct)
                put("charging", lastCharging)
            })
        }

        fun updateAutoScroll(active: Boolean) {
            isAutoScrollActive = active
            emit("autoscroll", JSONObject().put("active", active))
        }

        fun buildStateSnapshot(context: Context): JSONObject {
            val mode = getMode(context)
            val modelPair = getWorkingModel(context)
            return JSONObject().apply {
                put("mode", mode)
                put("modeLabel", modeLabel(mode))
                put("allowsSpeech", modeAllowsSpeech(mode))
                put("listening", isListening)
                put("busy", isBusy)
                put("autoScroll", isAutoScrollActive)
                put("status", lastStatus)
                put("battery", lastBatteryPct)
                put("charging", lastCharging)
                put("hasKey", getApiKey(context).isNotBlank())
                put("model", modelPair?.let { "${it.first}/${it.second}" } ?: "auto")
                put("chat", getChatHistory(context))
                put("drafts", NotifListener.getDraftsJson())
                put("accessibilityOn", UltronAccessibility.instance != null)
                put("notifListenerOn", NotifListener.isConnected)
            }
        }

        fun start(context: Context, action: String = ACTION_START, text: String? = null) {
            val intent = Intent(context, UltronService::class.java).apply {
                this.action = action
                if (text != null) putExtra(EXTRA_TEXT, text)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                try {
                    context.startService(intent)
                } catch (_: Exception) {
                }
            }
        }
    }

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var ttsSpeaking = false
    @Volatile private var suppressMicUntilMs = 0L

    private val running = AtomicBoolean(false)
    private val listenEnabled = AtomicBoolean(false)
    private var recorderThread: Thread? = null
    private val worker = Executors.newSingleThreadExecutor()
    private var wakeLock: PowerManager.WakeLock? = null
    private var batteryReceiverRegistered = false
    private var batteryShutdownTriggered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_BATTERY_CHANGED) return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            if (level >= 0) {
                val pct = (level * 100) / scale
                lastBatteryPct = pct
                lastCharging = charging
                emit("battery", JSONObject().apply {
                    put("level", pct)
                    put("charging", charging)
                })
                checkBatteryShutdown(pct, charging)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        createSilentChannel()
        tts = TextToSpeech(this, this)
        registerBatteryReceiver()
        startForegroundSafe("Standby")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        when (action) {
            ACTION_STOP -> {
                stopListeningLoop()
                setBackgroundListeningEnabled(this, false)
                updateStatus("Paused", listening = false, busy = false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_LISTEN -> {
                if (listenEnabled.get()) {
                    setBackgroundListeningEnabled(this, false)
                    stopListeningLoop()
                    updateStatus("Mic paused", listening = false)
                    updateNotification("Mic paused")
                } else {
                    setBackgroundListeningEnabled(this, true)
                    ensureListeningStarted()
                }
            }
            ACTION_SPEAK -> {
                val msg = intent?.getStringExtra(EXTRA_TEXT).orEmpty()
                if (msg.isNotBlank()) speak(msg)
            }
            ACTION_MODE_CHANGED -> {
                val mode = getMode(this)
                if (!modeAllowsSpeech(mode)) {
                    stopSpeaking()
                }
                updateNotification("${modeLabel(mode)} Mode • ${if (listenEnabled.get()) "Listening" else "Standby"}")
            }
            ACTION_PROCESS_TEXT -> {
                val cmd = intent?.getStringExtra(EXTRA_TEXT).orEmpty()
                if (cmd.isNotBlank()) {
                    handleCommandAsync(cmd, fromVoice = false)
                }
            }
            else -> {
                startForegroundSafe("${modeLabel(getMode(this))} Mode")
                if (isBackgroundListeningEnabled(this)) {
                    ensureListeningStarted()
                }
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (isBackgroundListeningEnabled(this) && !batteryShutdownTriggered) {
            scheduleRestart(1500L)
            if (!listenEnabled.get()) {
                ensureListeningStarted()
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopListeningLoop()
        unregisterBatteryReceiver()
        releaseWakeLock()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        worker.shutdownNow()
        instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            tts?.language = Locale.getDefault()
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    ttsSpeaking = true
                }

                override fun onDone(utteranceId: String?) {
                    ttsSpeaking = false
                    suppressMicUntilMs = SystemClock.elapsedRealtime() + 350L
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    ttsSpeaking = false
                    suppressMicUntilMs = SystemClock.elapsedRealtime() + 250L
                }
            })
        }
    }

    fun speak(text: String, force: Boolean = false) {
        val mode = getMode(this)
        if (!force && !modeAllowsSpeech(mode)) return
        if (!ttsReady) return
        val clean = text
            .replace(Regex("[*_`#]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty()) return
        ttsSpeaking = true
        suppressMicUntilMs = SystemClock.elapsedRealtime() + 400L
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
    }

    fun stopSpeaking() {
        ttsSpeaking = false
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    fun handleCommandAsync(text: String, fromVoice: Boolean = false) {
        worker.execute {
            val mode = getMode(this)
            updateStatus(if (fromVoice) "Thinking..." else "Processing...", listening = listenEnabled.get(), busy = true)
            addChatMessage(this, "user", text, mode)
            val result = try {
                Router.handle(this, text)
            } catch (e: Exception) {
                RouteResult("Error handling command: ${e.message ?: e.javaClass.simpleName}", speak = false)
            }
            val activeMode = getMode(this)
            addChatMessage(this, "ultron", result.reply, activeMode)
            if (result.speak && modeAllowsSpeech(activeMode)) {
                speak(result.reply)
            }
            updateStatus(
                if (listenEnabled.get()) "Listening (${modeLabel(activeMode)})" else "Standby (${modeLabel(activeMode)})",
                listening = listenEnabled.get(),
                busy = false
            )
            updateNotification("${modeLabel(activeMode)} Mode • ${if (listenEnabled.get()) "Listening" else "Standby"}")
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun ensureListeningStarted() {
        if (!hasMicPermission()) {
            updateStatus("Grant mic permission in Settings", listening = false)
            updateNotification("Mic permission needed")
            return
        }
        val b = readCurrentBattery()
        if (b != null) {
            lastBatteryPct = b.first
            lastCharging = b.second
            if (checkBatteryShutdown(b.first, b.second)) return
        }
        batteryShutdownTriggered = false
        acquireWakeLockIfEnabled()
        if (listenEnabled.compareAndSet(false, true)) {
            running.set(true)
            recorderThread = Thread({ audioLoop() }, "ultron-audio-loop").apply {
                isDaemon = true
                start()
            }
            val mode = getMode(this)
            updateStatus("Listening (${modeLabel(mode)})", listening = true, busy = false)
            updateNotification("${modeLabel(mode)} Mode • Silent listening active")
        }
    }

    private fun stopListeningLoop() {
        listenEnabled.set(false)
        running.set(false)
        recorderThread?.interrupt()
        recorderThread = null
        releaseWakeLock()
    }

    @SuppressLint("MissingPermission")
    private fun audioLoop() {
        val sampleRate = Transcriber.SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(sampleRate * 2 / 5)

        val frameSamples = sampleRate / 16
        val frameBytes = frameSamples * 2
        val maxPreRollFrames = 4
        val silenceFramesToStop = 18
        val minSpeechFrames = 6
        val maxSpeechFrames = 192

        var backoffMs = 250L

        while (running.get() && listenEnabled.get()) {
            var recorder: AudioRecord? = null
            try {
                if (!hasMicPermission()) {
                    updateStatus("Mic permission revoked", listening = false)
                    break
                }

                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    recorder.release()
                    recorder = AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 2
                    )
                }
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioRecord failed to initialize")
                }

                recorder.startRecording()
                backoffMs = 250L

                val mode = getMode(this)
                updateStatus("Listening (${modeLabel(mode)})", listening = true, busy = isBusy)

                val readBuf = ByteArray(frameBytes)
                val preRoll = ArrayDeque<ByteArray>()
                val utterance = ByteArrayOutputStream()
                var inSpeech = false
                var triggerStreak = 0
                var silenceStreak = 0
                var speechFrames = 0
                var lastLevelPush = 0L

                while (running.get() && listenEnabled.get()) {
                    val read = recorder.read(readBuf, 0, frameBytes)
                    if (read < 0) {
                        throw IllegalStateException("AudioRecord read error: $read")
                    }
                    if (read == 0) continue

                    if (ttsSpeaking || SystemClock.elapsedRealtime() < suppressMicUntilMs) {
                        inSpeech = false
                        triggerStreak = 0
                        silenceStreak = 0
                        speechFrames = 0
                        utterance.reset()
                        preRoll.clear()
                        continue
                    }

                    val rms = computeRms(readBuf, read)
                    val threshold = getVadThreshold(this).toDouble()

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastLevelPush >= 100L) {
                        lastLevelPush = now
                        val norm = ((rms / 3500.0) * 100.0).toInt().coerceIn(0, 100)
                        emit("level", JSONObject().apply {
                            put("level", norm)
                            put("speaking", inSpeech)
                        })
                    }

                    val chunk = readBuf.copyOf(read)
                    if (!inSpeech) {
                        preRoll.addLast(chunk)
                        while (preRoll.size > maxPreRollFrames) preRoll.removeFirst()

                        if (rms >= threshold) {
                            triggerStreak++
                            if (triggerStreak >= 2) {
                                inSpeech = true
                                silenceStreak = 0
                                speechFrames = 0
                                utterance.reset()
                                for (p in preRoll) {
                                    utterance.write(p)
                                    speechFrames++
                                }
                                preRoll.clear()
                                emit("level", JSONObject().apply {
                                    put("level", 70)
                                    put("speaking", true)
                                })
                            }
                        } else {
                            triggerStreak = 0
                        }
                    } else {
                        utterance.write(chunk)
                        speechFrames++
                        if (rms < threshold * 0.8) {
                            silenceStreak++
                        } else {
                            silenceStreak = 0
                        }

                        if (silenceStreak >= silenceFramesToStop || speechFrames >= maxSpeechFrames) {
                            val pcm = utterance.toByteArray()
                            val capturedFrames = speechFrames
                            inSpeech = false
                            triggerStreak = 0
                            silenceStreak = 0
                            speechFrames = 0
                            utterance.reset()

                            if (capturedFrames >= minSpeechFrames) {
                                val apiKey = getApiKey(this)
                                if (apiKey.isBlank()) {
                                    updateStatus("Add Gemini key in Settings", listening = true, busy = false)
                                } else {
                                    processSpeechClip(pcm)
                                }
                            }
                        }
                    }
                }
            } catch (ie: InterruptedException) {
                break
            } catch (t: Throwable) {
                if (!running.get() || !listenEnabled.get()) break
                updateStatus("Mic recovering...", listening = false, busy = false)
                try {
                    Thread.sleep(backoffMs)
                } catch (_: InterruptedException) {
                    break
                }
                backoffMs = (backoffMs * 2).coerceAtMost(5000L)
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

    private fun processSpeechClip(pcm: ByteArray) {
        worker.execute {
            if (ttsSpeaking) return@execute
            updateStatus("Transcribing...", listening = listenEnabled.get(), busy = true)
            val tx = Transcriber.transcribePcm(this, pcm)
            if (!tx.ok) {
                addChatMessage(this, "system", "Transcription error: ${tx.error}")
                updateStatus("Transcription error", listening = listenEnabled.get(), busy = false)
                return@execute
            }
            val spoken = tx.text.trim()
            if (spoken.isBlank()) {
                val m = getMode(this)
                updateStatus("Listening (${modeLabel(m)})", listening = listenEnabled.get(), busy = false)
                return@execute
            }
            val mode = getMode(this)
            addChatMessage(this, "user", spoken, mode)
            val res = try {
                Router.handle(this, spoken)
            } catch (e: Exception) {
                RouteResult("Action error: ${e.message ?: e.javaClass.simpleName}", speak = false)
            }
            val activeMode = getMode(this)
            addChatMessage(this, "ultron", res.reply, activeMode)
            if (res.speak && modeAllowsSpeech(activeMode)) {
                speak(res.reply)
            }
            updateStatus("Listening (${modeLabel(activeMode)})", listening = listenEnabled.get(), busy = false)
        }
    }

    private fun computeRms(buffer: ByteArray, length: Int): Double {
        var sum = 0.0
        var count = 0
        var i = 0
        while (i + 1 < length) {
            val lo = buffer[i].toInt() and 0xFF
            val hi = buffer[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val signed = sample.toShort().toDouble()
            sum += signed * signed
            count++
            i += 2
        }
        return if (count == 0) 0.0 else sqrt(sum / count)
    }

    private fun checkBatteryShutdown(pct: Int, charging: Boolean): Boolean {
        if (!isBatteryGuardEnabled(this)) return false
        if (charging || pct > BATTERY_SHUTDOWN_LEVEL) return false
        if (batteryShutdownTriggered) return true
        batteryShutdownTriggered = true

        val msg = "Battery is at $pct% and not charging. Ultron is shutting down background listening to preserve power."
        addChatMessage(this, "system", msg)
        val mode = getMode(this)
        if (modeAllowsSpeech(mode)) {
            speak(msg)
        }
        stopListeningLoop()
        updateStatus("Stopped (Battery $pct%)", listening = false, busy = false)
        updateNotification("Paused: Battery at $pct%")
        stopSelf()
        return true
    }

    private fun readCurrentBattery(): Pair<Int, Boolean>? {
        return try {
            val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            if (level < 0) null else ((level * 100) / scale) to charging
        } catch (_: Exception) {
            null
        }
    }

    private fun registerBatteryReceiver() {
        if (batteryReceiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(batteryReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(batteryReceiver, filter)
        }
        batteryReceiverRegistered = true
    }

    private fun unregisterBatteryReceiver() {
        if (!batteryReceiverRegistered) return
        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: Exception) {
        }
        batteryReceiverRegistered = false
    }

    private fun acquireWakeLockIfEnabled() {
        if (!isWakeLockEnabled(this)) return
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ultron::VoiceWakeLock").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun scheduleRestart(delayMs: Long) {
        try {
            val restartIntent = Intent(applicationContext, UltronService::class.java).apply {
                action = ACTION_START
            }
            val flags = PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(applicationContext, 991, restartIntent, flags)
            } else {
                PendingIntent.getService(applicationContext, 991, restartIntent, flags)
            }
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs,
                pi
            )
        } catch (_: Exception) {
        }
    }

    private fun createSilentChannel() {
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
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val openPi = PendingIntent.getActivity(
            this, 10, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, UltronService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 11, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic_notif)
            .setContentTitle("Ultron • ${modeLabel(getMode(this))}")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    private fun startForegroundSafe(text: String) {
        val notif = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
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

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {
        }
    }
}
