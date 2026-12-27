package com.ultron.assistant

import android.content.Context
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class VoiceMatchResult(
    val enrolled: Boolean,
    val matched: Boolean,
    val score: Double,
    val reason: String
)

class VoiceProfileManager(context: Context) {
    private val db = UltronDatabaseHelper.getInstance(context)
    private val prefs = UltronPrefs(context)

    @Volatile private var isEnrolling = false
    private val enrollmentSamples = mutableListOf<VoiceFeatureVector>()
    private val lock = Any()

    fun isEnrollmentActive(): Boolean = synchronized(lock) { isEnrolling }

    fun getEnrollmentProgress(): Int = synchronized(lock) { enrollmentSamples.size }

    fun hasProfile(): Boolean = db.getOwnerVoiceProfile() != null

    fun getProfileSummary(): String {
        val profile = db.getOwnerVoiceProfile() ?: return "Not enrolled"
        return "Enrolled for ${profile.ownerName} (${profile.sampleCount} samples, pitch ~${profile.centroid.pitchHzMean.toInt()} Hz)"
    }

    fun startEnrollment(resetExisting: Boolean = true) {
        synchronized(lock) {
            if (resetExisting) {
                db.clearOwnerVoiceProfile()
            }
            enrollmentSamples.clear()
            isEnrolling = true
        }
    }

    fun cancelEnrollment() {
        synchronized(lock) {
            enrollmentSamples.clear()
            isEnrolling = false
        }
    }

