package com.ultron.assistant.system

import android.util.Base64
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

/**
 * OAuth-based Gmail helper.
 * Privacy rules:
 * - NEVER stores an email password! Uses OAuth 2.0 access token stored in EncryptedSharedPreferences.
 * - "Check my email" returns ONLY sender, subject, and date.
 * - Email body is read ONLY when the owner explicitly asks.
 * - Drafts are sent ONLY after the owner says "yes".
 */
class EmailManager(
    private val secureStore: SecureStore,
    private val trace: TraceLogger
) {
    data class EmailSummary(
        val id: String,
        val sender: String,
        val subject: String,
        val date: String,
        val snippet: String
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    @Volatile
    var latestSummary: EmailSummary? = null
        private set

    fun isConfigured(): Boolean = secureStore.oauthAccessToken.isNotBlank()

    fun setupNotice(): String =
        "Email needs a Google Cloud OAuth setup. Add an OAuth access token in Settings. Ultron never stores email passwords."

    suspend fun fetchLatestEmails(maxResults: Int = 5): Pair<Boolean, List<EmailSummary>> = withContext(Dispatchers.IO) {
        val token = secureStore.oauthAccessToken
        if (token.isBlank()) return@withContext false to emptyList()
        val listReq = Request.Builder()
            .url("https://gmail.googleapis.com/gmail/v1/users/me/messages?maxResults=$maxResults")
            .header("Authorization", "Bearer $token")
            .get()
            .build()

        try {
            val out = mutableListOf<EmailSummary>()
            client.newCall(listReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    trace.log("Action", "Gmail list HTTP ${resp.code}")
                    return@withContext false to emptyList()
                }
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("messages")
                    ?: return@withContext true to emptyList()
                for (i in 0 until arr.length()) {
                    val id = arr.getJSONObject(i).optString("id")
                    val detail = fetchMetadata(token, id)
                    if (detail != null) out.add(detail)
                }
            }
            latestSummary = out.firstOrNull()
            true to out
        } catch (e: Exception) {
            trace.log("Action", "Gmail fetch failed", errorText = e.message.orEmpty())
            false to emptyList()
        }
    }

    private fun fetchMetadata(token: String, messageId: String): EmailSummary? {
        val req = Request.Builder()
            .url("https://gmail.googleapis.com/gmail/v1/users/me/messages/$messageId?format=metadata&metadataHeaders=From&metadataHeaders=Subject&metadataHeaders=Date")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        return client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val obj = JSONObject(resp.body?.string().orEmpty())
            val headers = obj.optJSONObject("payload")?.optJSONArray("headers")
            var from = "Unknown"
            var subject = "(No subject)"
            var date = ""
            if (headers != null) {
                for (i in 0 until headers.length()) {
                    val h = headers.getJSONObject(i)
                    when (h.optString("name")) {
                        "From" -> from = h.optString("value")
                        "Subject" -> subject = h.optString("value")
                        "Date" -> date = h.optString("value")
                    }
                }
            }
            EmailSummary(messageId, from, subject, date, obj.optString("snippet", ""))
        }
    }

    suspend fun fetchEmailBody(messageId: String): String = withContext(Dispatchers.IO) {
        val token = secureStore.oauthAccessToken
        if (token.isBlank()) return@withContext setupNotice()
        val req = Request.Builder()
            .url("https://gmail.googleapis.com/gmail/v1/users/me/messages/$messageId?format=full")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext "Could not load the email body."
                val obj = JSONObject(resp.body?.string().orEmpty())
                val payload = obj.optJSONObject("payload")
                val body = extractText(payload)
                body.ifBlank { obj.optString("snippet", "The email appears empty.") }
            }
        } catch (_: Exception) {
            "Could not load the email body."
        }
    }

    suspend fun sendConfirmedEmail(to: String, subject: String, body: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val token = secureStore.oauthAccessToken
            if (token.isBlank()) return@withContext false to setupNotice()
            val mime = "To: $to\r\nSubject: $subject\r\nContent-Type: text/plain; charset=utf-8\r\n\r\n$body"
            val encoded = Base64.encodeToString(
                mime.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
            val json = JSONObject().put("raw", encoded).toString()
            val req = Request.Builder()
                .url("https://gmail.googleapis.com/gmail/v1/users/me/messages/send")
                .header("Authorization", "Bearer $token")
                .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) true to "Email sent to $to."
                    else false to "Email send failed (HTTP ${resp.code})."
                }
            } catch (e: Exception) {
                false to "Email send failed: ${e.message}"
            }
        }

    private fun extractText(payload: JSONObject?): String {
        if (payload == null) return ""
        val mime = payload.optString("mimeType")
        val data = payload.optJSONObject("body")?.optString("data").orEmpty()
        if (mime == "text/plain" && data.isNotEmpty()) {
            return try {
                String(Base64.decode(data, Base64.URL_SAFE), Charsets.UTF_8)
            } catch (_: Exception) {
                ""
            }
        }
        val parts = payload.optJSONArray("parts") ?: return ""
        for (i in 0 until parts.length()) {
            val found = extractText(parts.getJSONObject(i))
            if (found.isNotBlank()) return found
        }
        return ""
    }
}
