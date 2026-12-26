package com.ultron.assistant

import android.content.Context
import android.util.Base64
import java.io.ByteArrayOutputStream
import kotlin.math.min

/**
 * Transcribes 16-bit mono PCM audio (16 kHz) into text using discovered Gemini models.
 * - Splits long audio into <= 22-second chunks (0.4s overlap) to avoid payload/timeout errors.
 * - Uses raised timeouts (25s connect, 90s read) for long commands.
 * - Injects custom dictionary words from SQLite to improve recognition of names/terms.
 * - Returns plain-language errors including exact model, API version, and HTTP status code.
 */
object Transcriber {

    private const val SAMPLE_RATE = VoiceProfile.SAMPLE_RATE
    private const val MAX_CHUNK_SAMPLES = SAMPLE_RATE * 22 // 22 seconds per chunk
    private const val OVERLAP_SAMPLES = (SAMPLE_RATE * 0.4).toInt()

    data class Result(
        val ok: Boolean,
        val text: String,
        val chunksProcessed: Int = 0,
        val modelUsed: String = ""
    )

    fun transcribe(context: Context, pcm: ShortArray): Result {
        if (pcm.isEmpty()) {
            return Result(false, "No audio was captured. Try speaking a bit louder.")
        }

        val words = UltronDb.get(context).listWords()
        val dictLine = if (words.isNotEmpty()) {
            " Custom names and words to prefer when they match: ${words.joinToString(", ")}."
        } else ""

        val prompt =
            "Transcribe this spoken English (or Indian English) command verbatim. Return ONLY the spoken words with no quotes, labels, or explanation. If there is only silence or noise, return empty.$dictLine"

        val chunks = splitIntoChunks(pcm)
        val transcripts = mutableListOf<String>()
        var lastModel = ""

        for ((idx, chunk) in chunks.withIndex()) {
            if (chunks.size > 1) {
                Events.logStep(
                    "Transcribe",
                    "Transcribing chunk ${idx + 1} of ${chunks.size} (${chunk.size / SAMPLE_RATE}s)…",
                    "active"
                )
            }
            val wav = pcm16ToWav(chunk, SAMPLE_RATE)
            val b64 = Base64.encodeToString(wav, Base64.NO_WRAP)
            val resp = Brain.generateWithInlineAudio(
                context = context,
                prompt = prompt,
                wavBase64 = b64,
                connectTimeoutMs = 25_000,
                readTimeoutMs = 90_000
            )
            if (!resp.ok) {
                val friendly = if (chunks.size > 1) {
                    "Chunk ${idx + 1}/${chunks.size} failed. ${resp.text}"
                } else {
                    resp.text
                }
                return Result(false, friendly, idx, resp.model)
            }
            lastModel = "${resp.model} (${resp.apiVersion})"
            val clean = resp.text.trim().trim('"', '\'')
            if (clean.isNotEmpty()) {
                transcripts.add(clean)
            }
        }

        val combined = transcripts.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        return if (combined.isEmpty()) {
            Result(false, "Heard audio, but no clear words were detected.", chunks.size, lastModel)
        } else {
            Result(true, combined, chunks.size, lastModel)
        }
    }

    private fun splitIntoChunks(pcm: ShortArray): List<ShortArray> {
        if (pcm.size <= MAX_CHUNK_SAMPLES) return listOf(pcm)
        val chunks = mutableListOf<ShortArray>()
        var start = 0
        while (start < pcm.size) {
            val end = min(pcm.size, start + MAX_CHUNK_SAMPLES)
            chunks.add(pcm.copyOfRange(start, end))
            if (end >= pcm.size) break
            start = end - OVERLAP_SAMPLES
        }
        return chunks
    }

    /** Encode 16-bit mono PCM into a standard RIFF WAVE byte array. */
    fun pcm16ToWav(pcm: ShortArray, sampleRate: Int): ByteArray {
        val dataBytes = pcm.size * 2
        val out = ByteArrayOutputStream(44 + dataBytes)
        // RIFF header
        out.write("RIFF".toByteArray())
        writeIntLE(out, 36 + dataBytes)
        out.write("WAVE".toByteArray())
        // fmt chunk
        out.write("fmt ".toByteArray())
        writeIntLE(out, 16) // PCM chunk size
        writeShortLE(out, 1) // AudioFormat PCM
        writeShortLE(out, 1) // Mono
        writeIntLE(out, sampleRate)
        writeIntLE(out, sampleRate * 2) // ByteRate
        writeShortLE(out, 2) // BlockAlign
        writeShortLE(out, 16) // BitsPerSample
        // data chunk
        out.write("data".toByteArray())
        writeIntLE(out, dataBytes)
        for (s in pcm) {
            out.write(s.toInt() and 0xFF)
            out.write((s.toInt() shr 8) and 0xFF)
        }
        return out.toByteArray()
    }

    private fun writeIntLE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
        out.write((v shr 16) and 0xFF)
        out.write((v shr 24) and 0xFF)
    }

    private fun writeShortLE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
    }
}
