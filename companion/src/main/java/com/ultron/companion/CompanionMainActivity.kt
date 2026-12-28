package com.ultron.companion

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.SecureRandom

class CompanionMainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var statusText: TextView
    private lateinit var tokenInput: EditText
    private lateinit var portInput: EditText

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updateStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_companion_main)

        prefs = openSecurePrefs()
        statusText = findViewById(R.id.comp_status)
        tokenInput = findViewById(R.id.inp_token)
        portInput = findViewById(R.id.inp_port)

        tokenInput.setText(prefs.getString("pairing_token", "").orEmpty())
        portInput.setText(prefs.getInt("port", 8765).toString())

        findViewById<Button>(R.id.btn_gen_token).setOnClickListener {
            val bytes = ByteArray(24)
            SecureRandom().nextBytes(bytes)
            val tok = Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE)
            tokenInput.setText(tok)
            prefs.edit().putString("pairing_token", tok).apply()
            Toast.makeText(this, "New token generated. Copy to Phone 1 Settings.", Toast.LENGTH_LONG).show()
        }

        findViewById<Button>(R.id.btn_grant_perms).setOnClickListener {
            val perms = mutableListOf(
                Manifest.permission.ANSWER_PHONE_CALLS,
                Manifest.permission.READ_PHONE_STATE
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            permLauncher.launch(perms.toTypedArray())
        }

        findViewById<Button>(R.id.btn_start_server).setOnClickListener {
            val tok = tokenInput.text.toString().trim()
            val port = portInput.text.toString().toIntOrNull()?.coerceIn(1024, 65535) ?: 8765
            if (tok.length < 12) {
                Toast.makeText(this, "Use a pairing token of at least 12 characters.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.edit().putString("pairing_token", tok).putInt("port", port).apply()
            val intent = Intent(this, CompanionServerService::class.java).apply {
                putExtra("token", tok)
                putExtra("port", port)
            }
            ContextCompat.startForegroundService(this, intent)
            statusText.text = "Status: Running on 127.0.0.1:$port (paired token active)"
        }

        findViewById<Button>(R.id.btn_stop_server).setOnClickListener {
            stopService(Intent(this, CompanionServerService::class.java))
            statusText.text = "Status: Stopped"
        }

        updateStatus()
    }

    private fun updateStatus() {
        val state = if (CompanionServerService.isRunning) "Running" else "Stopped"
        val port = prefs.getInt("port", 8765)
        statusText.text = "Status: $state • Port: $port"
    }

    private fun openSecurePrefs(): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(this)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                this,
                "ultron_companion_prefs",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            getSharedPreferences("ultron_companion_fallback", MODE_PRIVATE)
        }
    }
}