    /**
     * Adds one spoken phrase sample during 5-step enrolment.
     * Returns pair of (acceptedSamplesSoFar, finished).
     */
    fun addEnrollmentSample(pcm: ShortArray, sampleRate: Int = 16000): Pair<Int, Boolean> {
        val features = extractFeatures(pcm, sampleRate) ?: return Pair(getEnrollmentProgress(), false)
        synchronized(lock) {
            if (!isEnrolling) return Pair(enrollmentSamples.size, false)
            enrollmentSamples.add(features)
            val count = enrollmentSamples.size
            if (count >= REQUIRED_ENROLLMENT_SAMPLES) {
                val centroid = computeMean(enrollmentSamples)
                val spreads = computeStd(enrollmentSamples, centroid)
                db.saveOwnerVoiceProfile(
                    StoredVoiceProfile(
                        ownerName = prefs.ownerName,
                        sampleCount = count,
                        centroid = centroid,
                        spreads = spreads,
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
                isEnrolling = false
                enrollmentSamples.clear()
                return Pair(REQUIRED_ENROLLMENT_SAMPLES, true)
            }
            return Pair(count, false)
        }
    }

    fun verifySpeaker(pcm: ShortArray, sampleRate: Int = 16000): VoiceMatchResult {
        val profile = db.getOwnerVoiceProfile()
            ?: return VoiceMatchResult(
                enrolled = false,
                matched = true,
                score = 1.0,
                reason = "No voice profile enrolled yet"
            )

        val probe = extractFeatures(pcm, sampleRate)
            ?: return VoiceMatchResult(
                enrolled = true,
                matched = false,
                score = 0.0,
                reason = "Speech sample too short or quiet"
            )

        val c = profile.centroid
        val s = profile.spreads

        // 1. Pitch similarity (if both probe and profile have voiced pitch)
        val pitchSim = if (c.pitchHzMean > 60.0 && probe.pitchHzMean > 60.0) {
            val pitchTol = max(32.0, s.pitchHzMean * 2.8)
            val z = abs(probe.pitchHzMean - c.pitchHzMean) / pitchTol
            exp(-0.5 * z * z)
        } else {
            0.55
        }

        // 2. Spectral centroid & rolloff similarity
        val centroidTol = max(380.0, s.spectralCentroidHz * 2.8)
        val centroidSim = exp(-0.5 * pow2((probe.spectralCentroidHz - c.spectralCentroidHz) / centroidTol))

        val rolloffTol = max(650.0, s.spectralRolloffHz * 2.8)
        val rolloffSim = exp(-0.5 * pow2((probe.spectralRolloffHz - c.spectralRolloffHz) / rolloffTol))

        // 3. ZCR & flatness similarity
        val zcrTol = max(0.05, s.zcrMean * 3.0)
        val zcrSim = exp(-0.5 * pow2((probe.zcrMean - c.zcrMean) / zcrTol))

        val flatTol = max(0.12, s.spectralFlatness * 3.0)
        val flatSim = exp(-0.5 * pow2((probe.spectralFlatness - c.spectralFlatness) / flatTol))

        // 4. 8-band spectral energy cosine similarity (volume-invariant!)
        val bandCosine = cosineSimilarity(probe.bandEnergies, c.bandEnergies)

        // 5. Mild RMS energy check (don't reject owner speaking slightly softer/louder)
        val rmsRatio = if (c.rmsMean > 1e-4) probe.rmsMean / c.rmsMean else 1.0
        val rmsSim = when {
            rmsRatio in 0.25..4.0 -> 1.0
            rmsRatio in 0.12..6.5 -> 0.6
            else -> 0.25
        }

        val combined = (
            pitchSim * 0.30 +
                bandCosine * 0.30 +
                centroidSim * 0.15 +
                rolloffSim * 0.10 +
                zcrSim * 0.05 +
                flatSim * 0.05 +
                rmsSim * 0.05
            ).coerceIn(0.0, 1.0)

        val matched = combined >= MATCH_THRESHOLD
        val reason = "score=${"%.2f".format(combined)} pitch=${probe.pitchHzMean.toInt()}/${c.pitchHzMean.toInt()}Hz bands=${"%.2f".format(bandCosine)}"
        return VoiceMatchResult(
            enrolled = true,
            matched = matched,
            score = combined,
            reason = reason
        )
    }

    fun extractFeatures(pcm: ShortArray, sampleRate: Int = 16000): VoiceFeatureVector? {
        if (pcm.size < sampleRate / 5) return null // require >= 200ms

        val frameSize = 512
        val hopSize = 256
        val bandsCount = 8

        val pitchValues = mutableListOf<Double>()
        val rmsValues = mutableListOf<Double>()
        val zcrValues = mutableListOf<Double>()
        val centroidValues = mutableListOf<Double>()
        val rolloffValues = mutableListOf<Double>()
        val flatnessValues = mutableListOf<Double>()
        val bandTotals = DoubleArray(bandsCount)
        var voicedFrames = 0

        val window = DoubleArray(frameSize) { i ->
            0.54 - 0.46 * cos(2.0 * PI * i / (frameSize - 1))
        }

        val re = DoubleArray(frameSize)
        val im = DoubleArray(frameSize)
        val mag = DoubleArray(frameSize / 2)

        // Overall RMS to set active-frame threshold
        var globalSq = 0.0
        for (sample in pcm) {
            val v = sample / 32768.0
            globalSq += v * v
        }
        val globalRms = sqrt(globalSq / pcm.size)
        if (globalRms < 0.008) return null
        val frameEnergyGate = max(0.010, globalRms * 0.45)

        var peakRms = 0.0
        var start = 0
        while (start + frameSize <= pcm.size) {
            var sq = 0.0
            var zc = 0
            var prev = 0.0
            for (i in 0 until frameSize) {
                val v = pcm[start + i] / 32768.0
                sq += v * v
                if (i > 0 && ((v >= 0 && prev < 0) || (v < 0 && prev >= 0))) zc++
                prev = v
                re[i] = v * window[i]
                im[i] = 0.0
            }
            val rms = sqrt(sq / frameSize)
            if (rms > peakRms) peakRms = rms

            if (rms >= frameEnergyGate) {
                voicedFrames++
                rmsValues.add(rms)
                zcrValues.add(zc.toDouble() / frameSize)

                val pitch = estimatePitchHz(pcm, start, frameSize, sampleRate)
                if (pitch in 75.0..380.0) {
                    pitchValues.add(pitch)
                }

                fftRadix2(re, im)
                var magSum = 0.0
                var weightedFreq = 0.0
                var logSum = 0.0
                var linSum = 0.0
                val half = frameSize / 2
                val binHz = sampleRate.toDouble() / frameSize

                for (k in 1 until half) {
                    val m = sqrt(re[k] * re[k] + im[k] * im[k]) + 1e-9
                    mag[k] = m
                    magSum += m
                    weightedFreq += m * (k * binHz)
                    logSum += ln(m)
                    linSum += m
                }

                val centroid = if (magSum > 0) weightedFreq / magSum else 0.0
                centroidValues.add(centroid)

                val targetRolloff = magSum * 0.85
                var cum = 0.0
                var rolloffHz = sampleRate / 2.0
                for (k in 1 until half) {
                    cum += mag[k]
                    if (cum >= targetRolloff) {
                        rolloffHz = k * binHz
                        break
                    }
                }
                rolloffValues.add(rolloffHz)

                val geoMean = exp(logSum / (half - 1))
                val ariMean = linSum / (half - 1)
                flatnessValues.add((geoMean / max(ariMean, 1e-9)).coerceIn(0.0, 1.0))

                // 8 quasi-logarithmic frequency bands (80 Hz .. 7600 Hz)
                val edges = doubleArrayOf(80.0, 200.0, 380.0, 680.0, 1150.0, 1900.0, 3100.0, 5000.0, 7600.0)
                for (b in 0 until bandsCount) {
                    val lowBin = max(1, (edges[b] / binHz).toInt())
                    val highBin = min(half - 1, (edges[b + 1] / binHz).toInt())
                    var bandEnergy = 0.0
                    var count = 0
                    for (k in lowBin..highBin) {
                        bandEnergy += mag[k] * mag[k]
                        count++
                    }
                    val avg = if (count > 0) bandEnergy / count else 0.0
                    bandTotals[b] += ln(1.0 + avg * 100.0)
                }
            }
            start += hopSize
        }

        if (voicedFrames < 3 || rmsValues.isEmpty()) return null

        val normBands = DoubleArray(bandsCount) { b -> bandTotals[b] / voicedFrames }
        val bandMean = normBands.average()
        if (bandMean > 1e-6) {
            for (b in normBands.indices) {
                normBands[b] = normBands[b] / bandMean
            }
        }

        val pMean = if (pitchValues.isNotEmpty()) pitchValues.average() else 0.0
        val pStd = if (pitchValues.size > 1) {
            sqrt(pitchValues.map { pow2(it - pMean) }.average())
        } else 0.0

        return VoiceFeatureVector(
            pitchHzMean = pMean,
            pitchHzStd = pStd,
            rmsMean = rmsValues.average(),
            rmsPeak = peakRms,
            zcrMean = zcrValues.average(),
            spectralCentroidHz = centroidValues.average(),
            spectralRolloffHz = rolloffValues.average(),
            spectralFlatness = flatnessValues.average(),
            bandEnergies = normBands
        )
    }

    private fun estimatePitchHz(pcm: ShortArray, offset: Int, len: Int, sampleRate: Int): Double {
        val minLag = (sampleRate / 380.0).toInt().coerceAtLeast(10)
        val maxLag = min(len / 2, (sampleRate / 75.0).toInt())
        if (maxLag <= minLag) return 0.0

        var zeroLag = 0.0
        for (i in 0 until len - maxLag) {
            val v = pcm[offset + i] / 32768.0
            zeroLag += v * v
        }
        if (zeroLag < 1e-5) return 0.0

        var bestLag = -1
        var bestCorr = 0.0
        for (lag in minLag..maxLag) {
            var corr = 0.0
            for (i in 0 until len - maxLag) {
                val a = pcm[offset + i] / 32768.0
                val b = pcm[offset + i + lag] / 32768.0
                corr += a * b
            }
            val norm = corr / zeroLag
            if (norm > bestCorr) {
                bestCorr = norm
                bestLag = lag
            }
        }
        return if (bestLag > 0 && bestCorr >= 0.35) sampleRate.toDouble() / bestLag else 0.0
    }

    private fun fftRadix2(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var size = 2
        while (size <= n) {
            val half = size shr 1
            val angle = -2.0 * PI / size
            val wStepRe = cos(angle)
            val wStepIm = sin(angle)
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until half) {
                    val evenIdx = i + k
                    val oddIdx = evenIdx + half
                    val tRe = wRe * re[oddIdx] - wIm * im[oddIdx]
                    val tIm = wRe * im[oddIdx] + wIm * re[oddIdx]
                    re[oddIdx] = re[evenIdx] - tRe
                    im[oddIdx] = im[evenIdx] - tIm
                    re[evenIdx] += tRe
                    im[evenIdx] += tIm
                    val nextWRe = wRe * wStepRe - wIm * wStepIm
                    wIm = wRe * wStepIm + wIm * wStepRe
                    wRe = nextWRe
                }
                i += size
            }
            size = size shl 1
        }
    }

