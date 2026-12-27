package com.ultron.assistant.ai

import com.ultron.assistant.core.UltronDatabase
import com.ultron.assistant.core.UltronEvents
import com.ultron.assistant.core.UltronLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class GeminiReply(
    val ok: Boolean,
    val text: String,
    val isBusyFailure: Boolean = false
)

/**
 * Direct HTTPS client for Gemini REST API. No third-party SDKs, no analytics.
 * Enforces privacy rules 2, 3, 4 and busy retry rules 14, 15.
 */
class GeminiClient(private val db: UltronDatabase) {

    companion object {
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
        private val MODEL_CHAIN = listOf(
            "gemini-3.5-flash",
            "gemini-2.0-flash",
            "gemini-1.5-flash",
            "gemini-1.5-flash-8b"
        )
        private val RETRY_DELAYS_MS = longArrayOf(2000L, 4000L, 8000L)
        const val BUSY_MESSAGE = "Gemini is busy right now. Try again in a minute."
    }

    /**
     * Sends ONLY the owner's question, plus at most 1-2 relevant memory lines (rule 2),
     * plus optional photo/screen text when explicitly confirmed (rule 3).
     */
    fun ask(
        question: String,
        memoryLines: List<String> = emptyList(),
        photoBase64Jpeg: String? = null,
        screenText: String? = null
    ): GeminiReply {
        val apiKey = db.getGeminiApiKey()
        if (apiKey.isEmpty()) {
            return GeminiReply(
                ok = false,
                text = "Please add your Gemini API key in Settings first."
            )
        }

        // Strict rule 2: cap memory lines at 2
        val safeMemory = memoryLines.take(2)
        val promptParts = mutableListOf<String>()
        if (safeMemory.isNotEmpty()) {
            promptParts.add("Relevant memory:\n" + safeMemory.joinToString("\n") { "- $it" })
        }
        if (!screenText.isNullOrBlank()) {
            promptParts.add("Screen text:\n${screenText.take(4000)}")
        }
        promptParts.add("Owner question: $question")
        promptParts.add("Reply concisely in full, natural spoken sentences. Do not use markdown formatting.")

        val partsJson = JSONArray()
        partsJson.put(JSONObject().put("text", promptParts.joinToString("\n\n")))
        if (!photoBase64Jpeg.isNullOrBlank()) {
            partsJson.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", photoBase64Jpeg)
                )
            )
        }

        val payload = JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put(
                            "text",
                            "You are Ultron, a private personal assistant speaking directly to one owner. Answer warmly and naturally in complete sentences, without robotic repetition or markdown symbols."
                        )
                    )
                )
            )
            put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", partsJson)))
            put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.7)
                    .put("maxOutputTokens", 320)
            )
        }

        val whatSent = buildString {
            when {
                !photoBase64Jpeg.isNullOrBlank() -> append("1 photo")
                !screenText.isNullOrBlank() -> append("screen text")
                else -> append("question only")
            }
            if (safeMemory.isNotEmpty()) {
                append(" + ${safeMemory.size} memory ${if (safeMemory.size == 1) "line" else "lines"}")
            }
        }

        // Up to 4 attempts (initial + 3 retries with 2s, 4s, 8s waits, rotating model each time)
        var lastError = ""
        for (attempt in 0..RETRY_DELAYS_MS.size) {
            val model = MODEL_CHAIN[attempt % MODEL_CHAIN.size]
            UltronLogger.log("GEMINI", "Attempt ${attempt + 1}/4 using $model ($whatSent)")

            val callResult = executePost(model, apiKey, payload.toString())
            if (callResult.first == 200) {
                val answer = extractText(callResult.second)
                db.logDataSent(model, whatSent, "ok")
                UltronEvents.emitDataSentChanged()
                return if (answer.isNotBlank()) {
                    GeminiReply(ok = true, text = answer)
                } else {
                    GeminiReply(ok = false, text = "I received an empty answer from Gemini.")
                }
            }

            val code = callResult.first
            lastError = "HTTP $code"
            db.logDataSent(model, whatSent, "error_$code")
            UltronEvents.emitDataSentChanged()

            val isBusy = code == 503 || code == 429 || code == 500 || code == 502 || code == 504 || code == -1
            if (!isBusy) {
                UltronLogger.error("GEMINI", "Non-retryable error $code from $model")
                return GeminiReply(
                    ok = false,
                    text = if (code == 400 || code == 403 || code == 401) {
                        "Gemini rejected the request. Please check your API key in Settings."
                    } else {
                        "I could not reach Gemini right now."
                    }
                )
            }

            if (attempt < RETRY_DELAYS_MS.size) {
                val waitMs = RETRY_DELAYS_MS[attempt]
                UltronLogger.warn("GEMINI", "Busy ($lastError) on $model. Waiting ${waitMs / 1000}s before next model.")
                try {
                    Thread.sleep(waitMs)
                } catch (_: InterruptedException) {
                    return GeminiReply(ok = false, text = BUSY_MESSAGE, isBusyFailure = true)
                }
            }
        }

        UltronLogger.error("GEMINI", "All retries exhausted ($lastError).")
        return GeminiReply(ok = false, text = BUSY_MESSAGE, isBusyFailure = true)
    }

    private fun executePost(model: String, apiKey: String, jsonBody: String): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("$BASE_URL/$model:generateContent?key=$apiKey")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12000
                readTimeout = 25000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(jsonBody)
                writer.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = if (stream != null) {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            } else {
                ""
            }
            Pair(code, body)
        } catch (e: Exception) {
            UltronLogger.warn("GEMINI", "Network error: ${e.javaClass.simpleName}")
            Pair(-1, e.message ?: "network error")
        } finally {
            conn?.disconnect()
        }
    }

    private fun extractText(rawJson: String): String {
        return try {
            val root = JSONObject(rawJson)
            val candidates = root.optJSONArray("candidates") ?: return ""
            if (candidates.length() == 0) return ""
            val content = candidates.getJSONObject(0).optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val t = parts.getJSONObject(i).optString("text", "")
                if (t.isNotEmpty()) sb.append(t)
            }
            sb.toString().replace("**", "").replace("*", "").trim()
        } catch (_: Exception) {
            ""
        }
    }
}
