package com.ultron.assistant

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lightweight on-device speaker feature extractor and verifier.
 * Extracts pitch (F0 via autocorrelation), energy (RMS), zero-crossing rate,
 * spectral centroid, spectral rolloff, and 12-band log spectral energies (via radix-2 FFT).
 */
object VoiceProfile {

    const val SAMPLE_RATE = 16000
    const val NUM_BANDS = 12
    private const val FRAME_SIZE = 512
    private const val HOP_SIZE = 256
    private const val MIN_PITCH_HZ = 70.0
    private const val MAX_PITCH_HZ = 360.0

    data class Features(
        val pitchHz: Double,
        val energy: Double,
        val zcr: Double,
        val spectralCentroid: Double,
        val spectralRolloff: Double,
        val bands: DoubleArray
    )

    data class Profile(
        val pitchMean: Double,
        val pitchStd: Double,
        val energyMean: Double,
        val energyStd: Double,
        val zcrMean: Double,
        val zcrStd: Double,
        val centroidMean: Double,
        val centroidStd: Double,
        val rolloffMean: Double,
        val rolloffStd: Double,
        val bandsMean: DoubleArray,
        val bandsStd: DoubleArray,
        val sampleCount: Int,
        val updatedAt: Long = System.currentTimeMillis()
    )

    data class MatchResult(
        val matched: Boolean,
        val score: Double,
        val reason: String
    )

    private val hann = DoubleArray(FRAME_SIZE) { i ->
        0.5 * (1.0 - cos(2.0 * PI * i / (FRAME_SIZE - 1)))
    }

    /** Extract voice features from 16-bit mono PCM audio at 16 kHz. */
    fun extract(pcm: ShortArray, sampleRate: Int = SAMPLE_RATE): Features? {
        if (pcm.size < FRAME_SIZE * 2) return null

        val norm = DoubleArray(pcm.size) { pcm[it] / 32768.0 }

        // Compute per-frame energy to pick voiced frames only
        val frameEnergies = mutableListOf<Double>()
        val frameOffsets = mutableListOf<Int>()
        var offset = 0
        while (offset + FRAME_SIZE <= norm.size) {
            var sumSq = 0.0
            for (i in 0 until FRAME_SIZE) {
                val s = norm[offset + i]
                sumSq += s * s
            }
            val rms = sqrt(sumSq / FRAME_SIZE)
            frameEnergies.add(rms)
            frameOffsets.add(offset)
            offset += HOP_SIZE
        }
        if (frameEnergies.isEmpty()) return null

        val maxE = frameEnergies.maxOrNull() ?: 0.0
        if (maxE < 0.015) return null
        val voicedThreshold = max(0.012, maxE * 0.25)

        val pitches = mutableListOf<Double>()
        val energies = mutableListOf<Double>()
        val zcrs = mutableListOf<Double>()
        val centroids = mutableListOf<Double>()
        val rolloffs = mutableListOf<Double>()
        val bandSums = DoubleArray(NUM_BANDS)
        var voicedFrames = 0

        val real = DoubleArray(FRAME_SIZE)
        val imag = DoubleArray(FRAME_SIZE)
        val mag = DoubleArray(FRAME_SIZE / 2)

        for (f in frameOffsets.indices) {
            val e = frameEnergies[f]
            if (e < voicedThreshold) continue
            val start = frameOffsets[f]

            // Pitch via autocorrelation
            val pitch = estimatePitch(norm, start, FRAME_SIZE, sampleRate)
            if (pitch in MIN_PITCH_HZ..MAX_PITCH_HZ) {
                pitches.add(pitch)
            }

            // ZCR
            var crossings = 0
            for (i in 1 until FRAME_SIZE) {
                val a = norm[start + i - 1]
                val b = norm[start + i]
                if ((a >= 0 && b < 0) || (a < 0 && b >= 0)) crossings++
            }
            zcrs.add(crossings.toDouble() / FRAME_SIZE)
            energies.add(e)

            // Windowed FFT for spectral features
            for (i in 0 until FRAME_SIZE) {
                real[i] = norm[start + i] * hann[i]
                imag[i] = 0.0
            }
            fft(real, imag)

            var totalMag = 0.0
            var weightedFreq = 0.0
            val binHz = sampleRate.toDouble() / FRAME_SIZE
            for (k in 0 until FRAME_SIZE / 2) {
                val m = sqrt(real[k] * real[k] + imag[k] * imag[k])
                mag[k] = m
                totalMag += m
                weightedFreq += m * (k * binHz)
            }
            if (totalMag > 1e-9) {
                centroids.add(weightedFreq / totalMag)
                var cum = 0.0
                var rollBin = FRAME_SIZE / 2 - 1
                val target = 0.85 * totalMag
                for (k in 0 until FRAME_SIZE / 2) {
                    cum += mag[k]
                    if (cum >= target) {
                        rollBin = k
                        break
                    }
                }
                rolloffs.add(rollBin * binHz)

                // 12 log-spaced frequency bands from 80 Hz to 7600 Hz (normalized shape)
                val rawBands = DoubleArray(NUM_BANDS)
                var bandNorm = 0.0
                val lowLog = ln(80.0)
                val highLog = ln(min(7600.0, sampleRate / 2.0 - 100.0))
                for (b in 0 until NUM_BANDS) {
                    val f0 = kotlin.math.exp(lowLog + (highLog - lowLog) * b / NUM_BANDS)
                    val f1 = kotlin.math.exp(lowLog + (highLog - lowLog) * (b + 1) / NUM_BANDS)
                    val k0 = max(1, (f0 / binHz).toInt())
                    val k1 = min(FRAME_SIZE / 2 - 1, max(k0 + 1, (f1 / binHz).toInt()))
                    var bSum = 0.0
                    for (k in k0..k1) bSum += mag[k] * mag[k]
                    val logE = ln(1.0 + bSum / (k1 - k0 + 1) * 100.0)
                    rawBands[b] = logE
                    bandNorm += logE * logE
                }
                val inv = if (bandNorm > 1e-9) 1.0 / sqrt(bandNorm) else 0.0
                for (b in 0 until NUM_BANDS) {
                    bandSums[b] += rawBands[b] * inv
                }
                voicedFrames++
            }
        }

        if (voicedFrames < 3 || pitches.isEmpty()) return null

        val bandsAvg = DoubleArray(NUM_BANDS) { bandSums[it] / voicedFrames }
        return Features(
            pitchHz = median(pitches),
            energy = energies.average(),
            zcr = zcrs.average(),
            spectralCentroid = centroids.average(),
            spectralRolloff = rolloffs.average(),
            bands = bandsAvg
        )
    }

