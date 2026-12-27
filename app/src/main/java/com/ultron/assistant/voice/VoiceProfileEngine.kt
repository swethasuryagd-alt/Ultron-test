package com.ultron.assistant.voice

import com.ultron.assistant.core.UltronDatabase
import com.ultron.assistant.core.VoiceSampleRecord
import org.json.JSONArray
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class VoiceFeatures(
    val vector: DoubleArray,
    val pitchMean: Double,
    val pitchStd: Double,
    val energyMean: Double,
    val energyStd: Double,
    val voicedRatio: Double,
    val modulationCv: Double,
    val flatnessMean: Double,
    val durationSec: Double
)

data class VerificationResult(
    val matched: Boolean,
    val isBackgroundNoise: Boolean,
    val score: Double,
    val reason: String
)

/**
 * On-device speaker verification engine (pitch, energy, spectral/MFCC features).
 * Pure Kotlin DSP with zero third-party SDKs. Runs BEFORE any transcription (rule 8).
 */
class VoiceProfileEngine(private val db: UltronDatabase) {

    companion object {
        const val SAMPLE_RATE = 16000
        private const val FRAME_SIZE = 400      // 25 ms
        private const val HOP_SIZE = 160        // 10 ms
        private const val FFT_SIZE = 512
        private const val NUM_MEL_FILTERS = 26
        private const val NUM_MFCC = 13
        private const val MIN_PITCH_HZ = 75.0
        private const val MAX_PITCH_HZ = 420.0
        private const val MIN_VOICED_RATIO = 0.22
        private const val MIN_DURATION_SEC = 0.45
        private const val MIN_MODULATION_CV = 0.22
        private const val MAX_PITCH_STD_HZ = 105.0
        private const val MIN_RMS_ABS = 0.008
    }

    private val hamming = DoubleArray(FRAME_SIZE) { i ->
        0.54 - 0.46 * cos(2.0 * PI * i / (FRAME_SIZE - 1))
    }

    private val melFilters: Array<DoubleArray> = buildMelFilterBank(
        NUM_MEL_FILTERS, FFT_SIZE, SAMPLE_RATE.toDouble(), 80.0, 7600.0
    )

    private val dctTable: Array<DoubleArray> = Array(NUM_MFCC) { c ->
        DoubleArray(NUM_MEL_FILTERS) { m ->
            cos(PI * c * (m + 0.5) / NUM_MEL_FILTERS)
        }
    }

    /**
     * Checks whether a raw frame chunk contains likely human speech energy (quick VAD gate).
     */
    fun computeRms(pcm: ShortArray, length: Int = pcm.size): Double {
        if (length <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until length) {
            val s = pcm[i] / 32768.0
            sum += s * s
        }
        return sqrt(sum / length)
    }

