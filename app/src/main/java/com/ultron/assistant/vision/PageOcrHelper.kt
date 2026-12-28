package com.ultron.assistant.vision

import android.graphics.Bitmap
import android.graphics.RectF
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume

/**
 * On-device ML Kit OCR helper for page reading and word-position underlining.
 * Handwritten text and angled pages may be inaccurate.
 */
object PageOcrHelper {

    data class WordBox(
        val text: String,
        val rectNormalized: RectF
    )

    data class OcrResult(
        val fullText: String,
        val words: List<WordBox>
    )

    suspend fun recognize(bitmap: Bitmap): OcrResult = suspendCancellableCoroutine { cont ->
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val image = InputImage.fromBitmap(bitmap, 0)
        val w = bitmap.width.toFloat().coerceAtLeast(1f)
        val h = bitmap.height.toFloat().coerceAtLeast(1f)

        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                val words = mutableListOf<WordBox>()
                for (block in visionText.textBlocks) {
                    for (line in block.lines) {
                        for (el in line.elements) {
                            val b = el.boundingBox ?: continue
                            words.add(
                                WordBox(
                                    text = el.text,
                                    rectNormalized = RectF(
                                        b.left / w,
                                        b.top / h,
                                        b.right / w,
                                        b.bottom / h
                                    )
                                )
                            )
                        }
                    }
                }
                recognizer.close()
                if (cont.isActive) {
                    cont.resume(OcrResult(visionText.text.trim(), words))
                }
            }
            .addOnFailureListener {
                recognizer.close()
                if (cont.isActive) {
                    cont.resume(OcrResult("", emptyList()))
                }
            }
    }

    fun findUnderlineRects(ocr: OcrResult, queryPhrases: List<String>): List<RectF> {
        val tokens = queryPhrases
            .flatMap { it.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+")) }
            .filter { it.length >= 3 }
            .toSet()
        if (tokens.isEmpty()) return emptyList()
        return ocr.words
            .filter { wb ->
                val clean = wb.text.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
                clean in tokens
            }
            .map { it.rectNormalized }
    }
}
