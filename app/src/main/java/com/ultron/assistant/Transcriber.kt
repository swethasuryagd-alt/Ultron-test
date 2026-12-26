package com.ultron.assistant

import android.content.Context
import android.util.Base64
import java.io.ByteArrayOutputStream
import kotlin.math.min

/**
 * Transcribes 16-bit mono PCM audio (16 kHz) via Gemini (never SpeechRecognizer, zero start beep).
 * - Splits long audio into <= 22s chunks with 0.4s overlap.
 * - Uses raised timeouts (25s connect, 90s read).
 * - Separates plain spoken message (`text`) from exact model+HTTP `traceDetail`.
 */
object Transcriber {

    private const val SAMPLE_RATE = VoiceProfile.SAMPLE_RATE
    private const val MAX_CHUNK_SAMPLES = SAMPLE_RATE * 22
    private const val OVERLAP_SAMPLES = (SAMPLE_RATE * 0.4).toInt()

    data class Result(
        val ok: Boolean,
        val text: String,          // Transcript or plain-language error
        val traceDetail: String = "", // Exact model, API version, HTTP code
        val chunksProcessed: Int = 0
    )

    fun transcribe(context: Context, pcm: ShortArray): Result {
        if (pcm.isEmpty()) {
            return Result(false, "I didn't hear any clear audio.", "Empty PCM buffer")
        }

        val words = UltronDb.get(context).listWords()
        val dictLine = if (words.isNotEmpty()) {
            " Custom names and words to prefer when they match: ${words.joinToString(", ")}."
        } else ""

        val prompt =
            "Transcribe this spoken English (or Indian English) command verbatim. Return ONLY the spoken words with no quotes, labels, or explanation. If there is only silence or noise, return empty.$dictLine"

        val chunks = splitIntoChunks(pcm)
        val transcripts = mutableListOf<String>()
        var lastTrace = ""

        for ((idx, chunk) in chunks.withIndex()) {
            if (chunks.size > 1) {
                Events.logStep(
                    "Transcribe",
                    "Sending chunk ${idx + 1}/${chunks.size} (${chunk.size / SAMPLE_RATE}s)…",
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
                val trace = if (chunks.size > 1) {
                    "Chunk ${idx + 1}/${chunks.size}: ${resp.traceDetail}"
                } else {
                    resp.traceDetail
                }
                return Result(false, resp.text, trace, idx)
            }
            lastTrace = resp.traceDetail
            val clean = resp.text.trim().trim('"', '\'')
            if (clean.isNotEmpty()) {
                transcripts.add(clean)
            }
        }

        val combined = transcripts.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        return if (combined.isEmpty()) {
            Result(false, "Heard sound, but no clear words were detected.", lastTrace, chunks.size)
        } else {
            Result(true, combined, lastTrace, chunks.size)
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

    fun pcm16ToWav(pcm: ShortArray, sampleRate: Int): ByteArray {
        val dataBytes = pcm.size * 2
        val out = ByteArrayOutputStream(44 + dataBytes)
        out.write("RIFF".toByteArray())
        writeIntLE(out, 36 + dataBytes)
        out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray())
        writeIntLE(out, 16)
        writeShortLE(out, 1)
        writeShortLE(out, 1)
        writeIntLE(out, sampleRate)
        writeIntLE(out, sampleRate * 2)
        writeShortLE(out, 2)
        writeShortLE(out, 16)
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