    /**
     * Extracts pitch, energy, and spectral/MFCC features from 16 kHz mono PCM.
     * Returns null if clip is too short or silence.
     */
    fun extractFeatures(pcm: ShortArray): VoiceFeatures? {
        val durationSec = pcm.size.toDouble() / SAMPLE_RATE
        if (durationSec < MIN_DURATION_SEC || pcm.size < FRAME_SIZE * 2) return null

        val norm = DoubleArray(pcm.size) { pcm[it] / 32768.0 }

        // Pre-pass: estimate adaptive noise floor from lower 20th percentile of frame RMS
        val numFrames = (norm.size - FRAME_SIZE) / HOP_SIZE + 1
        if (numFrames < 10) return null

        val frameRms = DoubleArray(numFrames)
        for (f in 0 until numFrames) {
            val offset = f * HOP_SIZE
            var sq = 0.0
            for (i in 0 until FRAME_SIZE) {
                val s = norm[offset + i]
                sq += s * s
            }
            frameRms[f] = sqrt(sq / FRAME_SIZE)
        }
        val sortedRms = frameRms.sorted()
        val noiseFloor = max(MIN_RMS_ABS, sortedRms[(sortedRms.size * 0.2).toInt().coerceIn(0, sortedRms.lastIndex)])
        val speechGate = max(noiseFloor * 2.2, MIN_RMS_ABS * 1.8)

        val mfccFrames = mutableListOf<DoubleArray>()
        val pitches = mutableListOf<Double>()
        val centroids = mutableListOf<Double>()
        val rolloffs = mutableListOf<Double>()
        val zcrs = mutableListOf<Double>()
        val vocalRatios = mutableListOf<Double>()
        val flatnessList = mutableListOf<Double>()
        val activeEnergies = mutableListOf<Double>()

        val minLag = (SAMPLE_RATE / MAX_PITCH_HZ).toInt()
        val maxLag = (SAMPLE_RATE / MIN_PITCH_HZ).toInt()

        var voicedFrames = 0
        var activeFrames = 0

        val real = DoubleArray(FFT_SIZE)
        val imag = DoubleArray(FFT_SIZE)
        val power = DoubleArray(FFT_SIZE / 2 + 1)

        for (f in 0 until numFrames) {
            val rms = frameRms[f]
            if (rms < speechGate) continue
            activeFrames++
            activeEnergies.add(rms)

            val offset = f * HOP_SIZE

            // Zero-crossing rate
            var crossings = 0
            for (i in 1 until FRAME_SIZE) {
                val prev = norm[offset + i - 1]
                val curr = norm[offset + i]
                if ((prev >= 0 && curr < 0) || (prev < 0 && curr >= 0)) crossings++
            }
            val zcr = crossings.toDouble() / FRAME_SIZE

            // Window + FFT
            for (i in 0 until FFT_SIZE) {
                real[i] = if (i < FRAME_SIZE) {
                    val sample = norm[offset + i]
                    // Mild pre-emphasis (0.97)
                    val pre = if (i > 0) sample - 0.97 * norm[offset + i - 1] else sample
                    pre * hamming[i]
                } else 0.0
                imag[i] = 0.0
            }
            fftInPlace(real, imag)

            var totalEnergy = 1e-12
            var vocalEnergy = 0.0
            var weightedFreq = 0.0
            var logSum = 0.0
            val binHz = SAMPLE_RATE.toDouble() / FFT_SIZE

            for (k in 0..FFT_SIZE / 2) {
                val p = real[k] * real[k] + imag[k] * imag[k]
                power[k] = p
                totalEnergy += p
                val hz = k * binHz
                if (hz in 250.0..3400.0) vocalEnergy += p
                weightedFreq += hz * p
                logSum += ln(p + 1e-12)
            }

            val vocalRatio = vocalEnergy / totalEnergy
            val centroid = (weightedFreq / totalEnergy) / (SAMPLE_RATE / 2.0)
            val geoMean = exp(logSum / (FFT_SIZE / 2 + 1))
            val arithMean = totalEnergy / (FFT_SIZE / 2 + 1)
            val flatness = (geoMean / (arithMean + 1e-12)).coerceIn(0.0, 1.0)

            // 85% Spectral rolloff
            var cumulative = 0.0
            val rolloffTarget = totalEnergy * 0.85
            var rolloffBin = FFT_SIZE / 2
            for (k in 0..FFT_SIZE / 2) {
                cumulative += power[k]
                if (cumulative >= rolloffTarget) {
                    rolloffBin = k
                    break
                }
            }
            val rolloff = rolloffBin.toDouble() / (FFT_SIZE / 2)

            // Normalized autocorrelation for pitch (F0) on un-emphasized windowed signal
            var energy0 = 1e-12
            for (i in 0 until FRAME_SIZE) {
                val s = norm[offset + i]
                energy0 += s * s
            }
            var bestLag = -1
            var bestCorr = 0.0
            for (lag in minLag..min(maxLag, FRAME_SIZE / 2)) {
                var corr = 0.0
                var eShift = 1e-12
                val limit = FRAME_SIZE - lag
                for (i in 0 until limit) {
                    val a = norm[offset + i]
                    val b = norm[offset + i + lag]
                    corr += a * b
                    eShift += b * b
                }
                val normCorr = corr / sqrt(energy0 * eShift)
                if (normCorr > bestCorr) {
                    bestCorr = normCorr
                    bestLag = lag
                }
            }

            val isVoiced = vocalRatio >= 0.45 && flatness <= 0.52 && bestCorr >= 0.32 && bestLag > 0
            if (isVoiced) {
                voicedFrames++
                pitches.add(SAMPLE_RATE.toDouble() / bestLag)
            }

            // Compute MFCC for active speech-like frames
            if (vocalRatio >= 0.35 && flatness <= 0.62) {
                val logMel = DoubleArray(NUM_MEL_FILTERS) { m ->
                    val filt = melFilters[m]
                    var sum = 1e-12
                    for (k in 0..FFT_SIZE / 2) sum += power[k] * filt[k]
                    ln(sum)
                }
                val mfcc = DoubleArray(NUM_MFCC) { c ->
                    var sum = 0.0
                    val row = dctTable[c]
                    for (m in 0 until NUM_MEL_FILTERS) sum += logMel[m] * row[m]
                    sum
                }
                mfccFrames.add(mfcc)
                centroids.add(centroid)
                rolloffs.add(rolloff)
                zcrs.add(zcr)
                vocalRatios.add(vocalRatio)
                flatnessList.add(flatness)
            }
        }

        if (activeFrames < 6 || mfccFrames.size < 6) return null

        val energyMean = mean(activeEnergies)
        val energyStd = std(activeEnergies, energyMean)
        val modulationCv = if (energyMean > 1e-6) energyStd / energyMean else 0.0
        val pitchMean = if (pitches.isNotEmpty()) mean(pitches) else 0.0
        val pitchStd = if (pitches.size >= 3) std(pitches, pitchMean) else 0.0
        val voicedRatio = voicedFrames.toDouble() / activeFrames
        val flatnessMean = mean(flatnessList)

        // Assemble 34-dim feature vector: 13 MFCC mean + 13 MFCC std + 8 spectral/energy summaries
        val rawVec = DoubleArray(NUM_MFCC * 2 + 8)
        for (c in 0 until NUM_MFCC) {
            val vals = mfccFrames.map { it[c] }
            val m = mean(vals)
            rawVec[c] = m
            rawVec[NUM_MFCC + c] = std(vals, m)
        }
        val cMean = mean(centroids)
        val rMean = mean(rolloffs)
        val zMean = mean(zcrs)
        var base = NUM_MFCC * 2
        rawVec[base++] = cMean * 6.0
        rawVec[base++] = std(centroids, cMean) * 6.0
        rawVec[base++] = rMean * 4.0
        rawVec[base++] = std(rolloffs, rMean) * 4.0
        rawVec[base++] = zMean * 10.0
        rawVec[base++] = std(zcrs, zMean) * 10.0
        rawVec[base++] = mean(vocalRatios) * 3.0
        rawVec[base] = (log10(energyMean + 1e-6) + 2.5) * 1.5

        return VoiceFeatures(
            vector = l2Normalize(rawVec),
            pitchMean = pitchMean,
            pitchStd = pitchStd,
            energyMean = energyMean,
            energyStd = energyStd,
            voicedRatio = voicedRatio,
            modulationCv = modulationCv,
            flatnessMean = flatnessMean,
            durationSec = durationSec
        )
    }

