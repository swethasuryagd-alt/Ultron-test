package com.ultron.assistant.system

import com.ultron.assistant.core.TraceLogger
import com.ultron.assistant.data.prefs.SecureStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Routes commands to Phone 1 (local in hand, default), Phone 2, or Phone 3.
 * Phone 2 & Phone 3 run the Ultron Companion App and accept ONLY HMAC-signed, allow-listed actions
 * from the owner's paired Phone 1.
 */
class PhoneRouter(
    private val secureStore: SecureStore,
    private val trace: TraceLogger
) {
    data class PhoneStatus(
        val slot: Int,
        val label: String,
        val adbId: String,
        val endpoint: String,
        val online: Boolean,
        val message: String
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val allowedActions = setOf(
        "ping", "attend_call", "end_call", "speak",
        "mute", "unmute", "screen_sleep", "screen_wake",
        "volume_up", "volume_down", "status"
    )

    fun extractTargetPhoneSlot(text: String): Int {
        val lower = text.lowercase()
        return when {
            lower.contains("phone 2") || lower.contains("second phone") -> 2
            lower.contains("phone 3") || lower.contains("third phone") -> 3
            else -> 1
        }
    }

    suspend fun testPhone(slot: Int): PhoneStatus = withContext(Dispatchers.IO) {
        if (slot == 1) {
            val shizuku = ShizukuBridge.statusSummary()
            return@withContext PhoneStatus(
                slot = 1,
                label = "Phone 1 (In Hand)",
                adbId = secureStore.getPhoneAdbId(1),
                endpoint = "local",
                online = true,
                message = "Local ready • Shizuku: $shizuku"
            )
        }
        val (ok, msg) = sendCompanionCommand(slot, "ping", "")
        PhoneStatus(
            slot = slot,
            label = "Phone $slot",
            adbId = secureStore.getPhoneAdbId(slot),
            endpoint = secureStore.getPhoneEndpoint(slot),
            online = ok,
            message = msg
        )
    }

    suspend fun sendCompanionCommand(
        slot: Int,
        action: String,
        textPayload: String = ""
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (action !in allowedActions) {
            return@withContext false to "Action not permitted by safety allow-list."
        }
        val endpoint = secureStore.getPhoneEndpoint(slot).trim().trimEnd('/')
        val token = secureStore.getPhonePairingToken(slot).trim()
        if (endpoint.isEmpty() || token.isEmpty()) {
            trace.log("Phone", "Phone $slot not paired (missing endpoint or token)")
            return@withContext false to "Phone $slot is not paired yet. Install the Ultron companion app and save its endpoint and pairing token in Settings."
        }

        val timestamp = (System.currentTimeMillis() / 1000L).toString()
        val body = JSONObject()
            .put("action", action)
            .put("text", textPayload)
            .put("ts", timestamp)
            .toString()

        val sig = signHmacSha256(token, body)
        val url = if (endpoint.startsWith("http://") || endpoint.startsWith("https://")) {
            "$endpoint/command"
        } else {
            "http://$endpoint/command"
        }

        try {
            val req = Request.Builder()
                .url(url)
                .header("X-Ultron-Timestamp", timestamp)
                .header("X-Ultron-Signature", sig)
                .post(body.toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val reply = try {
                        JSONObject(raw).optString("message", "Done on Phone $slot.")
                    } catch (_: Exception) {
                        "Done on Phone $slot."
                    }
                    trace.log("Phone", "Phone $slot $action OK (HTTP ${resp.code})")
                    true to reply
                } else {
                    trace.log("Phone", "Phone $slot $action rejected (HTTP ${resp.code})")
                    false to "Phone $slot rejected the command (HTTP ${resp.code}). Check pairing token."
                }
            }
        } catch (e: Exception) {
            trace.log("Phone", "Phone $slot unreachable", errorText = e.message.orEmpty())
            false to "Phone $slot is unreachable. Verify companion app is running and ADB forward or HTTPS endpoint is active."
        }
    }

    private fun signHmacSha256(secret: String, payload: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
