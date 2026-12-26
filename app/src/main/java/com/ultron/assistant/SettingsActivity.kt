package com.ultron.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

/**
 * Ultron Settings screen.
 * - Protected by BIOMETRIC_STRONG even if launched directly via Intent or ADB.
 * - Stores: Gemini API key (+ model discovery on v1beta & v1),
 *   Phone 1 ADB ID, Phone 2 ADB ID, owner call message (default: "Please come to the canteen"),
 *   "Require fingerprint for Settings" toggle (ON by default),
 *   5-sample owner voice enrolment / re-enrolment (saved in SQLite),
 *   battery optimisation shortcut, custom dictionary management, and Accessibility/Notif shortcuts.
 */
class SettingsActivity : AppCompatActivity() {

    private var unlocked = false
    private lateinit var rootContainer: LinearLayout

    private lateinit var enrollStatusView: TextView
    private lateinit var enrollProgress: ProgressBar
    private lateinit var enrollBtn: Button
    private lateinit var reEnrollBtn: Button
    private lateinit var modelInfoView: TextView
    private lateinit var dictListView: TextView
    private lateinit var dictInput: EditText

    private val enrollmentPhrases = listOf(
        "Hey Ultron, this is my voice.",
        "Ultron, check my messages and status.",
        "Good morning Ultron, wake the phone.",
        "Ultron, what is the latest news today.",
        "Ultron, remember this is Surya speaking."
    )