    /**
     * Checks if clip is clean owner speech worth saving during 5-phrase enrolment.
     */
    fun saveEnrolmentSample(sampleIndex: Int, pcm: ShortArray): Pair<Boolean, String> {
        val f = extractFeatures(pcm)
            ?: return Pair(false, "Too quiet or too short. Please speak clearly for about 2 seconds.")
        if (f.voicedRatio < MIN_VOICED_RATIO) {
            return Pair(false, "Background noise detected. Speak closer to the mic in a quieter moment.")
        }
        if (f.pitchMean < MIN_PITCH_HZ || f.pitchMean > MAX_PITCH_HZ) {
            return Pair(false, "Could not lock onto your voice pitch. Please repeat the phrase.")
        }
        db.saveVoiceSample(
            sampleIndex = sampleIndex,
            vector = f.vector,
            pitchMean = f.pitchMean,
            pitchStd = f.pitchStd,
            energyMean = f.energyMean,
            energyStd = f.energyStd,
            voicedRatio = f.voicedRatio
        )
        return Pair(true, "Sample $sampleIndex saved locally.")
    }

    /**
     * Verifies a raw PCM clip against the enrolled 5-sample owner voice profile.
     * Rules 7, 8, 9, 10 enforced strictly.
     */
    fun verify(pcm: ShortArray): VerificationResult {
        val samples = db.getVoiceSamples()
        if (samples.size < 5) {
            return VerificationResult(
                matched = false,
                isBackgroundNoise = false,
                score = 0.0,
                reason = "Voice profile not enrolled yet (${samples.size}/5)."
            )
        }

        val features = extractFeatures(pcm)
            ?: return VerificationResult(
                matched = false,
                isBackgroundNoise = true,
                score = 0.0,
                reason = "Background sound ignored"
            )

        // Reject background sounds (TV, fan, music) with no clean owner voice (rule 10)
        if (features.voicedRatio < MIN_VOICED_RATIO ||
            features.modulationCv < MIN_MODULATION_CV ||
            features.flatnessMean > 0.56 ||
            features.pitchMean <= 0.0 ||
            features.pitchStd > MAX_PITCH_STD_HZ
        ) {
            return VerificationResult(
                matched = false,
                isBackgroundNoise = true,
                score = 0.0,
                reason = "Background sound ignored"
            )
        }

        val parsedVectors = samples.mapNotNull { parseVector(it.vectorJson) }
        if (parsedVectors.isEmpty()) {
            return VerificationResult(false, false, 0.0, "Voice profile unreadable")
        }

        // Compute centroid vector across 5 enrolled phrases
        val dim = parsedVectors[0].size
        val centroid = DoubleArray(dim)
        for (v in parsedVectors) {
            if (v.size == dim) {
                for (i in 0 until dim) centroid[i] += v[i]
            }
        }
        val normCentroid = l2Normalize(centroid)

        val cosCentroid = cosineSimilarity(features.vector, normCentroid)
        val cosBest = parsedVectors.maxOf { cosineSimilarity(features.vector, it) }
        val spectralScore = (cosCentroid * 0.65 + cosBest * 0.35).coerceIn(0.0, 1.0)

        // Pitch distance penalty (guards against different gender/age/speaker voices)
        val ownerPitchMean = samples.map { it.pitchMean }.average()
        val ownerPitchSpread = max(18.0, samples.map { it.pitchStd }.average() + 10.0)
        val pitchDiff = kotlin.math.abs(features.pitchMean - ownerPitchMean)
        val pitchRatio = pitchDiff / ownerPitchSpread
        val pitchScore = exp(-0.35 * pitchRatio * pitchRatio).coerceIn(0.0, 1.0)

        // Voiced consistency bonus/penalty
        val ownerVoiced = samples.map { it.voicedRatio }.average()
        val voicedDiff = kotlin.math.abs(features.voicedRatio - ownerVoiced)
        val voicedScore = (1.0 - voicedDiff).coerceIn(0.4, 1.0)

        // Combined verification score
        val finalScore = (spectralScore * 0.66 + pitchScore * 0.24 + voicedScore * 0.10).coerceIn(0.0, 1.0)
        val threshold = db.getSetting(UltronDatabase.KEY_VOICE_THRESHOLD, "0.78").toDoubleOrNull() ?: 0.78

        val matched = finalScore >= threshold && pitchDiff <= max(55.0, ownerPitchSpread * 2.2)
        return VerificationResult(
            matched = matched,
            isBackgroundNoise = false,
            score = finalScore,
            reason = if (matched) {
                "Owner matched (score=${"%.2f".format(finalScore)})"
            } else {
                "Voice not recognised, ignored (score=${"%.2f".format(finalScore)})"
            }
        )
    }