    private fun computeMean(list: List<VoiceFeatureVector>): VoiceFeatureVector {
        val n = list.size.toDouble()
        val bands = DoubleArray(8)
        list.forEach { v ->
            for (i in 0 until 8) bands[i] += v.bandEnergies[i]
        }
        for (i in 0 until 8) bands[i] /= n
        return VoiceFeatureVector(
            pitchHzMean = list.map { it.pitchHzMean }.average(),
            pitchHzStd = list.map { it.pitchHzStd }.average(),
            rmsMean = list.map { it.rmsMean }.average(),
            rmsPeak = list.map { it.rmsPeak }.average(),
            zcrMean = list.map { it.zcrMean }.average(),
            spectralCentroidHz = list.map { it.spectralCentroidHz }.average(),
            spectralRolloffHz = list.map { it.spectralRolloffHz }.average(),
            spectralFlatness = list.map { it.spectralFlatness }.average(),
            bandEnergies = bands
        )
    }

    private fun computeStd(list: List<VoiceFeatureVector>, mean: VoiceFeatureVector): VoiceFeatureVector {
        val bands = DoubleArray(8) { b ->
            sqrt(list.map { pow2(it.bandEnergies[b] - mean.bandEnergies[b]) }.average())
        }
        return VoiceFeatureVector(
            pitchHzMean = sqrt(list.map { pow2(it.pitchHzMean - mean.pitchHzMean) }.average()),
            pitchHzStd = sqrt(list.map { pow2(it.pitchHzStd - mean.pitchHzStd) }.average()),
            rmsMean = sqrt(list.map { pow2(it.rmsMean - mean.rmsMean) }.average()),
            rmsPeak = sqrt(list.map { pow2(it.rmsPeak - mean.rmsPeak) }.average()),
            zcrMean = sqrt(list.map { pow2(it.zcrMean - mean.zcrMean) }.average()),
            spectralCentroidHz = sqrt(list.map { pow2(it.spectralCentroidHz - mean.spectralCentroidHz) }.average()),
            spectralRolloffHz = sqrt(list.map { pow2(it.spectralRolloffHz - mean.spectralRolloffHz) }.average()),
            spectralFlatness = sqrt(list.map { pow2(it.spectralFlatness - mean.spectralFlatness) }.average()),
            bandEnergies = bands
        )
    }

