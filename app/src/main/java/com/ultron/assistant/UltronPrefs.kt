package com.ultron.assistant

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

enum class UltronMode(val id: String, val label: String, val statusText: String) {
    NORMAL("normal", "Normal", "Normal mode • Ready"),
    GAME("game", "Game Mode", "Game mode • Quiet, emergencies only"),
    CLASS("class", "Class Mode", "Class mode • Text only, no speech"),
    FRIEND("friend", "Friend Mode", "Friend mode • Reads messages & drafts replies"),
    PROFESSIONAL("professional", "Professional Mode", "Professional mode • Formal & verified");

    companion object {
        fun fromId(value: String?): UltronMode {
            return values().firstOrNull { it.id.equals(value?.trim(), ignoreCase = true) } ?: NORMAL
        }
    }
}

class UltronPrefs(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("ultron_prefs", Context.MODE_PRIVATE)

    private val securePrefs: SharedPreferences by lazy {
        try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                "ultron_secure_prefs",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            // Fallback on devices with broken Keystore so the app never crashes
            appContext.getSharedPreferences("ultron_secure_fallback", Context.MODE_PRIVATE)
        }
    }

    var geminiApiKey: String
        get() = securePrefs.getString(KEY_GEMINI_API_KEY, "") ?: ""
        set(value) {
            securePrefs.edit().putString(KEY_GEMINI_API_KEY, value.trim()).apply()
        }

    // Separate encrypted slot for optional owner-entered device unlock credential (PIN/password/pattern)
    // used strictly for owner-initiated ADB unlock after voice match. NEVER used for Ultron Settings lock.
    var unlockCredentialType: String
        get() = securePrefs.getString(KEY_UNLOCK_TYPE, "pin") ?: "pin"
        set(value) {
            securePrefs.edit().putString(KEY_UNLOCK_TYPE, value.trim().lowercase()).apply()
        }

    var deviceUnlockCredential: String
        get() = securePrefs.getString(KEY_UNLOCK_CREDENTIAL, "") ?: ""
        set(value) {
            securePrefs.edit().putString(KEY_UNLOCK_CREDENTIAL, value).apply()
        }

    fun hasDeviceUnlockCredential(): Boolean = deviceUnlockCredential.isNotBlank()

    fun clearDeviceUnlockCredential() {
        securePrefs.edit().remove(KEY_UNLOCK_CREDENTIAL).apply()
    }

    var phone1AdbId: String
        get() = prefs.getString(KEY_PHONE1_ADB_ID, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_PHONE1_ADB_ID, value.trim()).apply()
        }

    var phone2AdbId: String
        get() = prefs.getString(KEY_PHONE2_ADB_ID, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_PHONE2_ADB_ID, value.trim()).apply()
        }

    var requireFingerprintForSettings: Boolean
        get() = prefs.getBoolean(KEY_REQUIRE_FINGERPRINT, true)
        set(value) {
            prefs.edit().putBoolean(KEY_REQUIRE_FINGERPRINT, value).apply()
        }

    var ownerName: String
        get() = prefs.getString(KEY_OWNER_NAME, "Surya") ?: "Surya"
        set(value) {
            val cleaned = value.trim()
            prefs.edit().putString(KEY_OWNER_NAME, if (cleaned.isEmpty()) "Surya" else cleaned).apply()
        }

    var callBusyMessage: String
        get() = prefs.getString(KEY_CALL_MESSAGE, DEFAULT_CALL_MESSAGE) ?: DEFAULT_CALL_MESSAGE
        set(value) {
            val cleaned = value.trim()
            prefs.edit().putString(KEY_CALL_MESSAGE, if (cleaned.isEmpty()) DEFAULT_CALL_MESSAGE else cleaned).apply()
        }

    var voicePitch: Float
        get() = prefs.getFloat(KEY_VOICE_PITCH, 0.78f).coerceIn(0.5f, 1.5f)
        set(value) {
            prefs.edit().putFloat(KEY_VOICE_PITCH, value.coerceIn(0.5f, 1.5f)).apply()
        }

    var voiceRate: Float
        get() = prefs.getFloat(KEY_VOICE_RATE, 0.98f).coerceIn(0.6f, 1.6f)
        set(value) {
            prefs.edit().putFloat(KEY_VOICE_RATE, value.coerceIn(0.6f, 1.6f)).apply()
        }

    var currentMode: UltronMode
        get() = UltronMode.fromId(prefs.getString(KEY_CURRENT_MODE, UltronMode.NORMAL.id))
        set(value) {
            prefs.edit().putString(KEY_CURRENT_MODE, value.id).apply()
        }

    var autoScroll: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SCROLL, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_SCROLL, value).apply()
        }

    var listeningEnabled: Boolean
        get() = prefs.getBoolean(KEY_LISTENING_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_LISTENING_ENABLED, value).apply()
        }

    var batteryPromptShown: Boolean
        get() = prefs.getBoolean(KEY_BATTERY_PROMPT_SHOWN, false)
        set(value) {
            prefs.edit().putBoolean(KEY_BATTERY_PROMPT_SHOWN, value).apply()
        }

    var lastWorkingModel: String
        get() = prefs.getString(KEY_LAST_MODEL, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_LAST_MODEL, value.trim()).apply()
        }

    var lastWorkingApiVersion: String
        get() = prefs.getString(KEY_LAST_API_VERSION, "v1beta") ?: "v1beta"
        set(value) {
            prefs.edit().putString(KEY_LAST_API_VERSION, value.trim()).apply()
        }

    var biometricFailedAttempts: Int
        get() = prefs.getInt(KEY_BIO_FAILS, 0)
        set(value) {
            prefs.edit().putInt(KEY_BIO_FAILS, value.coerceAtLeast(0)).apply()
        }

    var biometricLockoutUntilMs: Long
        get() = prefs.getLong(KEY_BIO_LOCKOUT_UNTIL, 0L)
        set(value) {
            prefs.edit().putLong(KEY_BIO_LOCKOUT_UNTIL, value).apply()
        }

    companion object {
        const val DEFAULT_CALL_MESSAGE = "Please come to the canteen"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_UNLOCK_TYPE = "device_unlock_type"
        private const val KEY_UNLOCK_CREDENTIAL = "device_unlock_credential"
        private const val KEY_PHONE1_ADB_ID = "phone1_adb_id"
        private const val KEY_PHONE2_ADB_ID = "phone2_adb_id"
        private const val KEY_REQUIRE_FINGERPRINT = "require_fingerprint_settings"
        private const val KEY_OWNER_NAME = "owner_name"
        private const val KEY_CALL_MESSAGE = "call_busy_message"
        private const val KEY_VOICE_PITCH = "voice_pitch"
        private const val KEY_VOICE_RATE = "voice_rate"
        private const val KEY_CURRENT_MODE = "current_mode"
        private const val KEY_AUTO_SCROLL = "auto_scroll"
        private const val KEY_LISTENING_ENABLED = "listening_enabled"
        private const val KEY_BATTERY_PROMPT_SHOWN = "battery_prompt_shown"
        private const val KEY_LAST_MODEL = "last_working_model"
        private const val KEY_LAST_API_VERSION = "last_working_api_version"
        private const val KEY_BIO_FAILS = "bio_failed_attempts"
        private const val KEY_BIO_LOCKOUT_UNTIL = "bio_lockout_until_ms"
    }
}
