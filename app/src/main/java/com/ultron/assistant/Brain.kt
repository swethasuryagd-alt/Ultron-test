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
 * Fast Gemini API client enforcing strict 404-free model rules:
 *  - NEVER calls gemini-2.5-flash, gemini-2.5-flash-lite, or ANY 2.5 model.
 *  - Priority order:
 *      1. Last working remembered model (if non-2.5)
 *      2. gemini-3.5-flash-lite
 *      3. gemini-3.5-flash
 *      4. Any other generateContent Gemini model from ListModels that is NOT a 2.5 model
 *  - Tries BOTH v1beta and v1 endpoints.
 *  - Streams SSE tokens so TTS begins speaking before the full reply finishes.
 *  - Separates plain-language spoken message (`text`) from technical `traceDetail`
 *    (full model name, API version, HTTP status code) so exact codes appear only in Live Pipeline Trace.
 */
object Brain {

    private const val BASE_URL = "https://generativelanguage.googleapis.com"
    private val API_VERSIONS = listOf("v1beta", "v1")
    private val PRIORITY_MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.5-flash")

    const val MSG_MISSING_KEY = "Add your Gemini key in Ultron Settings."
    const val MSG_UNREACHABLE = "Gemini is not reachable right now."

    data class DiscoveredModel(
        val name: String,
        val apiVersion: String,
        val methods: Set<String>
    )

    data class BrainResult(
        val ok: Boolean,
        val text: String,        // Plain-language reply or plain spoken error
        val traceDetail: String = "", // Exact model + API version + HTTP code for Live Pipeline Trace
        val model: String = "",
        val apiVersion: String = "",
        val httpCode: Int = 0
    )

    @Volatile
    private var cachedModels: List<DiscoveredModel> = emptyList()

    @Volatile
    private var cachedForKey: String = ""

    private fun isForbiddenModel(name: String): Boolean {
        val n = name.lowercase()
        return n.contains("2.5") ||
            n.contains("embedding") ||
            n.contains("imagen") ||
            n.contains("aqa") ||
            n.contains("bison") ||
            n.contains("veo")
    }

