package com.ultron.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class GeminiResponse(
    val ok: Boolean,
    val text: String,
    val apiVersion: String = "",
    val model: String = "",
    val error: String = ""
)

object Brain {
    private const val BASE_URL = "https://generativelanguage.googleapis.com"
    private val API_VERSIONS = listOf("v1beta", "v1")
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 35_000
    private const val CACHE_TTL_MS = 10 * 60 * 1000L

    private val EXCLUDED_KEYWORDS = listOf(
        "embedding", "aqa", "imagen", "veo", "tts", "whisper", "lyria",
        "robotics", "computer-use", "deep-research", "bisheng"
    )

    private val FALLBACK_MODELS = listOf(
        "gemini-2.5-flash",
        "gemini-2.0-flash",
        "gemini-2.0-flash-lite",
        "gemini-1.5-flash",
        "gemini-1.5-flash-8b",
        "gemini-2.5-pro",
        "gemini-1.5-pro"
    )

    @Volatile
    private var cachedModels: List<String> = emptyList()

    @Volatile
    private var cachedAtMs: Long = 0L

    @Volatile
    private var lastDiscoveryErrors: List<String> = emptyList()

    fun clearCache() {
        cachedModels = emptyList()
        cachedAtMs = 0L
        lastDiscoveryErrors = emptyList()
    }

