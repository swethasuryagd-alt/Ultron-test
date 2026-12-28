package com.ultron.assistant.data.prefs

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.SecureRandom
import android.util.Base64

/**
 * Stores sensitive settings locally with Android Keystore encryption.
 * NEVER stores fingerprint data, lock-screen PIN/password/pattern, or email passwords.
 */
class SecureStore(context: Context) {
    private val prefs: SharedPreferences

    init {
        val appCtx = context.applicationContext
        prefs = try {
            val masterKey = MasterKey.Builder(appCtx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appCtx,
                FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            // Fallback to private app prefs only if Keystore fails on an unusual device
            appCtx.getSharedPreferences("${FILE_NAME}_fallback", Context.MODE_PRIVATE)
        }
    }

    var geminiApiKey: String
        get() = prefs.getString(KEY_GEMINI_API, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_GEMINI_API, value.trim()).apply()

    var oauthAccessToken: String
        get() = prefs.getString(KEY_OAUTH_ACCESS, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_OAUTH_ACCESS, value).apply()

    var oauthRefreshToken: String
        get() = prefs.getString(KEY_OAUTH_REFRESH, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_OAUTH_REFRESH, value).apply()

    var oauthClientId: String
        get() = prefs.getString(KEY_OAUTH_CLIENT_ID, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_OAUTH_CLIENT_ID, value.trim()).apply()

    var oauthEmailAddress: String
        get() = prefs.getString(KEY_OAUTH_EMAIL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_OAUTH_EMAIL, value.trim()).apply()

    fun getPhoneAdbId(slot: Int): String =
        prefs.getString("phone_${slot}_adb_id", "").orEmpty()

    fun setPhoneAdbId(slot: Int, id: String) {
        prefs.edit().putString("phone_${slot}_adb_id", id.trim()).apply()
    }

    fun getPhoneEndpoint(slot: Int): String =
        prefs.getString("phone_${slot}_endpoint", "").orEmpty()

    fun setPhoneEndpoint(slot: Int, endpoint: String) {
        prefs.edit().putString("phone_${slot}_endpoint", endpoint.trim()).apply()
    }

    fun getPhonePairingToken(slot: Int): String =
        prefs.getString("phone_${slot}_token", "").orEmpty()

    fun setPhonePairingToken(slot: Int, token: String) {
        prefs.edit().putString("phone_${slot}_token", token.trim()).apply()
    }

    fun getOrCreatePairingToken(slot: Int): String {
        val existing = getPhonePairingToken(slot)
        if (existing.isNotEmpty()) return existing
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        val generated = Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE)
        setPhonePairingToken(slot, generated)
        return generated
    }

    var emptyKeyAnnounced: Boolean
        get() = prefs.getBoolean(KEY_EMPTY_KEY_ANNOUNCED, false)
        set(value) = prefs.edit().putBoolean(KEY_EMPTY_KEY_ANNOUNCED, value).apply()

    var busyAnnounced: Boolean
        get() = prefs.getBoolean(KEY_BUSY_ANNOUNCED, false)
        set(value) = prefs.edit().putBoolean(KEY_BUSY_ANNOUNCED, value).apply()

    fun wipeAll() {
        prefs.edit().clear().commit()
    }

    companion object {
        private const val FILE_NAME = "ultron_secure_store"
        private const val KEY_GEMINI_API = "gemini_api_key"
        private const val KEY_OAUTH_ACCESS = "oauth_access_token"
        private const val KEY_OAUTH_REFRESH = "oauth_refresh_token"
        private const val KEY_OAUTH_CLIENT_ID = "oauth_client_id"
        private const val KEY_OAUTH_EMAIL = "oauth_email_address"
        private const val KEY_EMPTY_KEY_ANNOUNCED = "empty_key_announced"
        private const val KEY_BUSY_ANNOUNCED = "busy_announced"
    }
}