    /**
     * Discover generateContent-capable non-2.5 models on BOTH v1beta and v1.
     */
    fun discoverModels(context: Context, forceRefresh: Boolean = false): Pair<List<DiscoveredModel>, String?> {
        val key = Prefs.getGeminiApiKey(context)
        if (key.isEmpty()) {
            return emptyList<DiscoveredModel>() to MSG_MISSING_KEY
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
                    errors.add("ListModels ($ver) HTTP $code: ${extractApiError(body)}")
                    continue
                }

                val json = JSONObject(body)
                val modelsArr = json.optJSONArray("models") ?: JSONArray()
                for (i in 0 until modelsArr.length()) {
                    val m = modelsArr.optJSONObject(i) ?: continue
                    val shortName = m.optString("name", "").removePrefix("models/")
                    if (!shortName.contains("gemini", ignoreCase = true)) continue
                    if (isForbiddenModel(shortName)) continue // Strictly skip all 2.5 models

                    val methodsArr = m.optJSONArray("supportedGenerationMethods") ?: JSONArray()
                    val methods = mutableSetOf<String>()
                    for (j in 0 until methodsArr.length()) {
                        methods.add(methodsArr.optString(j))
                    }
                    if (methods.contains("generateContent")) {
                        found.add(DiscoveredModel(shortName, ver, methods))
                    }
                }
            } catch (e: Exception) {
                errors.add("ListModels ($ver) error: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        val ordered = buildOrderedList(context, found)
        if (ordered.isNotEmpty()) {
            cachedModels = ordered
            cachedForKey = key
            val summary = ordered.take(10).joinToString(", ") { "${it.name} (${it.apiVersion})" }
            Prefs.setDiscoveredModelsSummary(context, summary)
            return ordered to null
        }

        val errText = if (errors.isNotEmpty()) errors.joinToString(" | ")
        else "No non-2.5 generateContent Gemini models found on v1beta or v1."
        return emptyList<DiscoveredModel>() to errText
    }

    /**
     * Builds the exact ordered candidate list:
     *  1. Last working remembered model (if non-2.5)
     *  2. gemini-3.5-flash-lite (v1beta, then v1)
     *  3. gemini-3.5-flash (v1beta, then v1)
     *  4. Discovered non-2.5 models from ListModels
     */
    private fun buildOrderedList(
        context: Context,
        discovered: List<DiscoveredModel>
    ): List<DiscoveredModel> {
        val result = mutableListOf<DiscoveredModel>()
        val seen = mutableSetOf<String>()

        fun addUnique(model: String, ver: String, methods: Set<String> = setOf("generateContent")) {
            if (model.isBlank() || isForbiddenModel(model)) return
            val key = "$ver:$model"
            if (seen.add(key)) result.add(DiscoveredModel(model, ver, methods))
        }

        // 1. Remembered working model goes FIRST
        val remembered = Prefs.getPreferredModel(context)
        val rememberedVer = Prefs.getPreferredApiVersion(context).ifEmpty { "v1beta" }
        if (remembered.isNotEmpty() && !isForbiddenModel(remembered)) {
            addUnique(remembered, rememberedVer)
        }

        // 2. Explicit priority: gemini-3.5-flash-lite, then gemini-3.5-flash (v1beta then v1)
        for (p in PRIORITY_MODELS) {
            for (v in API_VERSIONS) {
                addUnique(p, v)
            }
        }

        // 3. Remaining discovered non-2.5 models sorted fastest first
        val rankedDiscovered = discovered.sortedBy { m ->
            val n = m.name.lowercase()
            val base = when {
                n.startsWith("gemini-3.5-flash-lite") -> 1
                n.startsWith("gemini-3.5-flash") -> 2
                n.contains("flash-lite") -> 3
                n.contains("flash") && !n.contains("thinking") && !n.contains("image") -> 4
                n.contains("flash") -> 6
                n.contains("pro") -> 10
                else -> 15
            }
            val verBonus = if (m.apiVersion == "v1beta") 0 else 1
            base * 10 + verBonus
        }
        rankedDiscovered.forEach { addUnique(it.name, it.apiVersion, it.methods) }
        return result
    }

    /** Return candidates even if ListModels failed once, always honoring priority and no-2.5 rule. */
    fun getCandidateModels(context: Context): Pair<List<DiscoveredModel>, String?> {
        val (models, err) = discoverModels(context)
        if (models.isNotEmpty()) return models to null
        // If ListModels failed due to transient issue, still try remembered + priority 3.5 models
        val fallback = buildOrderedList(context, emptyList())
        return if (fallback.isNotEmpty()) fallback to err else emptyList<DiscoveredModel>() to err
    }

    /**
     * Fast streaming reply tailored to the active mode.
     * Calls `onSentence` immediately as each sentence completes so speech begins in seconds.
     */
    fun askStreaming(
        context: Context,
        prompt: String,
        mode: Events.Mode = Events.currentMode,
        onDelta: (String) -> Unit,
        onSentence: (String) -> Unit
    ): BrainResult {
        val key = Prefs.getGeminiApiKey(context)
        if (key.isEmpty()) {
            return BrainResult(false, MSG_MISSING_KEY, "Missing Gemini API key")
        }

        val (models, listErr) = getCandidateModels(context)
        if (models.isEmpty()) {
            return BrainResult(false, MSG_UNREACHABLE, listErr ?: "No valid models available")
        }

        val dictWords = UltronDb.get(context).listWords()
        val dictHint = if (dictWords.isNotEmpty()) {
            " Custom names/terms: ${dictWords.joinToString(", ")}."
        } else ""

        val modeHint = when (mode) {
            Events.Mode.PROFESSIONAL ->
                "Mode: PROFESSIONAL. Be formal, factual, accurate, and concise."
            Events.Mode.FRIEND ->
                "Mode: FRIEND. Be warm, brief, and helpful."
            Events.Mode.CLASS ->
                "Mode: CLASS. Give ultra-brief text-only answers."
            Events.Mode.GAME ->
                "Mode: GAME. Be extremely brief."
            Events.Mode.NORMAL ->
                "Mode: NORMAL. Reply in 1-2 short plain sentences for speech."
        }

        val systemText =
            "You are Ultron, Surya's personal male voice assistant. $modeHint No markdown, bullets, or emojis. Never claim to unlock the phone.$dictHint"

        val useSearch = (mode == Events.Mode.PROFESSIONAL)
        val triedErrors = mutableListOf<String>()
        if (!listErr.isNullOrEmpty()) triedErrors.add(listErr)

        for (candidate in models.take(6)) {
            if (isForbiddenModel(candidate.name)) continue
            val urlStr =
                "$BASE_URL/${candidate.apiVersion}/models/${candidate.name}:streamGenerateContent?alt=sse&key=$key"
            var conn: HttpURLConnection? = null
            try {
                val body = JSONObject().apply {
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                    }))
                    put("generationConfig", JSONObject().apply {
                        put("temperature", if (mode == Events.Mode.PROFESSIONAL) 0.25 else 0.5)
                        put("maxOutputTokens", 140)
                    })
                    if (candidate.apiVersion == "v1beta") {
                        put("systemInstruction", JSONObject().apply {
                            put("parts", JSONArray().put(JSONObject().put("text", systemText)))
                        })
                        if (useSearch) {
                            put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                        }
                    }
                }
                if (candidate.apiVersion == "v1") {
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
                    triedErrors.add("${candidate.name} (${candidate.apiVersion}) HTTP $code: ${extractApiError(errBody)}")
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

                        val flush = popCompletedSentence(sentenceBuf)
                        if (flush != null) onSentence(flush)
                    }
                }
                conn.disconnect()

                val leftover = sentenceBuf.toString().trim()
                if (leftover.isNotEmpty()) onSentence(leftover)

