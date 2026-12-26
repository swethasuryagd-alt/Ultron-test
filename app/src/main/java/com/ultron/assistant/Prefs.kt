package com.ultron.assistant

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private const val PREF_NAME = "ultron_prefs"

    private const val KEY_GEMINI_API_KEY = "gemini_api_key"
    private const val KEY_PHONE1_ADB_ID = "phone1_adb_id"
    private const val KEY_PHONE2_ADB_ID = "phone2_adb_id"
    private const val KEY_CALL_MESSAGE = "owner_call_message"
    private const val KEY_REQUIRE_FINGERPRINT = "require_fingerprint_settings"
    private const val KEY_FIRST_RUN_DONE = "first_run_done"
    private const val KEY_USER_STOPPED = "listening_stopped_by_user"
    private const val KEY_PREFERRED_MODEL = "preferred_gemini_model"
    private const val KEY_PREFERRED_API_VER = "preferred_gemini_api_ver"
    private const val KEY_DISCOVERED_MODELS = "discovered_gemini_models"
    private const val KEY_MODE = "ultron_mode"
    private const val KEY_VOICE_PITCH = "voice_pitch"
    private const val KEY_VOICE_RATE = "voice_rate"
    private const val KEY_AUTO_SCROLL = "auto_scroll"

    const val DEFAULT_CALL_MESSAGE = "Please come to the canteen"
    const val DEFAULT_VOICE_PITCH = 0.85f
    const val DEFAULT_VOICE_RATE = 1.04f

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getGeminiApiKey(context: Context): String =
        prefs(context).getString(KEY_GEMINI_API_KEY, "")?.trim().orEmpty()

    fun setGeminiApiKey(context: Context, value: String) {
        prefs(context).edit().putString(KEY_GEMINI_API_KEY, value.trim()).apply()
    }

    fun getPhone1AdbId(context: Context): String =
        prefs(context).getString(KEY_PHONE1_ADB_ID, "")?.trim().orEmpty()

    fun setPhone1AdbId(context: Context, value: String) {
        prefs(context).edit().putString(KEY_PHONE1_ADB_ID, value.trim()).apply()
    }

    fun getPhone2AdbId(context: Context): String =
        prefs(context).getString(KEY_PHONE2_ADB_ID, "")?.trim().orEmpty()

    fun setPhone2AdbId(context: Context, value: String) {
        prefs(context).edit().putString(KEY_PHONE2_ADB_ID, value.trim()).apply()
    }

    fun getCallMessage(context: Context): String {
        val msg = prefs(context).getString(KEY_CALL_MESSAGE, DEFAULT_CALL_MESSAGE)?.trim()
        return if (msg.isNullOrEmpty()) DEFAULT_CALL_MESSAGE else msg
    }

    fun setCallMessage(context: Context, value: String) {
        val cleaned = value.trim().ifEmpty { DEFAULT_CALL_MESSAGE }
        prefs(context).edit().putString(KEY_CALL_MESSAGE, cleaned).apply()
    }

    /** On by default (Requirement 31). */
    fun isFingerprintRequiredForSettings(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REQUIRE_FINGERPRINT, true)

    fun setFingerprintRequiredForSettings(context: Context, required: Boolean) {
        prefs(context).edit().putBoolean(KEY_REQUIRE_FINGERPRINT, required).apply()
    }

    fun isFirstRunDone(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FIRST_RUN_DONE, false)

    fun setFirstRunDone(context: Context, done: Boolean) {
        prefs(context).edit().putBoolean(KEY_FIRST_RUN_DONE, done).apply()
    }

    fun isListeningStoppedByUser(context: Context): Boolean =
        prefs(context).getBoolean(KEY_USER_STOPPED, false)

    fun setListeningStoppedByUser(context: Context, stopped: Boolean) {
        prefs(context).edit().putBoolean(KEY_USER_STOPPED, stopped).apply()
    }

    fun getPreferredModel(context: Context): String {
        val m = prefs(context).getString(KEY_PREFERRED_MODEL, "").orEmpty()
        // Never remember or reuse a 2.5 model (Google returns 404)
        return if (m.contains("2.5", ignoreCase = true)) "" else m
    }

    fun getPreferredApiVersion(context: Context): String =
        prefs(context).getString(KEY_PREFERRED_API_VER, "").orEmpty()

    fun setPreferredModel(context: Context, model: String, apiVersion: String) {
        if (model.contains("2.5", ignoreCase = true)) return
        prefs(context).edit()
            .putString(KEY_PREFERRED_MODEL, model)
            .putString(KEY_PREFERRED_API_VER, apiVersion)
            .apply()
    }

    fun getDiscoveredModelsSummary(context: Context): String =
        prefs(context).getString(KEY_DISCOVERED_MODELS, "").orEmpty()

    fun setDiscoveredModelsSummary(context: Context, summary: String) {
        prefs(context).edit().putString(KEY_DISCOVERED_MODELS, summary).apply()
    }

    fun getMode(context: Context): Events.Mode {
        val raw = prefs(context).getString(KEY_MODE, Events.Mode.NORMAL.name)
        return try {
            Events.Mode.valueOf(raw ?: Events.Mode.NORMAL.name)
        } catch (_: Exception) {
            Events.Mode.NORMAL
        }
    }

    fun setMode(context: Context, mode: Events.Mode) {
        prefs(context).edit().putString(KEY_MODE, mode.name).apply()
    }

    fun getVoicePitch(context: Context): Float =
        prefs(context).getFloat(KEY_VOICE_PITCH, DEFAULT_VOICE_PITCH).coerceIn(0.5f, 1.3f)

    fun setVoicePitch(context: Context, pitch: Float) {
        prefs(context).edit().putFloat(KEY_VOICE_PITCH, pitch.coerceIn(0.5f, 1.3f)).apply()
    }

    fun getVoiceRate(context: Context): Float =
        prefs(context).getFloat(KEY_VOICE_RATE, DEFAULT_VOICE_RATE).coerceIn(0.6f, 1.6f)

    fun setVoiceRate(context: Context, rate: Float) {
        prefs(context).edit().putFloat(KEY_VOICE_RATE, rate.coerceIn(0.6f, 1.6f)).apply()
    }

    fun isAutoScroll(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_SCROLL, true)

    fun setAutoScroll(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SCROLL, enabled).apply()
    }
}