    private fun parseVector(json: String): DoubleArray? {
        return try {
            val arr = JSONArray(json)
            DoubleArray(arr.length()) { arr.getDouble(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun cosineSimilarity(a: DoubleArray, b: DoubleArray): Double {
        if (a.size != b.size || a.isEmpty()) return 0.0
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = sqrt(na * nb)
        return if (denom > 1e-12) dot / denom else 0.0
    }

    private fun l2Normalize(vec: DoubleArray): DoubleArray {
        var norm = 0.0
        for (v in vec) norm += v * v
        norm = sqrt(norm)
        if (norm < 1e-12) return vec
        return DoubleArray(vec.size) { vec[it] / norm }
    }

    private fun mean(list: List<Double>): Double = if (list.isEmpty()) 0.0 else list.sum() / list.size

    private fun std(list: List<Double>, m: Double): Double {
        if (list.size < 2) return 0.0
        var sum = 0.0
        for (v in list) {
            val d = v - m
            sum += d * d
        }
        return sqrt(sum / list.size)
    }

    private fun hzToMel(hz: Double): Double = 2595.0 * log10(1.0 + hz / 700.0)
    private fun melToHz(mel: Double): Double = 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0)

    private fun buildMelFilterBank(
        numFilters: Int,
        fftSize: Int,
        sampleRate: Double,
        lowFreq: Double,
        highFreq: Double
    ): Array<DoubleArray> {
        val lowMel = hzToMel(lowFreq)
        val highMel = hzToMel(highFreq)
        val melPoints = DoubleArray(numFilters + 2) { i ->
            melToHz(lowMel + (highMel - lowMel) * i / (numFilters + 1))
        }
        val bins = IntArray(numFilters + 2) { i ->
            ((fftSize + 1) * melPoints[i] / sampleRate).toInt().coerceIn(0, fftSize / 2)
        }
        return Array(numFilters) { m ->
            val filter = DoubleArray(fftSize / 2 + 1)
            val left = bins[m]
            val center = bins[m + 1]
            val right = bins[m + 2]
            if (center > left) {
                for (k in left until center) {
                    filter[k] = (k - left).toDouble() / (center - left)
                }
            }
            if (right > center) {
                for (k in center until right) {
                    filter[k] = (right - k).toDouble() / (right - center)
                }
            }
            filter
        }
    }

    /**
     * Iterative radix-2 Cooley-Tukey FFT in place.
     */
    private fun fftInPlace(real: DoubleArray, imag: DoubleArray) {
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
            val angle = -2.0 * PI / len
            val wLenR = cos(angle)
            val wLenI = sin(angle)
            var i = 0
            while (i < n) {
                var wR = 1.0
                var wI = 0.0
                val half = len / 2
                for (k in 0 until half) {
                    val uR = real[i + k]
                    val uI = imag[i + k]
                    val vR = real[i + k + half] * wR - imag[i + k + half] * wI
                    val vI = real[i + k + half] * wI + imag[i + k + half] * wR
                    real[i + k] = uR + vR
                    imag[i + k] = uI + vI
                    real[i + k + half] = uR - vR
                    imag[i + k + half] = uI - vI
                    val nextWR = wR * wLenR - wI * wLenI
                    wI = wR * wLenI + wI * wLenR
                    wR = nextWR
                }
                i += len
            }
            len = len shl 1
        }
    }
}
