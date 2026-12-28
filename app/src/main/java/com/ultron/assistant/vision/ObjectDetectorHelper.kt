package com.ultron.assistant.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * On-device TensorFlow Lite object detector using bundled assets/models/object_detector.tflite
 * (official EfficientDet-Lite0). Supports confidence threshold 0.50f and reports FPS + counts.
 *
 * Honest limit: on-device detection can miss objects; small items like pencils and erasers
 * may be missed or labelled with low confidence.
 */
class ObjectDetectorHelper(
    context: Context,
    var confidenceThreshold: Float = 0.50f
) {
    data class Detection(
        val label: String,
        val confidence: Float,
        val boxNormalized: RectF // [0..1] left, top, right, bottom
    )

    data class DetectionFrame(
        val detections: List<Detection>,
        val counts: Map<String, Int>,
        val inferenceMs: Long
    )

    private var interpreter: Interpreter? = null
    private var inputWidth = 320
    private var inputHeight = 320
    private var inputDataType = DataType.UINT8
    var isModelLoaded: Boolean = false
        private set
    var loadError: String = ""
        private set

    init {
        try {
            val mapped = loadModelFile(context, "models/object_detector.tflite")
            val options = Interpreter.Options().apply {
                setNumThreads(4)
            }
            val interp = Interpreter(mapped, options)
            val inputTensor = interp.getInputTensor(0)
            val shape = inputTensor.shape() // [1, H, W, 3]
            if (shape.size == 4) {
                inputHeight = shape[1]
                inputWidth = shape[2]
            }
            inputDataType = inputTensor.dataType()
            interpreter = interp
            isModelLoaded = true
        } catch (e: Throwable) {
            isModelLoaded = false
            loadError = e.message ?: "Could not load TFLite model"
        }
    }

    private fun loadModelFile(context: Context, assetPath: String): MappedByteBuffer {
        val afd = context.assets.openFd(assetPath)
        FileInputStream(afd.fileDescriptor).use { fis ->
            val channel = fis.channel
            return channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
        }
    }

    @Synchronized
    fun detect(bitmap: Bitmap): DetectionFrame {
        val interp = interpreter ?: return DetectionFrame(emptyList(), emptyMap(), 0L)
        val start = System.currentTimeMillis()

        val scaled = Bitmap.createScaledBitmap(bitmap, inputWidth, inputHeight, true)
        val inputBuffer = bitmapToInputBuffer(scaled)

        val outputCount = interp.outputTensorCount
        val results = mutableListOf<Detection>()

        try {
            if (outputCount >= 4) {
                // Standard EfficientDet / SSD Detection PostProcess:
                // 0: locations [1, N, 4] (top, left, bottom, right)
                // 1: classes   [1, N]
                // 2: scores    [1, N]
                // 3: count     [1]
                val maxBoxes = interp.getOutputTensor(0).shape().getOrNull(1) ?: 25
                val locations = Array(1) { Array(maxBoxes) { FloatArray(4) } }
                val classes = Array(1) { FloatArray(maxBoxes) }
                val scores = Array(1) { FloatArray(maxBoxes) }
                val count = FloatArray(1)

                val outputs = mapOf(
                    0 to locations,
                    1 to classes,
                    2 to scores,
                    3 to count
                )
                interp.runForMultipleInputsOutputs(arrayOf(inputBuffer), outputs)

                val num = count[0].toInt().coerceIn(0, maxBoxes)
                for (i in 0 until num) {
                    val score = scores[0][i]
                    if (score < confidenceThreshold) continue
                    val cls = classes[0][i].toInt()
                    val loc = locations[0][i]
                    val rect = RectF(
                        loc[1].coerceIn(0f, 1f),
                        loc[0].coerceIn(0f, 1f),
                        loc[3].coerceIn(0f, 1f),
                        loc[2].coerceIn(0f, 1f)
                    )
                    if (rect.width() > 0.01f && rect.height() > 0.01f) {
                        results.add(Detection(CocoLabels.labelFor(cls), score, rect))
                    }
                }
            }
        } catch (_: Throwable) {
            // Return only valid detections already decoded
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }

        val counts = LinkedHashMap<String, Int>()
        results.forEach { d ->
            counts[d.label] = (counts[d.label] ?: 0) + 1
        }
        return DetectionFrame(
            detections = results.sortedByDescending { it.confidence },
            counts = counts,
            inferenceMs = (System.currentTimeMillis() - start).coerceAtLeast(1L)
        )
    }

    private fun bitmapToInputBuffer(bitmap: Bitmap): ByteBuffer {
        val pixels = IntArray(inputWidth * inputHeight)
        bitmap.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
        val isFloat = inputDataType == DataType.FLOAT32
        val byteSize = inputWidth * inputHeight * 3 * (if (isFloat) 4 else 1)
        val buf = ByteBuffer.allocateDirect(byteSize).order(ByteOrder.nativeOrder())
        for (px in pixels) {
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            if (isFloat) {
                buf.putFloat(r / 255f)
                buf.putFloat(g / 255f)
                buf.putFloat(b / 255f)
            } else {
                buf.put(r.toByte())
                buf.put(g.toByte())
                buf.put(b.toByte())
            }
        }
        buf.rewind()
        return buf
    }

    @Synchronized
    fun close() {
        try {
            interpreter?.close()
        } catch (_: Exception) {
        }
        interpreter = null
        isModelLoaded = false
    }
}