    @Volatile
    private var enrollingNow = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Strict unbypassable check: voice commands, intents, and ADB cannot skip this!
        if (!Prefs.isFingerprintRequiredForSettings(this) || BiometricGate.consumeVerifiedToken()) {
            unlocked = true
            buildUi()
        } else {
            // Show blank black screen while verifying fingerprint
            setContentView(View(this).apply { setBackgroundColor(Color.parseColor("#000000")) })
            BiometricGate.promptToOpenSettings(
                activity = this,
                onAuthorized = {
                    unlocked = true
                    buildUi()
                },
                onDenied = { msg ->
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    finish()
                }
            )
        }
    }

    override fun onDestroy() {
        enrollingNow = false
        UltronService.isEnrolling.set(false)
        super.onDestroy()
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#000000"))
            isFillViewport = true
        }
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(20), dp(18), dp(36))
        }
        scroll.addView(rootContainer)
        setContentView(scroll)

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(16))
        }
        val backBtn = makeSecondaryButton("← Back").apply {
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = "Ultron Settings"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
            setPadding(dp(14), 0, 0, 0)
        }
        header.addView(backBtn)
        header.addView(title)
        rootContainer.addView(header)

        // ----- Security Section -----
        val secCard = addCard("Security — Fingerprint Lock")
        val fpSwitch = Switch(this).apply {
            text = "Require fingerprint for Settings"
            textSize = 15f
            setTextColor(Color.parseColor("#E5E7EB"))
            isChecked = Prefs.isFingerprintRequiredForSettings(this@SettingsActivity)
            setPadding(0, dp(4), 0, dp(6))
            setOnCheckedChangeListener { _, checked ->
                Prefs.setFingerprintRequiredForSettings(this@SettingsActivity, checked)
                val stateLabel = if (checked) "enabled" else "turned off"
                Toast.makeText(
                    this@SettingsActivity,
                    "Fingerprint lock for Settings $stateLabel.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        secCard.addView(fpSwitch)
        secCard.addView(makeHint("Android verifies your fingerprint using BIOMETRIC_STRONG. Ultron never stores a fingerprint or password. Voice and ADB cannot bypass this check."))

        // ----- Gemini API Section -----
        val aiCard = addCard("Gemini API & Model Discovery")
        val apiKeyInput = makeInput("Paste your Gemini API key", Prefs.getGeminiApiKey(this)).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        aiCard.addView(makeLabel("Gemini API Key"))
        aiCard.addView(apiKeyInput)

        modelInfoView = makeHint(
            Prefs.getDiscoveredModelsSummary(this).ifEmpty {
                "Tap Discover Models to scan both v1beta and v1 endpoints for your key."
            }
        )
        val discoverBtn = makeSecondaryButton("Discover Models (v1beta & v1)").apply {
            setOnClickListener {
                Prefs.setGeminiApiKey(this@SettingsActivity, apiKeyInput.text.toString())
                modelInfoView.text = "Scanning v1beta and v1…"
                Thread {
                    val (models, err) = Brain.discoverModels(this@SettingsActivity, forceRefresh = true)
                    runOnUiThread {
                        if (models.isNotEmpty()) {
                            val top = models.first()
                            modelInfoView.text =
                                "Selected fastest: ${top.name} (${top.apiVersion})\nFound ${models.size} models:\n" +
                                    models.take(8).joinToString("\n") { "• ${it.name} (${it.apiVersion})" }
                        } else {
                            modelInfoView.text = "Error: ${err ?: "No models found"}"
                        }
                    }
                }.start()
            }
        }
        aiCard.addView(discoverBtn, marginTop(8))
        aiCard.addView(modelInfoView, marginTop(6))

        // ----- Owner Voice Profile Section -----
        val voiceCard = addCard("Owner Voice Only")
        enrollStatusView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(4), 0, dp(8))
        }
        updateVoiceStatusText()
        voiceCard.addView(enrollStatusView)

        enrollProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 5
            progress = 0
            visibility = View.GONE
        }
        voiceCard.addView(enrollProgress, marginTop(4))

        val voiceBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        enrollBtn = makePrimaryButton("Enrol my voice").apply {
            setOnClickListener { startVoiceEnrollment() }
        }
        reEnrollBtn = makeSecondaryButton("Re-enrol").apply {
            setOnClickListener { startVoiceEnrollment() }
        }
        voiceBtns.addView(enrollBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        voiceBtns.addView(reEnrollBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        voiceCard.addView(voiceBtns)
        voiceCard.addView(makeHint("You will say 5 short phrases. Ultron extracts pitch, energy, and spectral features into a local SQLite database (single owner profile only) and ignores all other voices."))

        // ----- ADB Slots Section -----
        val adbCard = addCard("ADB Control (via Termux RUN_COMMAND)")
        adbCard.addView(makeLabel("Phone 1 ADB ID (phone in hand)"))
        val phone1Input = makeInput("e.g. 127.0.0.1:5555 or device serial", Prefs.getPhone1AdbId(this))
        adbCard.addView(phone1Input)

        adbCard.addView(makeLabel("Phone 2 ADB ID (other phone)"), marginTop(10))
        val phone2Input = makeInput("e.g. 192.168.1.42:5555", Prefs.getPhone2AdbId(this))
        adbCard.addView(phone2Input)
        adbCard.addView(makeHint("Ultron only controls ADB IDs saved here. Never unlocks the phone or enters passwords."))

        // ----- Phone Call Message Section -----
        val callCard = addCard("Phone Call Auto-Message")
        callCard.addView(makeLabel("Owner's saved message"))
        val callMsgInput = makeInput(Prefs.DEFAULT_CALL_MESSAGE, Prefs.getCallMessage(this))
        callCard.addView(callMsgInput)
        callCard.addView(makeHint("When you say \"Attend the call\", Ultron answers, turns on speakerphone, says: \"${CallHelper.INTRO_MESSAGE}\", then speaks this message and ends the call.\n\n${CallHelper.ROUTING_NOTE}"))

        // ----- Save Button -----
        val saveBtn = makePrimaryButton("Save Settings").apply {
            setOnClickListener {
                Prefs.setGeminiApiKey(this@SettingsActivity, apiKeyInput.text.toString())
                Prefs.setPhone1AdbId(this@SettingsActivity, phone1Input.text.toString())
                Prefs.setPhone2AdbId(this@SettingsActivity, phone2Input.text.toString())
                Prefs.setCallMessage(this@SettingsActivity, callMsgInput.text.toString())
                Toast.makeText(this@SettingsActivity, "Settings saved.", Toast.LENGTH_SHORT).show()
            }
        }
        rootContainer.addView(saveBtn, marginTop(12))

        // ----- Battery & System Services -----
        val sysCard = addCard("Background Listening & Permissions")
        val batteryBtn = makeSecondaryButton("Battery Optimisation Settings for Ultron").apply {
            setOnClickListener { openBatterySettings() }
        }
        val accBtn = makeSecondaryButton("Open Accessibility Settings (WhatsApp Send)").apply {
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        val notifBtn = makeSecondaryButton("Open Notification Listener Settings").apply {
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }
        sysCard.addView(batteryBtn)
        sysCard.addView(accBtn, marginTop(8))
        sysCard.addView(notifBtn, marginTop(8))

        // ----- Custom Dictionary -----
        val dictCard = addCard("Custom Dictionary (Names & Terms)")
        dictInput = makeInput("Add word or name", "")
        dictCard.addView(dictInput)
        val dictBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val addWordBtn = makeSecondaryButton("Add Word").apply {
            setOnClickListener {
                val w = dictInput.text.toString().trim()
                if (w.isNotEmpty()) {
                    UltronDb.get(this@SettingsActivity).addWord(w)
                    dictInput.setText("")
                    refreshDictionaryList()
                }
            }
        }
        val remWordBtn = makeSecondaryButton("Remove Word").apply {
            setOnClickListener {
                val w = dictInput.text.toString().trim()
                if (w.isNotEmpty()) {
                    UltronDb.get(this@SettingsActivity).removeWord(w)
                    dictInput.setText("")
                    refreshDictionaryList()
                }
            }
        }
        dictBtnRow.addView(addWordBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        dictBtnRow.addView(remWordBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dictCard.addView(dictBtnRow, marginTop(8))
        dictListView = makeHint("")
        dictCard.addView(dictListView, marginTop(8))
        refreshDictionaryList()
    }

    private fun refreshDictionaryList() {
        val words = UltronDb.get(this).listWords()
        dictListView.text = if (words.isEmpty()) {
            "No custom words saved yet."
        } else {
            "Saved words (${words.size}): " + words.joinToString(", ")
        }
    }

    private fun updateVoiceStatusText() {
        val p = UltronDb.get(this).getOwnerProfile()
        if (p == null) {
            enrollStatusView.text = "Status: Not enrolled. Tap \"Enrol my voice\" to lock Ultron to your voice only."
        } else {
            val dt = SimpleDateFormat("d MMM yyyy HH:mm", Locale.getDefault()).format(Date(p.updatedAt))
            enrollStatusView.text =
                "Status: Enrolled (${p.sampleCount} samples, avg pitch ${p.pitchMean.toInt()} Hz, updated $dt)."
        }
    }

    @SuppressLint("MissingPermission")
    private fun startVoiceEnrollment() {
        if (enrollingNow) return
        val hasMic = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            Toast.makeText(this, "Grant Microphone permission first.", Toast.LENGTH_LONG).show()
            return
        }

        enrollingNow = true
        UltronService.isEnrolling.set(true)
        enrollBtn.isEnabled = false
        reEnrollBtn.isEnabled = false
        enrollProgress.visibility = View.VISIBLE
        enrollProgress.progress = 0

        Thread {
            val samples = mutableListOf<VoiceProfile.Features>()
            try {
                // Allow background service recorder to release mic cleanly
                Thread.sleep(350)
                val sr = VoiceProfile.SAMPLE_RATE
                val minBuf = AudioRecord.getMinBufferSize(
                    sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                val bufSize = max(minBuf * 2, sr)
                val recordSeconds = 3
                val totalSamples = sr * recordSeconds

                for (i in 0 until 5) {
                    if (!enrollingNow) break
                    val phrase = enrollmentPhrases[i]
                    runOnUiThread {
                        enrollStatusView.text = "Sample ${i + 1}/5 — Speak now:\n\"$phrase\""
                    }

                    val pcm = ShortArray(totalSamples)
                    var recorded = 0
                    val ar = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        sr,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                    )
                    try {
                        ar.startRecording()
                        while (recorded < totalSamples && enrollingNow) {
                            val r = ar.read(pcm, recorded, totalSamples - recorded)
                            if (r > 0) recorded += r else break
                        }
                    } finally {
                        try { ar.stop() } catch (_: Exception) {}
                        ar.release()
                    }

                    val feat = VoiceProfile.extract(pcm.copyOf(recorded), sr)
                    if (feat == null) {
                        runOnUiThread {
                            enrollStatusView.text = "Sample ${i + 1}/5 was too quiet. Please speak a little louder."
                        }
                        Thread.sleep(1000)
                        // Retry by continuing loop; still collect valid samples
                    } else {
                        samples.add(feat)
                        runOnUiThread {
                            enrollProgress.progress = samples.size
                            enrollStatusView.text =
                                "Captured ${samples.size}/5 (pitch ${feat.pitchHz.toInt()} Hz). Next phrase coming…"
                        }
                        Thread.sleep(650)
                    }
                }

                if (samples.size >= 3) {
                    val profile = VoiceProfile.buildProfile(samples)
                    UltronDb.get(this).saveOwnerProfile(profile)
                    runOnUiThread {
                        updateVoiceStatusText()
                        Toast.makeText(
                            this,
                            "Owner voice profile saved (${samples.size} samples).",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else {
                    runOnUiThread {
                        enrollStatusView.text = "Enrollment incomplete (need at least 3 clear samples). Try again in a quieter room."
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    enrollStatusView.text = "Enrollment error: ${e.message}"
                }
            } finally {
                enrollingNow = false
                UltronService.isEnrolling.set(false)
                runOnUiThread {
                    enrollBtn.isEnabled = true
                    reEnrollBtn.isEnabled = true
                }
            }
        }.start()
    }

    @SuppressLint("BatteryLife")
    private fun openBatterySettings() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        try {
            val intent = if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
            }
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    // ----- UI Helpers -----

    private fun addCard(title: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0A0A0A"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#FF1E2D"))
            }
        }
        val heading = TextView(this).apply {
            text = title
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FFD400"))
            setPadding(0, 0, 0, dp(8))
        }
        card.addView(heading)
        rootContainer.addView(card, marginTop(12))
        return card
    }

    private fun makeLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(Color.parseColor("#FFD400"))
        setPadding(0, 0, 0, dp(4))
    }

    private fun makeHint(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(Color.parseColor("#CBD5E1"))
        setLineSpacing(0f, 1.25f)
    }

    private fun makeInput(hint: String, value: String): EditText = EditText(this).apply {
        this.hint = hint
        setText(value)
        setTextColor(Color.parseColor("#FFFFFF"))
        setHintTextColor(Color.parseColor("#6B7280"))
        textSize = 14f
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#111111"))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.parseColor("#B91C1C"))
        }
    }

    private fun makePrimaryButton(label: String): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.parseColor("#000000"))
        typeface = Typeface.DEFAULT_BOLD
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#FFD400"))
            cornerRadius = dp(10).toFloat()
        }
    }

    private fun makeSecondaryButton(label: String): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.parseColor("#FFD400"))
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#16080A"))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.parseColor("#FF1E2D"))
        }
    }

    private fun marginTop(dpVal: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(dpVal)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
