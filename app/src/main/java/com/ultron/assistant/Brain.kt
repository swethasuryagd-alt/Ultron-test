package com.ultron.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fast Gemini API client:
 *  - Discovers available models from the owner's API key on BOTH v1beta and v1
 *  - Picks the fastest flash/lite model for low-latency replies
 *  - Streams SSE tokens so TTS starts speaking before the full reply finishes
 *  - Supports Google Search grounding for "What is the news"
 *  - Reports exact model, API version, and HTTP status code on every error
 */
object Brain {

    private const val BASE_URL = "https://generativelanguage.googleapis.com"
    private val API_VERSIONS = listOf("v1beta", "v1")

    data class DiscoveredModel(
        val name: String, // e.g. "gemini-2.5-flash"
        val apiVersion: String, // "v1beta" or "v1"
        val methods: Set<String>
    )

    data class BrainResult(
        val ok: Boolean,
        val text: String,
        val model: String = "",
        val apiVersion: String = "",
        val httpCode: Int = 0
    )

    @Volatile
    private var cachedModels: List<DiscoveredModel> = emptyList()

    @Volatile
    private var cachedForKey: String = ""

    /**
     * Discover generateContent-capable models on BOTH v1beta and v1 using the owner's API key.
     */
    fun discoverModels(context: Context, forceRefresh: Boolean = false): Pair<List<DiscoveredModel>, String?> {
        val key = Prefs.getGeminiApiKey(context)
        if (key.isEmpty()) {
            return emptyList<DiscoveredModel>() to "Gemini API key is missing. Add it in Ultron Settings."
        }
        if (!forceRefresh && key == cachedForKey && cachedModels.isNotEmpty()) {
            return cachedModels to null
        }

        val found = mutableListOf<DiscoveredModel>()
        val errors = mutableListOf<String>()

        for (ver in API_VERSIONS) {
            try {
                val url = URL("$BASE_URL/$ver/models?key=$key&pageSize=100")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 20_000
                }
                val code = conn.responseCode
                val body = readStream(if (code in 200..299) conn.inputStream else conn.errorStream)
                conn.disconnect()

                if (code !in 200..299) {
                    val errMsg = extractApiError(body)
                    errors.add("$ver listModels HTTP $code: $errMsg")
                    continue
                }

                val json = JSONObject(body)
                val modelsArr = json.optJSONArray("models") ?: JSONArray()
                for (i in 0 until modelsArr.length()) {
                    val m = modelsArr.optJSONObject(i) ?: continue
                    val rawName = m.optString("name", "")
                    val shortName = rawName.removePrefix("models/")
                    val methodsArr = m.optJSONArray("supportedGenerationMethods") ?: JSONArray()
                    val methods = mutableSetOf<String>()
                    for (j in 0 until methodsArr.length()) {
                        methods.add(methodsArr.optString(j))
                    }
                    if (methods.contains("generateContent") && shortName.contains("gemini", ignoreCase = true)) {
                        // Exclude embedding/tts-only/imagen/aqa models
                        if (shortName.contains("embedding", ignoreCase = true) ||
                            shortName.contains("imagen", ignoreCase = true) ||
                            shortName.contains("aqa", ignoreCase = true)
                        ) continue
                        found.add(DiscoveredModel(shortName, ver, methods))
                    }
                }
            } catch (e: Exception) {
                errors.add("$ver listModels error: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        val sorted = sortFastestFirst(found)
        if (sorted.isNotEmpty()) {
            cachedModels = sorted
            cachedForKey = key
            val best = sorted.first()
            Prefs.setPreferredModel(context, best.name, best.apiVersion)
            val summary = sorted.take(10).joinToString(", ") { "${it.name} (${it.apiVersion})" }
            Prefs.setDiscoveredModelsSummary(context, summary)
            return sorted to null
        }

        val errText = if (errors.isNotEmpty()) errors.joinToString(" | ")
        else "No generateContent Gemini models found for this API key on v1beta or v1."
        return emptyList<DiscoveredModel>() to errText
    }

    /** Pick fastest models first for quick voice replies. */
    private fun sortFastestFirst(models: List<DiscoveredModel>): List<DiscoveredModel> {
        fun rank(m: DiscoveredModel): Int {
            val n = m.name.lowercase()
            val base = when {
                n == "gemini-2.5-flash-lite" -> 1
                n.startsWith("gemini-2.5-flash-lite") -> 2
                n == "gemini-2.0-flash-lite" -> 3
                n.startsWith("gemini-2.0-flash-lite") -> 4
                n == "gemini-2.5-flash" -> 5
                n.startsWith("gemini-2.5-flash") && !n.contains("thinking") -> 6
                n == "gemini-2.0-flash" -> 7
                n.startsWith("gemini-2.0-flash") -> 8
                n.contains("flash-lite") -> 9
                n.contains("flash") && !n.contains("thinking") && !n.contains("image") && !n.contains("audio") -> 10
                n.contains("flash") -> 12
                n.contains("pro") -> 20
                else -> 30
            }
            // Prefer v1beta slightly for newest features (search grounding, inline audio)
            val verBonus = if (m.apiVersion == "v1beta") 0 else 1
            return base * 10 + verBonus
        }
        return models.distinctBy { "${it.apiVersion}:${it.name}" }.sortedBy { rank(it) }
    }

    /** Return ordered candidate models (audio-capable or fast general text). */
    fun getCandidateModels(context: Context): Pair<List<DiscoveredModel>, String?> {
        val (models, err) = discoverModels(context)
        if (models.isEmpty()) return emptyList<DiscoveredModel>() to err
        return models to null
    }

    /**
     * Fast streaming reply: calls onSentence as soon as each sentence/clause completes
     * so Ultron begins speaking before the full response arrives.
     */
    fun askStreaming(
        context: Context,
        prompt: String,
        onDelta: (String) -> Unit,
        onSentence: (String) -> Unit
    ): BrainResult {
        val key = Prefs.getGeminiApiKey(context)
        if (key.isEmpty()) {
            return BrainResult(false, "Gemini API key is not set. Add it in Ultron Settings.")
        }

        val (models, err) = getCandidateModels(context)
        if (models.isEmpty()) {
            return BrainResult(false, err ?: "No Gemini models available.")
        }

        val dictWords = UltronDb.get(context).listWords()
        val dictHint = if (dictWords.isNotEmpty()) {
            " Custom names/terms to spell accurately: ${dictWords.joinToString(", ")}."
        } else ""

        val systemText =
            "You are Ultron, Surya's concise male personal voice assistant. Reply in 1-3 short plain sentences suitable for speech. No markdown, bullets, or emojis. Never claim to unlock the phone.$dictHint"

        val triedErrors = mutableListOf<String>()

        for (candidate in models.take(4)) {
            val urlStr = "$BASE_URL/${candidate.apiVersion}/models/${candidate.name}:streamGenerateContent?alt=sse&key=$key"
            var conn: HttpURLConnection? = null
            try {
                val body = JSONObject().apply {
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                    }))
                    put("generationConfig", JSONObject().apply {
                        put("temperature", 0.5)
                        put("maxOutputTokens", 220)
                    })
                    if (candidate.apiVersion == "v1beta") {
                        put("systemInstruction", JSONObject().apply {
                            put("parts", JSONArray().put(JSONObject().put("text", systemText)))
                        })
                    }
                }
                if (candidate.apiVersion == "v1") {
                    // v1 may not accept systemInstruction on all models; prepend concisely
                    body.getJSONArray("contents").getJSONObject(0)
                        .getJSONArray("parts").getJSONObject(0)
                        .put("text", "$systemText\n\nUser: $prompt")
                }

                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 15_000
                    readTimeout = 45_000
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                    it.write(body.toString())
                    it.flush()
                }

                val code = conn.responseCode
                if (code !in 200..299) {
                    val errBody = readStream(conn.errorStream)
                    val msg = extractApiError(errBody)
                    triedErrors.add("${candidate.name} (${candidate.apiVersion}) HTTP $code: $msg")
                    conn.disconnect()
                    continue
                }

                val fullText = StringBuilder()
                val sentenceBuf = StringBuilder()
                BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) {
                        val l = line?.trim().orEmpty()
                        if (!l.startsWith("data:")) continue
                        val payload = l.removePrefix("data:").trim()
                        if (payload.isEmpty() || payload == "[DONE]") continue
                        val chunkText = extractCandidateText(payload)
                        if (chunkText.isEmpty()) continue
                        fullText.append(chunkText)
                        sentenceBuf.append(chunkText)
                        onDelta(chunkText)

                        // Flush completed sentences immediately so TTS speaks fast!
                        val flush = popCompletedSentence(sentenceBuf)
                        if (flush != null) {
                            onSentence(flush)
                        }
                    }
                }
                conn.disconnect()

                val leftover = sentenceBuf.toString().trim()
                if (leftover.isNotEmpty()) {
                    onSentence(leftover)
                }

                val finalReply = fullText.toString().trim()
                if (finalReply.isNotEmpty()) {
                    return BrainResult(true, finalReply, candidate.name, candidate.apiVersion, code)
                }
                triedErrors.add("${candidate.name} (${candidate.apiVersion}) HTTP $code: empty reply")
            } catch (e: Exception) {
                triedErrors.add("${candidate.name} (${candidate.apiVersion}) error: ${e.message ?: e.javaClass.simpleName}")
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }

        return BrainResult(
            false,
            "Gemini error: ${triedErrors.joinToString(" | ")}"
        )
    }

    /**
     * Get top 3 current news items using Gemini with Google Search grounding.
     */
    fun fetchNews(
        context: Context,
        onSentence: (String) -> Unit
    ): BrainResult {
        val key = Prefs.getGeminiApiKey(context)
        if (key.isEmpty()) {
            return BrainResult(false, "Gemini API key is not set. Add it in Ultron Settings.")
        }
        val (models, err) = getCandidateModels(context)
        if (models.isEmpty()) return BrainResult(false, err ?: "No Gemini models available.")

        // Prefer v1beta models for Google Search grounding
        val ordered = models.sortedByDescending { it.apiVersion == "v1beta" }.take(4)
        val prompt =
            "Search the web for today's top 3 major news headlines (focus on India and world news). Speak them in 3 very short plain sentences, numbered 1, 2, 3. No markdown or URLs."

        val errors = mutableListOf<String>()
        for (candidate in ordered) {
            // Try google_search tool first (Gemini 2.x), then google_search_retrieval (older)
            val toolVariants = if (candidate.apiVersion == "v1beta") {
                listOf("google_search", "google_search_retrieval")
            } else {
                listOf("none")
            }
            for (toolName in toolVariants) {
                var conn: HttpURLConnection? = null
                try {
                    val urlStr = "$BASE_URL/${candidate.apiVersion}/models/${candidate.name}:generateContent?key=$key"
                    val body = JSONObject().apply {
                        put("contents", JSONArray().put(JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                        }))
                        put("generationConfig", JSONObject().apply {
                            put("temperature", 0.3)
                            put("maxOutputTokens", 280)
                        })
                        if (toolName == "google_search") {
                            put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                        } else if (toolName == "google_search_retrieval") {
                            put("tools", JSONArray().put(JSONObject().put("google_search_retrieval", JSONObject())))
                        }
                    }
                    conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 20_000
                        readTimeout = 45_000
                        setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    }
                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                        it.write(body.toString())
                        it.flush()
                    }
                    val code = conn.responseCode
                    val resp = readStream(if (code in 200..299) conn.inputStream else conn.errorStream)
                    conn.disconnect()
                    if (code !in 200..299) {
                        errors.add("${candidate.name} (${candidate.apiVersion}, $toolName) HTTP $code: ${extractApiError(resp)}")
                        continue
                    }
                    val text = extractCandidateText(resp).trim()
                    if (text.isNotEmpty()) {
                        splitSentences(text).forEach { onSentence(it) }
                        return BrainResult(true, text, candidate.name, candidate.apiVersion, code)
                    }
                } catch (e: Exception) {
                    errors.add("${candidate.name} (${candidate.apiVersion}) error: ${e.message ?: e.javaClass.simpleName}")
                    try { conn?.disconnect() } catch (_: Exception) {}
                }
            }
        }
        return BrainResult(false, "Gemini news error: ${errors.joinToString(" | ")}")
    }

    /** Non-streaming JSON helper for audio transcription or structured parsing. */
    fun generateWithInlineAudio(
        context: Context,
        prompt: String,
        wavBase64: String,
        connectTimeoutMs: Int = 25_000,
        readTimeoutMs: Int = 90_000
    ): BrainResult {
        val key = Prefs.getGeminiApiKey(context)
        if (key.isEmpty()) {
            return BrainResult(false, "Gemini API key is missing. Add it in Ultron Settings.")
        }
        val (models, err) = getCandidateModels(context)
        if (models.isEmpty()) return BrainResult(false, err ?: "No Gemini models available.")

        val errors = mutableListOf<String>()
        for (candidate in models.take(4)) {
            var conn: HttpURLConnection? = null
            try {
                val urlStr = "$BASE_URL/${candidate.apiVersion}/models/${candidate.name}:generateContent?key=$key"
                val parts = JSONArray()
                    .put(JSONObject().put("text", prompt))
                    .put(
                        JSONObject().put(
                            "inline_data",
                            JSONObject()
                                .put("mime_type", "audio/wav")
                                .put("data", wavBase64)
                        )
                    )
                val body = JSONObject().apply {
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", parts)
                    }))
                    put("generationConfig", JSONObject().apply {
                        put("temperature", 0.0)
                        put("maxOutputTokens", 300)
                    })
                }
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                    it.write(body.toString())
                    it.flush()
                }
                val code = conn.responseCode
                val resp = readStream(if (code in 200..299) conn.inputStream else conn.errorStream)
                conn.disconnect()
                if (code !in 200..299) {
                    errors.add("${candidate.name} (${candidate.apiVersion}) HTTP $code: ${extractApiError(resp)}")
                    continue
                }
                val text = extractCandidateText(resp).trim()
                return BrainResult(true, text, candidate.name, candidate.apiVersion, code)
            } catch (e: Exception) {
                errors.add("${candidate.name} (${candidate.apiVersion}) error: ${e.message ?: e.javaClass.simpleName}")
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
        return BrainResult(false, "Transcription failed: ${errors.joinToString(" | ")}")
    }

    private fun popCompletedSentence(buf: StringBuilder): String? {
        val text = buf.toString()
        val endIdx = text.indexOfAny(charArrayOf('.', '!', '?', '\n'))
        if (endIdx >= 10 || (endIdx >= 0 && text.length > 45)) {
            val sentence = text.substring(0, endIdx + 1).trim()
            buf.delete(0, endIdx + 1)
            return sentence.ifEmpty { null }
        }
        // Also flush on comma/semicolon for super-snappy start if buffer gets long
        if (text.length > 75) {
            val comma = text.indexOfAny(charArrayOf(',', ';', ':'), startIndex = 30)
            if (comma > 0) {
                val clause = text.substring(0, comma + 1).trim()
                buf.delete(0, comma + 1)
                return clause.ifEmpty { null }
            }
        }
        return null
    }

    private fun splitSentences(text: String): List<String> =
        text.split(Regex("(?<=[.!?\\n])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun extractCandidateText(jsonStr: String): String {
        return try {
            val root = JSONObject(jsonStr)
            val candidates = root.optJSONArray("candidates") ?: return ""
            if (candidates.length() == 0) return ""
            val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                sb.append(parts.optJSONObject(i)?.optString("text", "").orEmpty())
            }
            sb.toString()
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractApiError(body: String): String = try {
        val err = JSONObject(body).optJSONObject("error")
        err?.optString("message")?.ifEmpty { body.take(180) } ?: body.take(180)
    } catch (_: Exception) {
        body.take(180).ifEmpty { "Unknown API error" }
    }

    private fun readStream(stream: java.io.InputStream?): String {
        if (stream == null) return ""
        return BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
    }
}
