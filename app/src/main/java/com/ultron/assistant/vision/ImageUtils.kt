package com.ultron.assistant.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

object ImageUtils {

    fun loadOrientedBitmap(context: Context, uri: Uri, maxDim: Int = 1280): Bitmap? {
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, boundsOpts)
            }
            var sample = 1
            while (boundsOpts.outWidth / sample > maxDim || boundsOpts.outHeight / sample > maxDim) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val raw = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return null

            val rotation = context.contentResolver.openInputStream(uri)?.use { ins ->
                val exif = ExifInterface(ins)
                when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f

            if (rotation == 0f) return raw
            val m = Matrix().apply { postRotate(rotation) }
            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
            if (rotated !== raw) raw.recycle()
            rotated
        } catch (_: Exception) {
            null
        }
    }

    fun saveInternalPhoto(context: Context, bitmap: Bitmap, prefix: String = "ultron"): File {
        val dir = File(context.filesDir, "ultron_photos")
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, "${prefix}_${System.currentTimeMillis()}.jpg")
        FileOutputStream(file).use { fos ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 88, fos)
        }
        return file
    }

    fun bitmapToJpegBytes(bitmap: Bitmap, quality: Int = 82): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    /**
     * Ranks photos purely by sharpness (Laplacian variance) and lighting (distance from ideal mid exposure).
     * NO face recognition is performed.
     */
    fun qualityScore(bitmap: Bitmap): Triple<Double, Double, Double> {
        val small = Bitmap.createScaledBitmap(bitmap, 200, 200, true)
        val w = small.width
        val h = small.height
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        small.recycle()

        val luma = DoubleArray(w * h)
        var sumLuma = 0.0
        for (i in pixels.indices) {
            val px = pixels[i]
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            val y = 0.299 * r + 0.587 * g + 0.114 * b
            luma[i] = y
            sumLuma += y
        }
        val meanLuma = sumLuma / luma.size
        // Ideal mid-exposure around 128; penalize overly dark or blown-out frames
        val lightingScore = (100.0 - abs(meanLuma - 128.0) * 0.78).coerceIn(0.0, 100.0)

        // Laplacian variance across interior pixels as sharpness metric
        var lapSum = 0.0
        var lapSqSum = 0.0
        var count = 0
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val idx = y * w + x
                val lap = 4 * luma[idx] - luma[idx - 1] - luma[idx + 1] - luma[idx - w] - luma[idx + w]
                lapSum += lap
                lapSqSum += lap * lap
                count++
            }
        }
        val lapMean = lapSum / count.coerceAtLeast(1)
        val lapVar = (lapSqSum / count.coerceAtLeast(1)) - lapMean * lapMean
        val sharpnessScore = (lapVar / 12.0).coerceIn(0.0, 100.0)

        val combined = sharpnessScore * 0.65 + lightingScore * 0.35
        return Triple(combined, sharpnessScore, lightingScore)
    }
}
