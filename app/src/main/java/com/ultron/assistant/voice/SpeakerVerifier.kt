package com.ultron.assistant.voice

import com.ultron.assistant.data.db.VoiceProfileEntity
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lightweight on-device speaker verification using acoustic spectral features:
 * - Zero-crossing rate (pitch proxy)
 * - Short-time energy statistics
 * - 16-band log filterbank energies (via windowed Goertzel / DFT magnitude bins)
 * - Spectral centroid and flatness proxies
 *
 * NOTE: On-device voice matching is approximate. It filters out clearly different speakers
 * and background TV audio before transcription, and never replaces strong biometric lock.
 */
class SpeakerVerifier {

    data class VerificationResult(
        val matched: Boolean,
        val score: Float,
        val reason: String
    )

    companion object {
        const val SAMPLE_RATE = 16000
        const val FEATURE_DIM = 20
        const val DEFAULT_THRESHOLD = 0.78f
        const val REQUIRED_ENROLL_SAMPLES = 5

        // Center frequencies spanning fundamental voice + formants (100 Hz – 4200 Hz)
        private val BAND_FREQS = floatArrayOf(
            120f, 180f, 250f, 340f, 450f, 580f, 730f, 900f,
            1100f, 1320f, 1580f, 1880f, 2220f, 2600f, 3050f, 3600f
        )
    }

    /**
     * Extracts a normalized 20-element acoustic fingerprint from a 16 kHz mono PCM clip.
     */
    fun extractFeatures(pcm: ShortArray): FloatArray? {
        if (pcm.size < SAMPLE_RATE / 4) return null // Need at least 250 ms
        val frameSize = 512
        val hopSize = 256
        val acc = DoubleArray(FEATURE_DIM)
        var voicedFrames = 0

        var peakRms = 0.0
        var offset = 0
        while (offset + frameSize <= pcm.size) {
            var sumSq = 0.0
            for (i in 0 until frameSize) {
                val s = pcm[offset + i] / 32768.0
                sumSq += s * s
            }
            val rms = sqrt(sumSq / frameSize)
            if (rms > peakRms) peakRms = rms
            offset += hopSize
        }

        if (peakRms < 0.015) return null // Too quiet / silence
        val frameGate = peakRms * 0.22

        offset = 0
        while (offset + frameSize <= pcm.size) {
            var sumSq = 0.0
            var zcr = 0
            val frame = DoubleArray(frameSize)
            for (i in 0 until frameSize) {
                val cur = pcm[offset + i] / 32768.0
                val prev = if (i > 0) pcm[offset + i - 1] / 32768.0 else cur
                // Pre-emphasis + Hamming window
                val pre = cur - 0.95 * prev
                val win = 0.54 - 0.46 * cos(2.0 * PI * i / (frameSize - 1))
                frame[i] = pre * win
                sumSq += cur * cur
                if (i > 0 && ((cur >= 0) != (prev >= 0))) zcr++
            }
            val rms = sqrt(sumSq / frameSize)
            if (rms >= frameGate) {
                var weightedFreq = 0.0
                var totalMag = 1e-9
                var logSum = 0.0
                for (b in BAND_FREQS.indices) {
                    val mag = goertzelMagnitude(frame, BAND_FREQS[b], SAMPLE_RATE) + 1e-6
                    val logE = ln(mag)
                    acc[b] += logE
                    weightedFreq += BAND_FREQS[b] * mag
                    totalMag += mag
                    logSum += ln(mag)
                }
                val centroid = (weightedFreq / totalMag) / 4000.0
                val geoMean = kotlin.math.exp(logSum / BAND_FREQS.size)
                val arithMean = totalMag / BAND_FREQS.size
                val flatness = (geoMean / (arithMean + 1e-9)).coerceIn(0.0, 1.0)
                val zcrNorm = (zcr.toDouble() / frameSize).coerceIn(0.0, 1.0)
                val pitchProxy = estimatePitchProxy(pcm, offset, frameSize)

                acc[16] += centroid
                acc[17] += flatness
                acc[18] += zcrNorm * 4.0
                acc[19] += pitchProxy
                voicedFrames++
            }
            offset += hopSize
        }

        if (voicedFrames < 3) return null

        val features = FloatArray(FEATURE_DIM)
        for (i in 0 until FEATURE_DIM) {
            features[i] = (acc[i] / voicedFrames).toFloat()
        }

        // Mean-center and L2-normalize the 16 spectral bands for channel/loudness invariance
        var bandMean = 0f
        for (b in 0 until 16) bandMean += features[b]
        bandMean /= 16f
        for (b in 0 until 16) features[b] -= bandMean

        return normalize(features)
    }