    /** Build a single owner Profile from multiple enrollment samples (5 recommended). */
    fun buildProfile(samples: List<Features>): Profile {
        require(samples.isNotEmpty()) { "At least one voice sample is required" }
        val pitches = samples.map { it.pitchHz }
        val energies = samples.map { it.energy }
        val zcrs = samples.map { it.zcr }
        val centroids = samples.map { it.spectralCentroid }
        val rolloffs = samples.map { it.spectralRolloff }

        val bandsMean = DoubleArray(NUM_BANDS)
        val bandsStd = DoubleArray(NUM_BANDS)
        for (b in 0 until NUM_BANDS) {
            val vals = samples.map { it.bands[b] }
            bandsMean[b] = vals.average()
            bandsStd[b] = max(0.03, stdDev(vals))
        }

        return Profile(
            pitchMean = pitches.average(),
            pitchStd = max(18.0, stdDev(pitches)),
            energyMean = energies.average(),
            energyStd = max(0.02, stdDev(energies)),
            zcrMean = zcrs.average(),
            zcrStd = max(0.02, stdDev(zcrs)),
            centroidMean = centroids.average(),
            centroidStd = max(250.0, stdDev(centroids)),
            rolloffMean = rolloffs.average(),
            rolloffStd = max(500.0, stdDev(rolloffs)),
            bandsMean = bandsMean,
            bandsStd = bandsStd,
            sampleCount = samples.size
        )
    }

