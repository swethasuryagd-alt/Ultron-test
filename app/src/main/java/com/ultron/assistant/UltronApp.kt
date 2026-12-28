package com.ultron.assistant

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.ultron.assistant.ai.GeminiClient
import com.ultron.assistant.ai.WebSearchClient
import com.ultron.assistant.core.CommandRouter
import com.ultron.assistant.core.ConfirmationManager
import com.ultron.assistant.core.TaskManager
import com.ultron.assistant.core.TraceLogger
import com.ultron.assistant.data.db.UltronDatabase
import com.ultron.assistant.data.prefs.SecureStore
import com.ultron.assistant.system.CallManager
import com.ultron.assistant.system.ContactsHelper
import com.ultron.assistant.system.DeviceController
import com.ultron.assistant.system.EmailManager
import com.ultron.assistant.system.PhoneRouter
import com.ultron.assistant.vision.CameraActivity
import com.ultron.assistant.vision.GalleryActivity
import com.ultron.assistant.voice.SpeakerVerifier
import com.ultron.assistant.voice.VoiceSpeaker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class UltronApp : Application() {

    lateinit var database: UltronDatabase
        private set
    lateinit var secureStore: SecureStore
        private set
    lateinit var traceLogger: TraceLogger
        private set
    lateinit var taskManager: TaskManager
        private set
    lateinit var voiceSpeaker: VoiceSpeaker
        private set
    lateinit var speakerVerifier: SpeakerVerifier
        private set
    lateinit var geminiClient: GeminiClient
        private set
    lateinit var searchClient: WebSearchClient
        private set
    lateinit var deviceController: DeviceController
        private set
    lateinit var phoneRouter: PhoneRouter
        private set
    lateinit var callManager: CallManager
        private set
    lateinit var contactsHelper: ContactsHelper
        private set
    lateinit var emailManager: EmailManager
        private set
    lateinit var confirmationManager: ConfirmationManager
        private set
    lateinit var commandRouter: CommandRouter
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var currentMode: String = "NORMAL"

    @Volatile
    var uiCallback: UiCallback? = null

    interface UiCallback {
        fun onChatRefresh()
        fun onTasksRefresh()
        fun onTraceRefresh()
        fun onDataChanged(section: String)
        fun onListenerState(status: String)
        fun onPendingConfirmation(prompt: String?)
        fun onRequestBiometricSettings()
        fun onOpenUrl(url: String)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannels()

        database = UltronDatabase.getInstance(this)
        secureStore = SecureStore(this)
        traceLogger = TraceLogger(this, database) {
            uiCallback?.onTraceRefresh()
        }
        taskManager = TaskManager(database, traceLogger) {
            uiCallback?.onTasksRefresh()
        }
        speakerVerifier = SpeakerVerifier()
        voiceSpeaker = VoiceSpeaker(this) { tag, ts ->
            val heard = commandRouter.lastHeardAtMs
            if (heard > 0L && (tag == "cmd" || tag == "gemini" || tag == "ack")) {
                val delta = (ts - heard).coerceAtLeast(0L)
                traceLogger.log("Action", "Hearing-to-first-speech ($tag)", durationMs = delta)
                commandRouter.lastHeardAtMs = 0L
            }
        }
        geminiClient = GeminiClient(secureStore, database, traceLogger)
        searchClient = WebSearchClient(traceLogger)
        deviceController = DeviceController(this)
        phoneRouter = PhoneRouter(secureStore, traceLogger)
        callManager = CallManager(this, voiceSpeaker)
        contactsHelper = ContactsHelper(this)
        emailManager = EmailManager(secureStore, traceLogger)
        confirmationManager = ConfirmationManager()

        commandRouter = CommandRouter(
            context = this,
            app = this,
            speaker = voiceSpeaker,
            device = deviceController,
            gemini = geminiClient,
            search = searchClient,
            phoneRouter = phoneRouter,
            callManager = callManager,
            contacts = contactsHelper,
            emailManager = emailManager,
            confirmations = confirmationManager,
            taskManager = taskManager,
            trace = traceLogger
        )

        // Restore non-sensitive speech preferences
        appScope.launch {
            database.dao().getSetting("speech_rate")?.toFloatOrNull()?.let { voiceSpeaker.speechRate = it }
            database.dao().getSetting("speech_pitch")?.toFloatOrNull()?.let { voiceSpeaker.pitch = it }
            database.dao().getSetting("speech_voice")?.let { voiceSpeaker.preferredVoiceName = it }
            database.dao().getSetting("speech_lang")?.let { voiceSpeaker.currentLanguageTag = it }
            voiceSpeaker.applyBestMaleVoice()
        }
    }

    fun handleCommand(raw: String, source: String = "text", heardAtMs: Long = System.currentTimeMillis()) {
        commandRouter.route(raw, source, heardAtMs)
    }

    fun notifyChatRefresh() = uiCallback?.onChatRefresh()
    fun notifyTasksRefresh() = uiCallback?.onTasksRefresh()
    fun notifyTraceRefresh() = uiCallback?.onTraceRefresh()
    fun notifyDataChanged(section: String) = uiCallback?.onDataChanged(section)
    fun notifyListenerState(status: String) = uiCallback?.onListenerState(status)
    fun notifyPendingConfirmation(prompt: String?) = uiCallback?.onPendingConfirmation(prompt)
    fun requestBiometricSettings() = uiCallback?.onRequestBiometricSettings()
    fun notifyAllRefreshed() {
        uiCallback?.onChatRefresh()
        uiCallback?.onTasksRefresh()
        uiCallback?.onTraceRefresh()
        uiCallback?.onDataChanged("all")
    }

    fun openExternalUrl(url: String) {
        uiCallback?.onOpenUrl(url) ?: try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
    }

    fun openCamera(mode: String = "preview") {
        val intent = Intent(this, CameraActivity::class.java).apply {
            putExtra("mode", mode)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    fun openGallery(mode: String = "browse", query: String = "table") {
        val intent = Intent(this, GalleryActivity::class.java).apply {
            putExtra("mode", mode)
            putExtra("query", query)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_VOICE,
                    getString(R.string.voice_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_REMINDERS,
                    getString(R.string.reminder_channel_name),
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
    }

    companion object {
        const val CHANNEL_VOICE = "ultron_voice_channel"
        const val CHANNEL_REMINDERS = "ultron_reminders_channel"

        lateinit var instance: UltronApp
            private set
    }
}