    private fun cosineSimilarity(a: DoubleArray, b: DoubleArray): Double {
        val n = min(a.size, b.size)
        var dot = 0.0
        var magA = 0.0
        var magB = 0.0
        for (i in 0 until n) {
            dot += a[i] * b[i]
            magA += a[i] * a[i]
            magB += b[i] * b[i]
        }
        val denom = sqrt(magA) * sqrt(magB)
        return if (denom > 1e-9) (dot / denom).coerceIn(0.0, 1.0) else 0.0
    }

    private fun pow2(x: Double): Double = x * x

    companion object {
        const val REQUIRED_ENROLLMENT_SAMPLES = 5
        const val MATCH_THRESHOLD = 0.60

        fun pcmToWavBytes(pcm: ShortArray, sampleRate: Int = 16000, channels: Int = 1): ByteArray {
            val dataSize = pcm.size * 2
            val out = ByteArrayOutputStream(44 + dataSize)
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt(36 + dataSize)
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16) // PCM chunk size
            header.putShort(1.toShort()) // PCM format
            header.putShort(channels.toShort())
            header.putInt(sampleRate)
            header.putInt(sampleRate * channels * 2) // byte rate
            header.putShort((channels * 2).toShort()) // block align
            header.putShort(16.toShort()) // bits per sample
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(dataSize)
            out.write(header.array())

            val pcmBuf = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
            for (s in pcm) pcmBuf.putShort(s)
            out.write(pcmBuf.array())
            return out.toByteArray()
        }
    }
}