    fun ask(context: Context, userText: String, mode: String = UltronService.getMode(context)): GeminiResponse {
        val m = UltronService.normalizeMode(mode)
        val systemPrompt = when (m) {
            UltronService.MODE_GAME ->
                "You are Ultron in GAME mode. Keep replies ultra-short (1 line max), zero fluff, suitable for a quiet on-screen HUD alert."
            UltronService.MODE_CLASS ->
                "You are Ultron in CLASS mode (silent text-only study assistant). Be clear, accurate, concise, and quiet. Short structured text is fine."
            UltronService.MODE_FRIEND ->
                "You are Ultron in FRIEND mode. Be warm, casual, witty, and natural in 1 to 3 short sentences."
            UltronService.MODE_PROFESSIONAL ->
                "You are Ultron in PROFESSIONAL mode. Respond in a formal, executive, well-structured tone. Cite concrete current facts accurately when search grounding is available."
            else ->
                "You are Ultron, a sharp, loyal, concise personal voice assistant. Reply in 1 to 3 short spoken-friendly sentences unless asked for detail. No markdown asterisks or bullet spam."
        }

        return callGenerateContent(
            context = context,
            useSearchGrounding = (m == UltronService.MODE_PROFESSIONAL),
            payloadBuilder = { allowTools ->
                JSONObject().apply {
                    put("system_instruction", JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                    })
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", userText)))
                    }))
                    put("generationConfig", JSONObject().apply {
                        put("temperature", if (m == UltronService.MODE_PROFESSIONAL) 0.4 else 0.7)
                        put("maxOutputTokens", if (m == UltronService.MODE_GAME) 120 else 600)
                    })
                    if (allowTools) {
                        put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                    }
                }
            }
        )
    }

    fun draftFriendReply(context: Context, appName: String, sender: String, message: String): GeminiResponse {
        val prompt = """
            Draft a natural, friendly, concise reply (1-2 sentences max, no quotes around it, no explanations) to this incoming message.
            App: $appName
            From: $sender
            Message: "$message"
        """.trimIndent()
        return callGenerateContent(
            context = context,
            useSearchGrounding = false,
            payloadBuilder = {
                JSONObject().apply {
                    put("system_instruction", JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().put(
                            "text",
                            "You write short, warm, casual text message replies on behalf of the user. Output ONLY the exact reply text to send."
                        )))
                    })
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                    }))
                    put("generationConfig", JSONObject().apply {
                        put("temperature", 0.7)
                        put("maxOutputTokens", 120)
                    })
                }
            }
        )
    }

    fun callGenerateContent(
        context: Context,
        useSearchGrounding: Boolean = false,
        payloadBuilder: (allowTools: Boolean) -> JSONObject
    ): GeminiResponse {
        val apiKey = UltronService.getApiKey(context)
        if (apiKey.isBlank()) {
            return GeminiResponse(
                ok = false,
                text = "",
                error = "Gemini API key is not set. Open Settings and paste your key."
            )
        }

        val attempts = linkedSetOf<Pair<String, String>>()
        val errors = mutableListOf<String>()

        // 1. Try remembered working (apiVersion, model) first
        UltronService.getWorkingModel(context)?.let { attempts.add(it) }

        // 2. Discover available models on both v1beta and v1
        val discovered = discoverModels(apiKey, forceRefresh = false)
        for (model in discovered) {
            for (ver in API_VERSIONS) {
                attempts.add(ver to model)
            }
        }

        // 3. Try every candidate
        var result = tryCandidates(context, apiKey, attempts, useSearchGrounding, payloadBuilder, errors)
        if (result != null) return result

        // 4. If cached discovery might be stale, clear and re-discover fresh
        clearCache()
        UltronService.clearWorkingModel(context)
        val fresh = discoverModels(apiKey, forceRefresh = true)
        val freshAttempts = linkedSetOf<Pair<String, String>>()
        for (model in fresh) {
            for (ver in API_VERSIONS) {
                val pair = ver to model
                if (!attempts.contains(pair)) freshAttempts.add(pair)
            }
        }
        // Also ensure fallback list is tried on both versions if discovery missed anything
        for (model in FALLBACK_MODELS) {
            for (ver in API_VERSIONS) {
                val pair = ver to model
                if (!attempts.contains(pair)) freshAttempts.add(pair)
            }
        }

        result = tryCandidates(context, apiKey, freshAttempts, useSearchGrounding, payloadBuilder, errors)
        if (result != null) return result

        // 5. All failed — surface exact errors
        val summary = buildString {
            append("All Gemini model attempts failed.")
            if (lastDiscoveryErrors.isNotEmpty()) {
                append("\nDiscovery: ")
                append(lastDiscoveryErrors.joinToString(" | "))
            }
            if (errors.isNotEmpty()) {
                append("\nAttempts:\n")
                append(errors.take(10).joinToString("\n"))
                if (errors.size > 10) {
                    append("\n...and ${errors.size - 10} more.")
                }
            }
        }
        return GeminiResponse(ok = false, text = "", error = summary)
    }

    private fun tryCandidates(
        context: Context,
        apiKey: String,
        candidates: Set<Pair<String, String>>,
        useSearchGrounding: Boolean,
        payloadBuilder: (allowTools: Boolean) -> JSONObject,
        errors: MutableList<String>
    ): GeminiResponse? {
        for ((ver, model) in candidates) {
            // Try with tools first if requested, then retry without tools if the model rejects google_search
            val toolModes = if (useSearchGrounding) listOf(true, false) else listOf(false)
            for (allowTools in toolModes) {
                val body = payloadBuilder(allowTools).toString()
                val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
                val url = "$BASE_URL/$ver/models/$model:generateContent?key=$encodedKey"
                val http = httpRequest("POST", url, body)
                if (http.code in 200..299) {
                    val extracted = extractText(http.body)
                    if (extracted != null) {
                        UltronService.setWorkingModel(context, ver, model)
                        return GeminiResponse(
                            ok = true,
                            text = extracted,
                            apiVersion = ver,
                            model = model
                        )
                    } else {
                        errors.add("$ver/$model HTTP ${http.code}: empty response body")
                        break
                    }
                } else {
                    val msg = extractErrorMessage(http.body)
                    // If search grounding tool was rejected with 400/404, immediately retry same model without tools
                    if (allowTools && (http.code == 400 || http.code == 404)) {
                        continue
                    }
                    // Fatal auth errors don't benefit from trying 30 models
                    if (http.code == 401 || http.code == 403 || (http.code == 400 && msg.contains("API key", ignoreCase = true))) {
                        errors.add("$ver/$model HTTP ${http.code}: $msg")
                        return GeminiResponse(
                            ok = false,
                            text = "",
                            error = "Gemini auth error ($ver/$model, HTTP ${http.code}): $msg"
                        )
                    }
                    errors.add("$ver/$model HTTP ${http.code}: $msg")
                    break
                }
            }
        }
        return null
    }

    @Synchronized
    fun discoverModels(apiKey: String, forceRefresh: Boolean = false): List<String> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedModels.isNotEmpty() && (now - cachedAtMs) < CACHE_TTL_MS) {
            return cachedModels
        }

        val found = linkedSetOf<String>()
        val discErrors = mutableListOf<String>()
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")

        for (ver in API_VERSIONS) {
            val url = "$BASE_URL/$ver/models?pageSize=100&key=$encodedKey"
            val http = httpRequest("GET", url, null)
            if (http.code in 200..299) {
                try {
                    val json = JSONObject(http.body)
                    val arr = json.optJSONArray("models") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val methods = obj.optJSONArray("supportedGenerationMethods") ?: continue
                        var canGenerate = false
                        for (j in 0 until methods.length()) {
                            if (methods.optString(j) == "generateContent") {
                                canGenerate = true
                                break
                            }
                        }
                        if (!canGenerate) continue
                        val rawName = obj.optString("name", "")
                        val name = rawName.removePrefix("models/").trim()
                        if (name.isBlank()) continue
                        val lower = name.lowercase()
                        if (!lower.contains("gemini")) continue
                        if (EXCLUDED_KEYWORDS.any { lower.contains(it) }) continue
                        found.add(name)
                    }
                } catch (e: Exception) {
                    discErrors.add("$ver parse error: ${e.message}")
                }
            } else {
                discErrors.add("$ver HTTP ${http.code}: ${extractErrorMessage(http.body)}")
            }
        }

        lastDiscoveryErrors = discErrors
        val sorted = found.sortedWith(compareBy { modelPriority(it) })
        if (sorted.isNotEmpty()) {
            cachedModels = sorted
            cachedAtMs = now
        }
        return if (sorted.isNotEmpty()) sorted else FALLBACK_MODELS
    }

    private fun modelPriority(name: String): Int {
        val n = name.lowercase()
        return when {
            n == "gemini-2.5-flash" -> 1
            n == "gemini-2.0-flash" -> 2
            n.startsWith("gemini-2.5-flash") && !n.contains("thinking") -> 3
            n.startsWith("gemini-2.0-flash") && !n.contains("exp") -> 4
            n == "gemini-1.5-flash" -> 5
            n.contains("2.5") && n.contains("flash") -> 6
            n.contains("2.0") && n.contains("flash") -> 7
            n.contains("flash") && !n.contains("exp") -> 8
            n.contains("flash") -> 9
            n == "gemini-2.5-pro" -> 12
            n == "gemini-1.5-pro" -> 13
            n.contains("pro") -> 15
            else -> 20
        }
    }

    private fun extractText(body: String): String? {
        return try {
            val root = JSONObject(body)
            val candidates = root.optJSONArray("candidates") ?: return null
            if (candidates.length() == 0) return ""
            val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.has("text") && !part.optBoolean("thought", false)) {
                    val t = part.optString("text", "")
                    if (t.isNotEmpty()) {
                        if (sb.isNotEmpty()) sb.append("\n")
                        sb.append(t)
                    }
                }
            }
            sb.toString().trim()
        } catch (_: Exception) {
            null
        }
    }

    private fun extractErrorMessage(body: String): String {
        if (body.isBlank()) return "Empty error response"
        return try {
            val json = JSONObject(body)
            val err = json.optJSONObject("error")
            val msg = err?.optString("message").orEmpty()
            val status = err?.optString("status").orEmpty()
            when {
                msg.isNotBlank() && status.isNotBlank() -> "$status: $msg"
                msg.isNotBlank() -> msg
                else -> body.take(180)
            }
        } catch (_: Exception) {
            body.replace('\n', ' ').take(180)
        }
    }

    private data class HttpResult(val code: Int, val body: String)

    private fun httpRequest(method: String, urlString: String, jsonBody: String?): HttpResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
            }
            if (jsonBody != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val responseBody = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader -> reader.readText() }
            }.orEmpty()
            HttpResult(code, responseBody)
        } catch (e: Exception) {
            HttpResult(-1, e.javaClass.simpleName + ": " + (e.message ?: "network error"))
        } finally {
            conn?.disconnect()
        }
    }
}