    /**
     * Compare a captured utterance against the enrolled owner profile.
     * Combines cosine similarity of spectral band shape, pitch distance,
     * spectral centroid/rolloff distance, and ZCR consistency.
     */
    fun verify(profile: Profile, candidate: Features): MatchResult {
        val bandCosine = cosineSimilarity(profile.bandsMean, candidate.bands)
        val pitchDiffRatio = abs(candidate.pitchHz - profile.pitchMean) / max(1.0, profile.pitchMean)
        val centroidZ = abs(candidate.spectralCentroid - profile.centroidMean) / max(250.0, profile.centroidStd * 2.2)
        val rolloffZ = abs(candidate.spectralRolloff - profile.rolloffMean) / max(500.0, profile.rolloffStd * 2.2)
        val zcrZ = abs(candidate.zcr - profile.zcrMean) / max(0.025, profile.zcrStd * 2.5)
        // Energy varies more with mic distance, so give it a small weight only
        val energyRatio = abs(candidate.energy - profile.energyMean) / max(0.03, profile.energyMean)

        // Composite score in [0..1]
        val pitchScore = (1.0 - (pitchDiffRatio / 0.42)).coerceIn(0.0, 1.0)
        val specScore = ((bandCosine - 0.72) / 0.28).coerceIn(0.0, 1.0)
        val timbreScore = (1.0 - ((centroidZ + rolloffZ + zcrZ) / 7.5)).coerceIn(0.0, 1.0)
        val energyScore = (1.0 - (energyRatio / 2.5)).coerceIn(0.0, 1.0)

        val total = 0.40 * specScore + 0.35 * pitchScore + 0.20 * timbreScore + 0.05 * energyScore
        val matched = total >= 0.56 && bandCosine >= 0.82 && pitchDiffRatio <= 0.38

        val reason = if (matched) {
            "Matched owner (score=${"%.2f".format(total)}, pitch=${candidate.pitchHz.toInt()}Hz vs ${profile.pitchMean.toInt()}Hz, spec=${"%.2f".format(bandCosine)})"
        } else {
            "Did not match owner (score=${"%.2f".format(total)}, pitch=${candidate.pitchHz.toInt()}Hz vs ${profile.pitchMean.toInt()}Hz, spec=${"%.2f".format(bandCosine)})"
        }
        return MatchResult(matched, total, reason)
    }

    private fun estimatePitch(norm: DoubleArray, start: Int, len: Int, sampleRate: Int): Double {
        val minLag = (sampleRate / MAX_PITCH_HZ).toInt()
        val maxLag = min(len - 2, (sampleRate / MIN_PITCH_HZ).toInt())
        var bestLag = -1
        var bestCorr = 0.0
        var zeroLag = 0.0
        for (i in 0 until len) {
            val s = norm[start + i]
            zeroLag += s * s
        }
        if (zeroLag < 1e-6) return 0.0

        for (lag in minLag..maxLag) {
            var corr = 0.0
            val count = len - lag
            for (i in 0 until count) {
                corr += norm[start + i] * norm[start + i + lag]
            }
            val normalized = corr / zeroLag
            if (normalized > bestCorr) {
                bestCorr = normalized
                bestLag = lag
            }
        }
        return if (bestLag > 0 && bestCorr > 0.30) sampleRate.toDouble() / bestLag else 0.0
    }

    private fun fft(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wlenR = cos(ang)
            val wlenI = sin(ang)
            var i = 0
            while (i < n) {
                var wR = 1.0
                var wI = 0.0
                for (k in 0 until len / 2) {
                    val uR = real[i + k]
                    val uI = imag[i + k]
                    val vR = real[i + k + len / 2] * wR - imag[i + k + len / 2] * wI
                    val vI = real[i + k + len / 2] * wI + imag[i + k + len / 2] * wR
                    real[i + k] = uR + vR
                    imag[i + k] = uI + vI
                    real[i + k + len / 2] = uR - vR
                    imag[i + k + len / 2] = uI - vI
                    val nextWR = wR * wlenR - wI * wlenI
                    wI = wR * wlenI + wI * wlenR
                    wR = nextWR
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun cosineSimilarity(a: DoubleArray, b: DoubleArray): Double {
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        val len = min(a.size, b.size)
        for (i in 0 until len) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = sqrt(na) * sqrt(nb)
        return if (denom > 1e-9) dot / denom else 0.0
    }

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 0) (s[m - 1] + s[m]) / 2.0 else s[m]
    }

    private fun stdDev(values: List<Double>): Double {
        if (values.size <= 1) return 0.0
        val mean = values.average()
        val variance = values.sumOf { (it - mean) * (it - mean) } / (values.size - 1)
        return sqrt(variance)
    }
}
