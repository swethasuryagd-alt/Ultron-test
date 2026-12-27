package com.ultron.assistant

import android.content.Context
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class GeminiResult(
    val ok: Boolean,
    val text: String,
    val model: String = "",
    val apiVersion: String = "",
    val httpCode: Int = 0,
    val durationMs: Long = 0L,
    val errorMessage: String = ""
)

class GeminiClient(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = UltronPrefs(appContext)
    private val db = UltronDatabaseHelper.getInstance(appContext)

    private val fastHttp = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val longAudioHttp = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun isBannedModel(modelName: String): Boolean {
        val lower = modelName.lowercase()
        return lower.contains("gemini-2.5") || lower.contains("2.5-") || lower.contains("2.5")
    }

    private fun candidateTargets(apiKey: String): List<Pair<String, String>> {
        val list = mutableListOf<Pair<String, String>>()
        val seen = mutableSetOf<String>()

        fun add(version: String, model: String) {
            val cleanModel = model.removePrefix("models/").trim()
            if (cleanModel.isEmpty() || isBannedModel(cleanModel)) return
            val key = "$version|$cleanModel"
            if (seen.add(key)) list.add(Pair(version, cleanModel))
        }

        // 1. Remembered working model first
        val remembered = prefs.lastWorkingModel
        val rememberedVer = prefs.lastWorkingApiVersion.ifBlank { "v1beta" }
        if (remembered.isNotBlank() && !isBannedModel(remembered)) {
            add(rememberedVer, remembered)
        }

        // 2. Required fast order: gemini-3.5-flash-lite, then gemini-3.5-flash across v1beta and v1
        val preferredModels = listOf("gemini-3.5-flash-lite", "gemini-3.5-flash")
        val versions = listOf("v1beta", "v1")
        for (model in preferredModels) {
            for (ver in versions) {
                add(ver, model)
            }
        }

        // 3. Dynamically discovered models from ListModels (never 2.5)
        for (ver in versions) {
            discoverModels(apiKey, ver).forEach { m -> add(ver, m) }
        }
        return list
    }

    private fun discoverModels(apiKey: String, apiVersion: String): List<String> {
        val url = "https://generativelanguage.googleapis.com/$apiVersion/models?key=$apiKey"
        val req = Request.Builder().url(url).get().build()
        return try {
            fastHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val body = resp.body?.string() ?: return emptyList()
                val arr = JSONObject(body).optJSONArray("models") ?: return emptyList()
                val result = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "").removePrefix("models/")
                    if (name.isBlank() || isBannedModel(name)) continue
                    val methods = obj.optJSONArray("supportedGenerationMethods") ?: continue
                    var supportsGen = false
                    for (j in 0 until methods.length()) {
                        if (methods.optString(j) == "generateContent") {
                            supportsGen = true
                            break
                        }
                    }
                    if (supportsGen && name.contains("gemini", ignoreCase = true)) {
                        result.add(name)
                    }
                }
                // Prefer flash/lite models for fast voice answers
                result.sortedBy {
                    when {
                        it.contains("3.5-flash-lite") -> 0
                        it.contains("3.5-flash") -> 1
                        it.contains("flash-lite") -> 2
                        it.contains("flash") -> 3
                        else -> 4
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun transcribeWav(wavBytes: ByteArray, isLongAudio: Boolean, mode: UltronMode): GeminiResult {
        val apiKey = prefs.geminiApiKey
        if (apiKey.isBlank()) {
            return GeminiResult(
                ok = false,
                text = "",
                errorMessage = "Add your Gemini key in Ultron Settings."
            )
        }

        val dictWords = db.listDictionaryWords()
        val hint = if (dictWords.isNotEmpty()) {
            " Custom names/words that may appear: ${dictWords.joinToString(", ")}."
        } else ""

        val prompt = "Transcribe the spoken command accurately. Return ONLY the plain transcript text with no quotes or explanation.$hint"
        val b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)

        val payload = JSONObject().put(
            "contents",
            JSONArray().put(
                JSONObject().put(
                    "parts",
                    JSONArray()
                        .put(JSONObject().put("text", prompt))
                        .put(
                            JSONObject().put(
                                "inlineData",
                                JSONObject()
                                    .put("mimeType", "audio/wav")
                                    .put("data", b64)
                            )
                        )
                )
            )
        ).put(
            "generationConfig",
            JSONObject()
                .put("temperature", 0.0)
                .put("maxOutputTokens", 128)
        )

        val client = if (isLongAudio) longAudioHttp else fastHttp
        return executeGenerateWithFallback(apiKey, payload, client, mode, "Transcribe")
    }

    fun askStream(
        prompt: String,
        mode: UltronMode,
        useSearch: Boolean = false,
        maxTokens: Int = 140,
        onSentence: (String) -> Unit
    ): GeminiResult {
        val apiKey = prefs.geminiApiKey
        if (apiKey.isBlank()) {
            return GeminiResult(
                ok = false,
                text = "",
                errorMessage = "Add your Gemini key in Ultron Settings."
            )
        }

        val systemInstruction = when (mode) {
            UltronMode.PROFESSIONAL ->
                "You are Ultron, a sharp male personal voice assistant for ${prefs.ownerName}. Reply formally, accurately, and concisely in 1 to 3 short sentences."
            UltronMode.FRIEND ->
                "You are Ultron, a loyal male personal assistant for ${prefs.ownerName}. Reply warmly and briefly in 1 to 2 short sentences."
            UltronMode.CLASS ->
                "You are Ultron. Give a crisp, silent text-only answer in 1 to 3 short sentences."
            UltronMode.GAME ->
                "You are Ultron in quiet game mode. Reply ultra-briefly in 1 sentence."
            UltronMode.NORMAL ->
                "You are Ultron, a crisp, fast male voice assistant for ${prefs.ownerName}. Answer briefly in 1 to 2 short sentences."
        }

        val payload = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", prompt))
                    )
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", if (mode == UltronMode.PROFESSIONAL) 0.2 else 0.4)
                    .put("maxOutputTokens", maxTokens)
            )

        if (useSearch) {
            payload.put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
        }

        val targets = candidateTargets(apiKey)
        if (targets.isEmpty()) {
            return GeminiResult(
                ok = false,
                text = "",
                errorMessage = "No compatible Gemini model is available right now."
            )
        }

        var lastCode = 0
        var lastError = "Gemini is not reachable right now."

        for ((ver, model) in targets) {
            val start = System.currentTimeMillis()
            // Try SSE streaming first so speech starts before full reply completes
            val streamRes = tryStream(apiKey, ver, model, payload, onSentence)
            val elapsed = System.currentTimeMillis() - start
            if (streamRes.ok) {
                prefs.lastWorkingModel = model
                prefs.lastWorkingApiVersion = ver
                PipelineTraceBus.log(
                    TraceCategory.ROUTE,
                    "Gemini reply streamed",
                    mode,
                    model = "$ver/$model",
                    httpCode = streamRes.httpCode,
                    durationMs = elapsed
                )
                return streamRes.copy(durationMs = elapsed)
            }
            lastCode = streamRes.httpCode
            // If google_search tool caused 400, retry without tool once on same model
            if (useSearch && streamRes.httpCode == 400) {
                val noSearchPayload = JSONObject(payload.toString()).apply { remove("tools") }
                val fallback = tryGenerateSingle(apiKey, ver, model, noSearchPayload, fastHttp)
                val fbElapsed = System.currentTimeMillis() - start
                if (fallback.ok) {
                    prefs.lastWorkingModel = model
                    prefs.lastWorkingApiVersion = ver
                    onSentence(fallback.text)
                    PipelineTraceBus.log(
                        TraceCategory.ROUTE,
                        "Gemini reply (search fallback)",
                        mode,
                        model = "$ver/$model",
                        httpCode = fallback.httpCode,
                        durationMs = fbElapsed
                    )
                    return fallback.copy(durationMs = fbElapsed)
                }
            }
            // Non-streaming fallback if SSE endpoint returned unexpected error (other than 404/401/403)
            if (streamRes.httpCode != 404 && streamRes.httpCode != 401 && streamRes.httpCode != 403) {
                val single = tryGenerateSingle(apiKey, ver, model, payload, fastHttp)
                val sElapsed = System.currentTimeMillis() - start
                if (single.ok) {
                    prefs.lastWorkingModel = model
                    prefs.lastWorkingApiVersion = ver
                    onSentence(single.text)
                    PipelineTraceBus.log(
                        TraceCategory.ROUTE,
                        "Gemini reply",
                        mode,
                        model = "$ver/$model",
                        httpCode = single.httpCode,
                        durationMs = sElapsed
                    )
                    return single.copy(durationMs = sElapsed)
                }
            }
            if (streamRes.httpCode == 401 || streamRes.httpCode == 403) {
                lastError = "Your Gemini key was rejected. Check it in Ultron Settings."
                break
            } else if (streamRes.httpCode == 429) {
                lastError = "Gemini is busy right now. Please try again in a moment."
            } else {
                lastError = "Gemini is not reachable right now."
            }
        }

        PipelineTraceBus.log(
            TraceCategory.ROUTE,
            lastError,
            mode,
            httpCode = lastCode
        )
        return GeminiResult(ok = false, text = "", httpCode = lastCode, errorMessage = lastError)
    }

    private fun executeGenerateWithFallback(
        apiKey: String,
        payload: JSONObject,
        client: OkHttpClient,
        mode: UltronMode,
        label: String
    ): GeminiResult {
        val targets = candidateTargets(apiKey)
        if (targets.isEmpty()) {
            return GeminiResult(ok = false, text = "", errorMessage = "Gemini is not reachable right now.")
        }
        var lastCode = 0
        var lastError = "Gemini is not reachable right now."

        for ((ver, model) in targets) {
            val start = System.currentTimeMillis()
            val res = tryGenerateSingle(apiKey, ver, model, payload, client)
            val elapsed = System.currentTimeMillis() - start
            if (res.ok) {
                prefs.lastWorkingModel = model
                prefs.lastWorkingApiVersion = ver
                PipelineTraceBus.log(
                    TraceCategory.ROUTE,
                    "$label OK",
                    mode,
                    model = "$ver/$model",
                    httpCode = res.httpCode,
                    durationMs = elapsed
                )
                return res.copy(durationMs = elapsed)
            }
            lastCode = res.httpCode
            if (res.httpCode == 401 || res.httpCode == 403) {
                lastError = "Your Gemini key was rejected. Check it in Ultron Settings."
                break
            }
        }
        PipelineTraceBus.log(TraceCategory.ROUTE, "$label failed: $lastError", mode, httpCode = lastCode)
        return GeminiResult(ok = false, text = "", httpCode = lastCode, errorMessage = lastError)
    }

    private fun tryGenerateSingle(
        apiKey: String,
        apiVersion: String,
        model: String,
        payload: JSONObject,
        client: OkHttpClient
    ): GeminiResult {
        val url = "https://generativelanguage.googleapis.com/$apiVersion/models/$model:generateContent?key=$apiKey"
        val req = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                val code = resp.code
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return GeminiResult(ok = false, text = "", model = model, apiVersion = apiVersion, httpCode = code)
                }
                val text = extractTextFromCandidateJson(body)
                if (text.isBlank()) {
                    GeminiResult(ok = false, text = "", model = model, apiVersion = apiVersion, httpCode = code, errorMessage = "Empty reply from Gemini.")
                } else {
                    GeminiResult(ok = true, text = text.trim(), model = model, apiVersion = apiVersion, httpCode = code)
                }
            }
        } catch (_: Exception) {
            GeminiResult(ok = false, text = "", model = model, apiVersion = apiVersion, httpCode = 0, errorMessage = "Gemini is not reachable right now.")
        }
    }

    private fun tryStream(
        apiKey: String,
        apiVersion: String,
        model: String,
        payload: JSONObject,
        onSentence: (String) -> Unit
    ): GeminiResult {
        val url = "https://generativelanguage.googleapis.com/$apiVersion/models/$model:streamGenerateContent?alt=sse&key=$apiKey"
        val req = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        return try {
            fastHttp.newCall(req).execute().use { resp ->
                val code = resp.code
                if (!resp.isSuccessful) {
                    return GeminiResult(ok = false, text = "", model = model, apiVersion = apiVersion, httpCode = code)
                }
                val stream = resp.body?.byteStream()
                    ?: return GeminiResult(ok = false, text = "", model = model, apiVersion = apiVersion, httpCode = code)

                val full = StringBuilder()
                val sentenceBuf = StringBuilder()
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val trimmed = line!!.trim()
                        if (!trimmed.startsWith("data:")) continue
                        val jsonPart = trimmed.removePrefix("data:").trim()
                        if (jsonPart.isEmpty() || jsonPart == "[DONE]") continue
                        val chunk = extractTextFromCandidateJson(jsonPart)
                        if (chunk.isNotEmpty()) {
                            full.append(chunk)
                            sentenceBuf.append(chunk)
                            // Flush as soon as a sentence boundary is reached so speech starts fast
                            val buffered = sentenceBuf.toString()
                            val cutIdx = findSentenceBreak(buffered)
                            if (cutIdx >= 0) {
                                val readySentence = buffered.substring(0, cutIdx + 1).trim()
                                sentenceBuf.delete(0, cutIdx + 1)
                                if (readySentence.isNotEmpty()) {
                                    onSentence(readySentence)
                                }
                            }
                        }
                    }
                }
                val leftover = sentenceBuf.toString().trim()
                if (leftover.isNotEmpty()) {
                    onSentence(leftover)
                }
                val finalText = full.toString().trim()
                if (finalText.isBlank()) {
                    GeminiResult(ok = false, text = "", model = model, apiVersion = apiVersion, httpCode = code)
                } else {
                    GeminiResult(ok = true, text = finalText, model = model, apiVersion = apiVersion, httpCode = code)
                }
            }
        } catch (_: Exception) {
            GeminiResult(ok = false, text = "", model = model, apiVersion = apiVersion, httpCode = 0)
        }
    }

    private fun findSentenceBreak(text: String): Int {
        if (text.length < 18) return -1
        for (i in 10 until text.length) {
            val ch = text[i]
            if (ch == '.' || ch == '!' || ch == '?' || ch == '\n') {
                return i
            }
        }
        return -1
    }

    private fun extractTextFromCandidateJson(raw: String): String {
        return try {
            val obj = JSONObject(raw)
            val candidates = obj.optJSONArray("candidates") ?: return ""
            val first = candidates.optJSONObject(0) ?: return ""
            val content = first.optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                sb.append(part.optString("text", ""))
            }
            sb.toString()
        } catch (_: Exception) {
            ""
        }
    }
}