    fun buildProfile(phrase: String, clips: List<ShortArray>): VoiceProfileEntity? {
        val vectors = clips.mapNotNull { extractFeatures(it) }
        if (vectors.size < REQUIRED_ENROLL_SAMPLES) return null

        val mean = FloatArray(FEATURE_DIM)
        for (v in vectors) {
            for (i in 0 until FEATURE_DIM) mean[i] += v[i]
        }
        for (i in 0 until FEATURE_DIM) mean[i] /= vectors.size.toFloat()
        val normMean = normalize(mean)

        val variance = FloatArray(FEATURE_DIM)
        for (v in vectors) {
            for (i in 0 until FEATURE_DIM) {
                val d = v[i] - normMean[i]
                variance[i] += d * d
            }
        }
        for (i in 0 until FEATURE_DIM) variance[i] /= vectors.size.toFloat()

        // Calibrate threshold slightly below the lowest intra-owner enrollment similarity
        val minSelfSim = vectors.minOf { cosineSimilarity(it, normMean) }
        val threshold = (minSelfSim - 0.10f).coerceIn(0.68f, 0.88f)

        return VoiceProfileEntity(
            id = 1,
            phrase = phrase.trim(),
            sampleCount = vectors.size,
            featureVectorCsv = normMean.joinToString(","),
            varianceVectorCsv = variance.joinToString(","),
            threshold = threshold,
            enrolledAt = System.currentTimeMillis()
        )
    }

    fun verify(pcm: ShortArray, profile: VoiceProfileEntity?): VerificationResult {
        if (profile == null) {
            // No owner voice enrolled yet: require enrolment before accepting voice commands
            return VerificationResult(
                matched = false,
                score = 0f,
                reason = "Voice profile not enrolled yet"
            )
        }
        val candidate = extractFeatures(pcm)
            ?: return VerificationResult(false, 0f, "Audio clip too short or quiet")
        val target = parseVector(profile.featureVectorCsv)
            ?: return VerificationResult(false, 0f, "Corrupted voice profile")

        val sim = cosineSimilarity(candidate, target)
        val matched = sim >= profile.threshold
        return VerificationResult(
            matched = matched,
            score = sim,
            reason = if (matched) "Owner voice matched (${"%.2f".format(sim)})"
            else "Voice not recognised, ignored (${"%.2f".format(sim)} < ${"%.2f".format(profile.threshold)})"
        )
    }

    private fun estimatePitchProxy(pcm: ShortArray, offset: Int, len: Int): Double {
        // Simple autocorrelation peak lag in human speech range (75 Hz–320 Hz => lag 50–213)
        val minLag = SAMPLE_RATE / 320
        val maxLag = (SAMPLE_RATE / 75).coerceAtMost(len / 2)
        var bestLag = maxLag
        var bestCorr = -1.0
        for (lag in minLag..maxLag step 2) {
            var corr = 0.0
            for (i in 0 until len - lag step 2) {
                corr += (pcm[offset + i].toDouble() * pcm[offset + i + lag].toDouble())
            }
            if (corr > bestCorr) {
                bestCorr = corr
                bestLag = lag
            }
        }
        val hz = SAMPLE_RATE.toDouble() / bestLag
        return (hz / 320.0).coerceIn(0.0, 1.0)
    }

    private fun goertzelMagnitude(frame: DoubleArray, targetFreq: Float, sampleRate: Int): Double {
        val k = (0.5 + (frame.size * targetFreq / sampleRate)).toInt()
        val omega = (2.0 * PI * k) / frame.size
        val coeff = 2.0 * cos(omega)
        var q1 = 0.0
        var q2 = 0.0
        for (s in frame) {
            val q0 = coeff * q1 - q2 + s
            q2 = q1
            q1 = q0
        }
        val power = q1 * q1 + q2 * q2 - q1 * q2 * coeff
        return sqrt(abs(power)) / frame.size
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        var na = 0f
        var nb = 0f
        val n = minOf(a.size, b.size)
        for (i in 0 until n) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = sqrt((na * nb).toDouble()).toFloat()
        return if (denom < 1e-6f) 0f else (dot / denom).coerceIn(-1f, 1f)
    }

    private fun normalize(v: FloatArray): FloatArray {
        var sumSq = 0.0
        for (x in v) sumSq += x * x
        val norm = sqrt(sumSq).toFloat()
        if (norm < 1e-6f) return v
        return FloatArray(v.size) { v[it] / norm }
    }

    private fun parseVector(csv: String): FloatArray? {
        val parts = csv.split(",").mapNotNull { it.trim().toFloatOrNull() }
        return if (parts.size == FEATURE_DIM) parts.toFloatArray() else null
    }

    fun calculateRms(pcm: ShortArray, count: Int): Double {
        if (count <= 0) return 0.0
        var sumSq = 0.0
        for (i in 0 until count) {
            val s = pcm[i].toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / count)
    }
}
