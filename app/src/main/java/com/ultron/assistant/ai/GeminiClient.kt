package com.ultron.assistant.ai

import android.util.Base64
import com.ultron.assistant.core.TraceLogger
import com.ultron.assistant.data.db.DataSentEntity
import com.ultron.assistant.data.db.UltronDatabase
import com.ultron.assistant.data.prefs.SecureStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Streaming Gemini client enforcing all Ultron rules:
 * - Models: gemini-3.5-flash-lite first, then gemini-3.5-flash (NEVER a 2.5 model).
 * - API version: v1beta first; v1 ONLY after HTTP 404.
 * - Sends only the owner's question + at most 2 relevant memory lines (never full history).
 * - Empty key speaks once: "Add your Gemini key in Ultron Settings."
 * - HTTP 503 retries after 2s, 4s, and 8s, then speaks once: "Gemini is busy right now. Try again in a minute."
 * - Streams sentences immediately via callback. Never speaks technical errors aloud.
 */
class GeminiClient(
    private val secureStore: SecureStore,
    private val db: UltronDatabase,
    private val trace: TraceLogger
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    data class GeminiResult(
        val ok: Boolean,
        val text: String,
        val modelUsed: String,
        val apiVersion: String,
        val httpStatus: Int,
        val retryCount: Int,
        val elapsedMs: Long,
        val spokenErrorMessage: String? = null
    )

    companion object {
        val MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.5-flash")
        private val RETRY_DELAYS_MS = longArrayOf(2000L, 4000L, 8000L)
        private const val SYSTEM_PROMPT =
            "You are Ultron, Surya's calm, concise personal AI assistant. Answer in 1 to 3 short spoken sentences. No markdown."
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }

    suspend fun streamQuestion(
        question: String,
        memoryLines: List<String> = emptyList(),
        onSentenceReady: (String) -> Unit
    ): GeminiResult = withContext(Dispatchers.IO) {
        val apiKey = secureStore.geminiApiKey
        if (apiKey.isBlank()) {
            val spoken = if (!secureStore.emptyKeyAnnounced) {
                secureStore.emptyKeyAnnounced = true
                "Add your Gemini key in Ultron Settings."
            } else null
            trace.log("Gemini", "Skipped request: API key empty", httpStatus = 0)
            return@withContext GeminiResult(
                ok = false,
                text = "Add your Gemini key in Ultron Settings.",
                modelUsed = "",
                apiVersion = "",
                httpStatus = 0,
                retryCount = 0,
                elapsedMs = 0,
                spokenErrorMessage = spoken
            )
        }
        secureStore.emptyKeyAnnounced = false

        val cappedMemory = memoryLines.take(2)
        val promptBuilder = StringBuilder()
        if (cappedMemory.isNotEmpty()) {
            promptBuilder.append("Context:\n")
            cappedMemory.forEach { promptBuilder.append("- ").append(it.take(120)).append('\n') }
        }
        promptBuilder.append(question.trim())

        val bodyJson = buildPayload(promptBuilder.toString(), imageBytes = null, mimeType = null, maxTokens = 240)
        executeWithFallbackAndRetry(
            bodyJson = bodyJson,
            apiKey = apiKey,
            dataSentSummary = "Question (${question.take(80)}${if (cappedMemory.isNotEmpty()) ", +${cappedMemory.size} memory" else ""})",
            streaming = true,
            onSentenceReady = onSentenceReady
        )
    }

    suspend fun askAboutImage(
        jpegBytes: ByteArray,
        question: String
    ): GeminiResult = withContext(Dispatchers.IO) {
        val apiKey = secureStore.geminiApiKey
        if (apiKey.isBlank()) {
            val spoken = if (!secureStore.emptyKeyAnnounced) {
                secureStore.emptyKeyAnnounced = true
                "Add your Gemini key in Ultron Settings."
            } else null
            trace.log("Gemini", "Skipped image request: API key empty", httpStatus = 0)
            return@withContext GeminiResult(
                ok = false,
                text = "Add your Gemini key in Ultron Settings.",
                modelUsed = "",
                apiVersion = "",
                httpStatus = 0,
                retryCount = 0,
                elapsedMs = 0,
                spokenErrorMessage = spoken
            )
        }
        secureStore.emptyKeyAnnounced = false
        val bodyJson = buildPayload(question, imageBytes = jpegBytes, mimeType = "image/jpeg", maxTokens = 240)
        executeWithFallbackAndRetry(
            bodyJson = bodyJson,
            apiKey = apiKey,
            dataSentSummary = "Owner-approved photo (${jpegBytes.size / 1024} KB): ${question.take(60)}",
            streaming = false,
            onSentenceReady = {}
        )
    }

    suspend fun extractKeyPoints(ocrText: String, userFocus: String): GeminiResult = withContext(Dispatchers.IO) {
        val apiKey = secureStore.geminiApiKey
        if (apiKey.isBlank()) {
            return@withContext GeminiResult(
                ok = false,
                text = "Add your Gemini key in Ultron Settings.",
                modelUsed = "",
                apiVersion = "",
                httpStatus = 0,
                retryCount = 0,
                elapsedMs = 0,
                spokenErrorMessage = if (!secureStore.emptyKeyAnnounced) {
                    secureStore.emptyKeyAnnounced = true
                    "Add your Gemini key in Ultron Settings."
                } else null
            )
        }
        val prompt = "From the text below, return up to 5 short key phrases separated by newlines that match: \"$userFocus\". Use exact words from the text.\n\n${ocrText.take(2500)}"
        val bodyJson = buildPayload(prompt, imageBytes = null, mimeType = null, maxTokens = 160)
        executeWithFallbackAndRetry(
            bodyJson = bodyJson,
            apiKey = apiKey,
            dataSentSummary = "Owner-approved OCR text (${ocrText.length} chars) for underlining",
            streaming = false,
            onSentenceReady = {}
        )
    }

    private fun buildPayload(
        prompt: String,
        imageBytes: ByteArray?,
        mimeType: String?,
        maxTokens: Int
    ): JSONObject {
        val parts = JSONArray()
        parts.put(JSONObject().put("text", prompt))
        if (imageBytes != null && mimeType != null) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", mimeType)
                        .put("data", Base64.encodeToString(imageBytes, Base64.NO_WRAP))
                )
            )
        }

        return JSONObject()
            .put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT)))
            )
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put(
                "generationConfig",
                JSONObject()
                    .put("maxOutputTokens", maxTokens)
                    .put("temperature", 0.4)
            )
    }

    private suspend fun executeWithFallbackAndRetry(
        bodyJson: JSONObject,
        apiKey: String,
        dataSentSummary: String,
        streaming: Boolean,
        onSentenceReady: (String) -> Unit
    ): GeminiResult {
        val overallStart = System.currentTimeMillis()
        var lastStatus = 0
        var lastModel = MODELS.first()
        var lastVersion = "v1beta"
        var lastError = ""
        var totalRetries = 0
        var saw503All = false

        for (model in MODELS) {
            lastModel = model
            val versionsToTry = mutableListOf("v1beta")
            var vIndex = 0

            while (vIndex < versionsToTry.size) {
                val version = versionsToTry[vIndex]
                lastVersion = version
                val action = if (streaming) "streamGenerateContent?alt=sse&key=$apiKey" else "generateContent?key=$apiKey"
                val url = "https://generativelanguage.googleapis.com/$version/models/$model:$action"

                var attempt = 0
                while (true) {
                    val reqStart = System.currentTimeMillis()
                    val request = Request.Builder()
                        .url(url)
                        .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
                        .build()

                    try {
                        val response = client.newCall(request).execute()
                        lastStatus = response.code
                        val elapsed = System.currentTimeMillis() - reqStart

                        if (response.isSuccessful) {
                            secureStore.busyAnnounced = false
                            val answer = if (streaming) {
                                readSseStream(response.body?.byteStream(), onSentenceReady)
                            } else {
                                extractNonStreamText(response.body?.string().orEmpty())
                            }
                            response.close()
                            val cleanAnswer = answer.trim()
                            db.dao().insertDataSent(
                                DataSentEntity(
                                    summary = dataSentSummary,
                                    model = model,
                                    status = "HTTP $lastStatus OK"
                                )
                            )
                            trace.log(
                                category = "Gemini",
                                detail = "Success ($version)",
                                model = model,
                                httpStatus = lastStatus,
                                durationMs = System.currentTimeMillis() - overallStart,
                                retryCount = totalRetries
                            )
                            return GeminiResult(
                                ok = true,
                                text = cleanAnswer.ifEmpty { "I received an empty reply." },
                                modelUsed = model,
                                apiVersion = version,
                                httpStatus = lastStatus,
                                retryCount = totalRetries,
                                elapsedMs = System.currentTimeMillis() - overallStart
                            )
                        }

                        val errBody = response.body?.string().orEmpty()
                        response.close()
                        lastError = errBody.take(180)
                        trace.log(
                            category = "Gemini",
                            detail = "Request failed ($version)",
                            model = model,
                            httpStatus = lastStatus,
                            errorText = lastError,
                            durationMs = elapsed,
                            retryCount = totalRetries
                        )

                        // v1 ONLY after a 404 from v1beta
                        if (lastStatus == 404 && version == "v1beta" && !versionsToTry.contains("v1")) {
                            versionsToTry.add("v1")
                            break
                        }

                        // HTTP 503 retry after 2, 4, 8 seconds
                        if (lastStatus == 503) {
                            saw503All = true
                            if (attempt < RETRY_DELAYS_MS.size) {
                                val waitMs = RETRY_DELAYS_MS[attempt]
                                attempt++
                                totalRetries++
                                trace.log("Gemini", "HTTP 503 retry #$attempt in ${waitMs / 1000}s", model = model, httpStatus = 503, retryCount = totalRetries)
                                delay(waitMs)
                                continue
                            }
                        }
                        break
                    } catch (e: Exception) {
                        lastError = e.message?.take(140) ?: "Network exception"
                        lastStatus = -1
                        trace.log(
                            category = "Gemini",
                            detail = "Connection error ($version)",
                            model = model,
                            httpStatus = -1,
                            errorText = lastError,
                            durationMs = System.currentTimeMillis() - reqStart,
                            retryCount = totalRetries
                        )
                        break
                    }
                }
                vIndex++
            }
        }

        db.dao().insertDataSent(
            DataSentEntity(
                summary = dataSentSummary,
                model = lastModel,
                status = "Failed (HTTP $lastStatus)"
            )
        )

        val spokenErr = if (saw503All && lastStatus == 503) {
            if (!secureStore.busyAnnounced) {
                secureStore.busyAnnounced = true
                "Gemini is busy right now. Try again in a minute."
            } else null
        } else {
            "I could not reach Gemini right now."
        }

        return GeminiResult(
            ok = false,
            text = spokenErr ?: "Gemini is busy right now. Try again in a minute.",
            modelUsed = lastModel,
            apiVersion = lastVersion,
            httpStatus = lastStatus,
            retryCount = totalRetries,
            elapsedMs = System.currentTimeMillis() - overallStart,
            spokenErrorMessage = spokenErr
        )
    }

    private fun readSseStream(
        inputStream: java.io.InputStream?,
        onSentenceReady: (String) -> Unit
    ): String {
        if (inputStream == null) return ""
        val full = StringBuilder()
        val sentenceBuf = StringBuilder()
        val reader = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8))
        reader.useLines { lines ->
            for (line in lines) {
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload.isEmpty() || payload == "[DONE]") continue
                val chunk = extractNonStreamText(payload)
                if (chunk.isNotEmpty()) {
                    full.append(chunk)
                    sentenceBuf.append(chunk)
                    // Speak immediately as soon as a sentence completes
                    val bufStr = sentenceBuf.toString()
                    val endIdx = findSentenceBoundary(bufStr)
                    if (endIdx >= 0) {
                        val ready = bufStr.substring(0, endIdx + 1).trim()
                        val rest = bufStr.substring(endIdx + 1)
                        sentenceBuf.clear()
                        sentenceBuf.append(rest)
                        if (ready.isNotEmpty()) {
                            onSentenceReady(ready)
                        }
                    }
                }
            }
        }
        val tail = sentenceBuf.toString().trim()
        if (tail.isNotEmpty()) {
            onSentenceReady(tail)
        }
        return full.toString()
    }

    private fun findSentenceBoundary(text: String): Int {
        for (i in text.indices) {
            val c = text[i]
            if ((c == '.' || c == '!' || c == '?') && i >= 12) {
                if (i == text.lastIndex || text[i + 1].isWhitespace()) {
                    return i
                }
            }
        }
        return -1
    }

    private fun extractNonStreamText(rawJson: String): String {
        return try {
            val obj = JSONObject(rawJson)
            val candidates = obj.optJSONArray("candidates") ?: return ""
            if (candidates.length() == 0) return ""
            val parts = candidates.getJSONObject(0)
                .optJSONObject("content")
                ?.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                sb.append(parts.getJSONObject(i).optString("text", ""))
            }
            sb.toString()
        } catch (_: Exception) {
            ""
        }
    }
}