                val finalReply = fullText.toString().trim()
                if (finalReply.isNotEmpty()) {
                    // Remember the model that worked so it is tried FIRST next time (Rule 9)
                    Prefs.setPreferredModel(context, candidate.name, candidate.apiVersion)
                    return BrainResult(
                        ok = true,
                        text = finalReply,
                        traceDetail = "Model: ${candidate.name} (${candidate.apiVersion}) HTTP $code",
                        model = candidate.name,
                        apiVersion = candidate.apiVersion,
                        httpCode = code
                    )
                }
                triedErrors.add("${candidate.name} (${candidate.apiVersion}) HTTP $code: empty reply")
            } catch (e: Exception) {
                triedErrors.add("${candidate.name} (${candidate.apiVersion}) error: ${e.message ?: e.javaClass.simpleName}")
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }

        return BrainResult(
            ok = false,
            text = MSG_UNREACHABLE,
            traceDetail = triedErrors.joinToString(" | ")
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
        if (key.isEmpty()) return BrainResult(false, MSG_MISSING_KEY, "Missing Gemini API key")

        val (models, listErr) = getCandidateModels(context)
        if (models.isEmpty()) return BrainResult(false, MSG_UNREACHABLE, listErr ?: "No models available")

        val ordered = models.sortedByDescending { it.apiVersion == "v1beta" }.take(6)
        val prompt =
            "Search the web for today's top 3 major news items (India and world). Give 3 very short plain spoken sentences numbered 1, 2, 3. No markdown or URLs."

        val errors = mutableListOf<String>()
        for (candidate in ordered) {
            if (isForbiddenModel(candidate.name)) continue
            val toolVariants = if (candidate.apiVersion == "v1beta") {
                listOf("google_search", "google_search_retrieval", "none")
            } else {
                listOf("none")
            }
            for (toolName in toolVariants) {
                var conn: HttpURLConnection? = null
                try {
                    val urlStr =
                        "$BASE_URL/${candidate.apiVersion}/models/${candidate.name}:generateContent?key=$key"
                    val body = JSONObject().apply {
                        put("contents", JSONArray().put(JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                        }))
                        put("generationConfig", JSONObject().apply {
                            put("temperature", 0.3)
                            put("maxOutputTokens", 240)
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
                        Prefs.setPreferredModel(context, candidate.name, candidate.apiVersion)
                        splitSentences(text).forEach { onSentence(it) }
                        return BrainResult(
                            ok = true,
                            text = text,
                            traceDetail = "Model: ${candidate.name} (${candidate.apiVersion}, $toolName) HTTP $code",
                            model = candidate.name,
                            apiVersion = candidate.apiVersion,
                            httpCode = code
                        )
                    }
                } catch (e: Exception) {
                    errors.add("${candidate.name} (${candidate.apiVersion}) error: ${e.message ?: e.javaClass.simpleName}")
                    try { conn?.disconnect() } catch (_: Exception) {}
                }
            }
        }
        return BrainResult(false, MSG_UNREACHABLE, errors.joinToString(" | "))
    }

    /** Non-streaming helper for audio transcription. */
    fun generateWithInlineAudio(
        context: Context,
        prompt: String,
        wavBase64: String,
        connectTimeoutMs: Int = 25_000,
        readTimeoutMs: Int = 90_000
    ): BrainResult {
        val key = Prefs.getGeminiApiKey(context)
        if (key.isEmpty()) {
            return BrainResult(false, MSG_MISSING_KEY, "Missing Gemini API key")
        }
        val (models, listErr) = getCandidateModels(context)
        if (models.isEmpty()) return BrainResult(false, MSG_UNREACHABLE, listErr ?: "No models available")

        val errors = mutableListOf<String>()
        for (candidate in models.take(6)) {
            if (isForbiddenModel(candidate.name)) continue
            var conn: HttpURLConnection? = null
            try {
                val urlStr =
                    "$BASE_URL/${candidate.apiVersion}/models/${candidate.name}:generateContent?key=$key"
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
                        put("maxOutputTokens", 260)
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
                Prefs.setPreferredModel(context, candidate.name, candidate.apiVersion)
                return BrainResult(
                    ok = true,
                    text = text,
                    traceDetail = "Model: ${candidate.name} (${candidate.apiVersion}) HTTP $code",
                    model = candidate.name,
                    apiVersion = candidate.apiVersion,
                    httpCode = code
                )
            } catch (e: Exception) {
                errors.add("${candidate.name} (${candidate.apiVersion}) error: ${e.message ?: e.javaClass.simpleName}")
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
        return BrainResult(false, MSG_UNREACHABLE, errors.joinToString(" | "))
    }

    private fun popCompletedSentence(buf: StringBuilder): String? {
        val text = buf.toString()
        val endIdx = text.indexOfAny(charArrayOf('.', '!', '?', '\n'))
        if (endIdx >= 8 || (endIdx >= 0 && text.length > 40)) {
            val sentence = text.substring(0, endIdx + 1).trim()
            buf.delete(0, endIdx + 1)
            return sentence.ifEmpty { null }
        }
        if (text.length > 65) {
            val comma = text.indexOfAny(charArrayOf(',', ';', ':'), startIndex = 24)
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
