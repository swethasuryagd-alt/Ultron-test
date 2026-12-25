package com.ultron.app

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

class SettingsActivity : AppCompatActivity() {

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private lateinit var statusView: TextView
    private lateinit var apiKeyInput: EditText
    private lateinit var secondPhoneInput: EditText
    private lateinit var modelInfoView: TextView

    private val runtimePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissionSummary()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#07070A")
        window.navigationBarColor = Color.parseColor("#07070A")

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#07070A"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(36))
        }
        scroll.addView(root)

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(16))
        }
        val backBtn = makePillButton("← Back", "#1C1C26") { finish() }
        val title = TextView(this).apply {
            text = "Ultron Settings"
            textSize = 22f
            setTextColor(Color.parseColor("#F5F6FA"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), 0, 0, 0)
        }
        header.addView(backBtn)
        header.addView(title)
        root.addView(header)

        // Gemini Key Card
        val keyCard = makeCard()
        keyCard.addView(makeSectionTitle("GEMINI API KEY"))
        apiKeyInput = EditText(this).apply {
            hint = "Paste AIza... Gemini API key"
            setHintTextColor(Color.parseColor("#6E7382"))
            setTextColor(Color.parseColor("#FFFFFF"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(UltronService.getApiKey(this@SettingsActivity))
            background = roundBg("#0F0F16", "#2E2E3E", 10)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        keyCard.addView(apiKeyInput, lpMatchWrap(top = 8))

        modelInfoView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#9FA6B8"))
            setPadding(0, dp(8), 0, dp(10))
            updateModelLabel()
        }
        keyCard.addView(modelInfoView)

        val keyBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val saveKeyBtn = makePillButton("Save Key", "#FF2A3C") {
            val k = apiKeyInput.text?.toString()?.trim().orEmpty()
            UltronService.setApiKey(this, k)
            updateModelLabel()
            toast(if (k.isEmpty()) "API key cleared." else "Gemini key saved. Cache reset.")
        }
        val testBtn = makePillButton("Discover & Test", "#222230") {
            val k = apiKeyInput.text?.toString()?.trim().orEmpty()
            if (k.isNotEmpty()) UltronService.setApiKey(this, k)
            modelInfoView.text = "Discovering models on v1beta and v1..."
            bgExecutor.execute {
                val res = Brain.ask(this, "Reply with exactly: Ultron online.", UltronService.MODE_GAME)
                runOnUiThread {
                    if (res.ok) {
                        modelInfoView.text = "Working: ${res.apiVersion}/${res.model} -> ${res.text}"
                        modelInfoView.setTextColor(Color.parseColor("#4ADE80"))
                    } else {
                        modelInfoView.text = res.error
                        modelInfoView.setTextColor(Color.parseColor("#FF6B77"))
                    }
                }
            }
        }
        keyBtnRow.addView(saveKeyBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        keyBtnRow.addView(testBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        keyCard.addView(keyBtnRow)
        root.addView(keyCard, lpMatchWrap(bottom = 14))

        // Toggles Card
        val togglesCard = makeCard()
        togglesCard.addView(makeSectionTitle("VOICE & POWER TOGGLES"))
        togglesCard.addView(makeSwitchRow("Background Listening", UltronService.isBackgroundListeningEnabled(this)) { on ->
            UltronService.setBackgroundListeningEnabled(this, on)
            if (on) UltronService.start(this, UltronService.ACTION_START)
            else UltronService.start(this, UltronService.ACTION_STOP)
        })
        togglesCard.addView(makeSwitchRow("Auto-Start on Boot", UltronService.isAutoStartOnBoot(this)) { on ->
            UltronService.setAutoStartOnBoot(this, on)
        })
        togglesCard.addView(makeSwitchRow("Battery Shutdown at 30%", UltronService.isBatteryGuardEnabled(this)) { on ->
            UltronService.setBatteryGuardEnabled(this, on)
        })
        togglesCard.addView(makeSwitchRow("Keep CPU Wake Lock", UltronService.isWakeLockEnabled(this)) { on ->
            UltronService.setWakeLockEnabled(this, on)
        })

        // Mic VAD sensitivity slider
        val curVad = UltronService.getVadThreshold(this)
        val vadLabel = TextView(this).apply {
            text = "Speech Loudness Threshold: $curVad RMS"
            textSize = 13f
            setTextColor(Color.parseColor("#D5D9E4"))
            setPadding(0, dp(12), 0, dp(4))
        }
        val vadSeek = SeekBar(this).apply {
            max = 3700 // 300..4000
            progress = (curVad - 300).coerceIn(0, 3700)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    val rms = 300 + value
                    vadLabel.text = "Speech Loudness Threshold: $rms RMS"
                    if (fromUser) UltronService.setVadThreshold(this@SettingsActivity, rms)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        togglesCard.addView(vadLabel)
        togglesCard.addView(vadSeek)
        root.addView(togglesCard, lpMatchWrap(bottom = 14))

        // Second Phone ADB Card
        val adbCard = makeCard()
        adbCard.addView(makeSectionTitle("SECOND PHONE ADB ID (TERMUX)"))
        secondPhoneInput = EditText(this).apply {
            hint = "e.g. 192.168.1.42:5555 or device serial"
            setHintTextColor(Color.parseColor("#6E7382"))
            setTextColor(Color.parseColor("#FFFFFF"))
            setText(UltronService.getSecondPhoneId(this@SettingsActivity))
            background = roundBg("#0F0F16", "#2E2E3E", 10)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        adbCard.addView(secondPhoneInput, lpMatchWrap(top = 8, bottom = 10))
        adbCard.addView(makePillButton("Save ADB Device ID", "#222230") {
            UltronService.setSecondPhoneId(this, secondPhoneInput.text?.toString().orEmpty())
            toast("Second phone ADB ID saved.")
        })
        root.addView(adbCard, lpMatchWrap(bottom = 14))

        // Permissions Card
        val permCard = makeCard()
        permCard.addView(makeSectionTitle("PERMISSIONS & SYSTEM ACCESS"))
        statusView = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#C2C8D6"))
            setPadding(0, dp(6), 0, dp(10))
        }
        permCard.addView(statusView)

        permCard.addView(makeActionRow("Grant Mic, Calls, SMS, Contacts, Camera") {
            val perms = mutableListOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.CALL_PHONE,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.SEND_SMS,
                Manifest.permission.CAMERA
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            runtimePermLauncher.launch(perms.toTypedArray())
        })
        permCard.addView(makeActionRow("Enable Accessibility (Scroll / Back / Spotify)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        permCard.addView(makeActionRow("Enable Notification Access (Friend Mode)") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        permCard.addView(makeActionRow("Allow Modify System Settings (Brightness)") {
            startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")))
        })
        permCard.addView(makeActionRow("Enable Device Admin (Screen Lock)") {
            val comp = ComponentName(this, AdminReceiver::class.java)
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, comp)
                putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Allows Ultron to lock the screen on command.")
            }
            startActivity(intent)
        })
        permCard.addView(makeActionRow("Disable Battery Optimization (Background Mic)") {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        })
        root.addView(permCard, lpMatchWrap(bottom = 14))

        refreshPermissionSummary()
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionSummary()
    }

    override fun onDestroy() {
        bgExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun updateModelLabel() {
        val m = UltronService.getWorkingModel(this)
        modelInfoView.text = if (m != null) {
            "Active remembered model: ${m.first}/${m.second}"
        } else {
            "Model: Auto-discover on v1beta & v1"
        }
        modelInfoView.setTextColor(Color.parseColor("#9FA6B8"))
    }

    private fun refreshPermissionSummary() {
        fun yesNo(ok: Boolean) = if (ok) "ON" else "OFF"
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val calls = ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val sms = ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        val writeSys = Settings.System.canWrite(this)
        val acc = UltronAccessibility.instance != null
        val notif = NotifListener.isConnected
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = dpm.isAdminActive(ComponentName(this, AdminReceiver::class.java))
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val batteryFree = pm.isIgnoringBatteryOptimizations(packageName)
        val termux = Adb.isTermuxInstalled(this)

        statusView.text = buildString {
            appendLine("• Microphone: ${yesNo(mic)}")
            appendLine("• Calls: ${yesNo(calls)}   SMS: ${yesNo(sms)}")
            appendLine("• Accessibility: ${yesNo(acc)}")
            appendLine("• Notification Listener: ${yesNo(notif)}")
            appendLine("• Modify Settings (Brightness): ${yesNo(writeSys)}")
            appendLine("• Device Admin (Lock): ${yesNo(admin)}")
            appendLine("• Battery Unrestricted: ${yesNo(batteryFree)}")
            append("• Termux Installed: ${yesNo(termux)}")
        }
    }

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundBg("#13131C", "#292938", 16)
        setPadding(dp(16), dp(14), dp(16), dp(16))
    }

    private fun makeSectionTitle(label: String): TextView = TextView(this).apply {
        text = label
        textSize = 11f
        letterSpacing = 0.12f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.parseColor("#FF4A5A"))
    }

    private fun makeSwitchRow(label: String, initial: Boolean, onChange: (Boolean) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        val tv = TextView(this).apply {
            text = label
            textSize = 14f
            setTextColor(Color.parseColor("#ECEFF7"))
        }
        val sw = Switch(this).apply {
            isChecked = initial
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }
        row.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(sw)
        return row
    }

    private fun makeActionRow(label: String, onClick: () -> Unit): View {
        return makePillButton(label, "#1E1E2A", onClick).apply {
            layoutParams = lpMatchWrap(top = 8)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isAllCaps = false
        }
    }

    private fun makePillButton(label: String, colorHex: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        setTextColor(Color.WHITE)
        background = roundBg(colorHex, "#38384A", 12)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { onClick() }
    }

    private fun roundBg(fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun lpMatchWrap(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
