package com.ultron.app

import android.content.Context
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

object FileBrain {
    private const val MAX_BINARY_BYTES = 8 * 1024 * 1024 // 8 MB inline safety cap
    private const val MAX_TEXT_CHARS = 48_000

    fun analyzeUri(
        context: Context,
        uri: Uri,
        mimeTypeHint: String?,
        userPrompt: String = "Analyze this shared file clearly and concisely."
    ): GeminiResponse {
        val resolver = context.contentResolver
        val mime = mimeTypeHint?.takeIf { it.isNotBlank() && it != "*/*" }
            ?: resolver.getType(uri)
            ?: "application/octet-stream"

        return when {
            mime.startsWith("text/") -> analyzeTextUri(context, uri, userPrompt)
            mime.startsWith("image/") || mime == "application/pdf" ->
                analyzeBinaryUri(context, uri, mime, userPrompt)
            else -> analyzeTextUri(context, uri, userPrompt)
        }
    }

    fun analyzeSharedText(
        context: Context,
        text: String,
        userPrompt: String = "Summarize and explain this shared text concisely."
    ): GeminiResponse {
        val clipped = text.take(MAX_TEXT_CHARS)
        return Brain.callGenerateContent(
            context = context,
            useSearchGrounding = false,
            payloadBuilder = {
                JSONObject().apply {
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", "$userPrompt\n\n---\n$clipped")))
                    }))
                    put("generationConfig", JSONObject().apply {
                        put("temperature", 0.3)
                        put("maxOutputTokens", 900)
                    })
                }
            }
        )
    }

    private fun analyzeTextUri(context: Context, uri: Uri, userPrompt: String): GeminiResponse {
        return try {
            val content = context.contentResolver.openInputStream(uri)?.use { input ->
                input.bufferedReader(Charsets.UTF_8).readText()
            }.orEmpty()
            if (content.isBlank()) {
                GeminiResponse(ok = false, text = "", error = "Shared text file appears empty.")
            } else {
                analyzeSharedText(context, content, userPrompt)
            }
        } catch (e: Exception) {
            GeminiResponse(ok = false, text = "", error = "Could not read shared file: ${e.message}")
        }
    }

    private fun analyzeBinaryUri(
        context: Context,
        uri: Uri,
        mimeType: String,
        userPrompt: String
    ): GeminiResponse {
        return try {
            val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_BINARY_BYTES) {
                        return GeminiResponse(
                            ok = false,
                            text = "",
                            error = "Shared file is too large (over 8 MB limit for inline analysis)."
                        )
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } ?: return GeminiResponse(ok = false, text = "", error = "Unable to open shared file.")

            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            Brain.callGenerateContent(
                context = context,
                useSearchGrounding = false,
                payloadBuilder = {
                    JSONObject().apply {
                        put("contents", JSONArray().put(JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().apply {
                                put(JSONObject().put("text", userPrompt))
                                put(JSONObject().put("inline_data", JSONObject().apply {
                                    put("mime_type", mimeType)
                                    put("data", b64)
                                }))
                            })
                        }))
                        put("generationConfig", JSONObject().apply {
                            put("temperature", 0.3)
                            put("maxOutputTokens", 900)
                        })
                    }
                }
            )
        } catch (e: Exception) {
            GeminiResponse(ok = false, text = "", error = "File analysis failed: ${e.message}")
        }
    }
}
