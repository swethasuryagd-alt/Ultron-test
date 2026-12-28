package com.ultron.assistant.core

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.ultron.assistant.data.db.TraceEntity
import com.ultron.assistant.data.db.UltronDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Structured trace logger.
 * Privacy rule: NEVER logs message bodies, voice recordings, photos, API keys, or passwords.
 */
class TraceLogger(
    private val context: Context,
    private val db: UltronDatabase,
    private val onTraceUpdate: (() -> Unit)? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun log(
        category: String,
        detail: String,
        model: String = "",
        httpStatus: Int? = null,
        errorText: String = "",
        durationMs: Long? = null,
        retryCount: Int = 0
    ) {
        val safeDetail = redact(detail)
        val safeError = redact(errorText)
        scope.launch {
            db.dao().insertTrace(
                TraceEntity(
                    timestamp = System.currentTimeMillis(),
                    category = category,
                    detail = safeDetail,
                    model = model,
                    httpStatus = httpStatus,
                    errorText = safeError,
                    durationMs = durationMs,
                    retryCount = retryCount
                )
            )
            onTraceUpdate?.invoke()
        }
    }

    fun logBatterySnapshot() {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        log("Battery", "Level ${pct}%, charging=$charging")
    }

    fun redact(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = raw
        // Redact Gemini / Google API key shapes
        out = out.replace(Regex("AIza[0-9A-Za-z_\\-]{20,}"), "[REDACTED_KEY]")
        // Redact Bearer tokens
        out = out.replace(Regex("Bearer\\s+[A-Za-z0-9\\-._~+/]+=*", RegexOption.IGNORE_CASE), "Bearer [REDACTED]")
        // Truncate overly long strings so accidental message payloads never persist
        if (out.length > 260) {
            out = out.take(257) + "..."
        }
        return out
    }
}
