package com.ultron.app

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Transcriber {
    const val SAMPLE_RATE = 16_000
    private const val CHANNELS = 1
    private const val BITS_PER_SAMPLE = 16

    /**
     * Wraps raw little-endian 16-bit mono PCM audio in a standard 44-byte RIFF/WAVE header.
     */
    fun pcmToWav(pcmData: ByteArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val byteRate = sampleRate * CHANNELS * (BITS_PER_SAMPLE / 8)
        val blockAlign = CHANNELS * (BITS_PER_SAMPLE / 8)
        val dataSize = pcmData.size
        val chunkSize = 36 + dataSize

        val out = ByteArrayOutputStream(44 + dataSize)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)

        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(chunkSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM subchunk1 size
        header.putShort(1.toShort()) // AudioFormat PCM = 1
        header.putShort(CHANNELS.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign.toShort())
        header.putShort(BITS_PER_SAMPLE.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)

        out.write(header.array())
        out.write(pcmData)
        return out.toByteArray()
    }

    /**
     * Sends a recorded speech WAV clip to Gemini using Brain's discovery + v1beta/v1 fallback.
     * Never uses Android SpeechRecognizer or plays any beep.
     */
    fun transcribePcm(context: Context, pcmBytes: ByteArray): GeminiResponse {
        if (pcmBytes.isEmpty()) {
            return GeminiResponse(ok = true, text = "")
        }
        val wavBytes = pcmToWav(pcmBytes, SAMPLE_RATE)
        val b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)

        val resp = Brain.callGenerateContent(
            context = context,
            useSearchGrounding = false,
            payloadBuilder = {
                JSONObject().apply {
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().apply {
                            put(JSONObject().put(
                                "text",
                                "Transcribe the spoken speech in this audio verbatim into plain text. " +
                                    "Do not answer the question or add commentary. " +
                                    "If there is only silence, breathing, or background noise with no clear speech, reply with exactly: NONE"
                            ))
                            put(JSONObject().put("inline_data", JSONObject().apply {
                                put("mime_type", "audio/wav")
                                put("data", b64)
                            }))
                        })
                    }))
                    put("generationConfig", JSONObject().apply {
                        put("temperature", 0.0)
                        put("maxOutputTokens", 200)
                    })
                }
            }
        )

        if (!resp.ok) return resp

        val cleaned = resp.text
            .trim()
            .removeSurrounding("\"")
            .trim()
        val lower = cleaned.lowercase()
        val isEmpty = cleaned.isBlank() ||
            lower == "none" ||
            lower == "none." ||
            lower == "[silence]" ||
            lower == "(silence)" ||
            lower == "[noise]" ||
            lower == "(noise)"

        return resp.copy(text = if (isEmpty) "" else cleaned)
    }
}
