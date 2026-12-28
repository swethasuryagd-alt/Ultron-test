package com.ultron.assistant.vision

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.ultron.assistant.R
import com.ultron.assistant.UltronApp
import com.ultron.assistant.core.ConfirmationManager
import com.ultron.assistant.data.db.ConversationEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * Live CameraX screen supporting:
 * - Live preview with Capture and Close buttons
 * - On-device Object View (TFLite bounding boxes, confidence >= 0.50, FPS, side counts panel)
 * - Tracking vs Analysis modes
 * - "Watch what's on the camera" spoken report (explicitly never claims list is complete)
 * - Page reading (ML Kit OCR + word underlines; Gemini key-points ONLY after yes)
 * - "What is this" single capture -> returns to Chat -> asks "Sending this photo to Gemini. Say yes to continue."
 */
class CameraActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: DetectionOverlayView
    private lateinit var statusText: TextView
    private lateinit var fpsText: TextView
    private lateinit var countsPanel: LinearLayout
    private lateinit var countsListText: TextView

    private var imageCapture: ImageCapture? = null
    private var detector: ObjectDetectorHelper? = null
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    private var mode: String = "preview"
    private var objectViewEnabled: Boolean = false
    private var trackingMode: Boolean = true
    private var lastFrameMs: Long = 0L
    private var lastDetections: List<ObjectDetectorHelper.Detection> = emptyList()
    private var reportedObjectsOnce = false

    private val camPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera()
        else {
            Toast.makeText(this, "Camera permission required.", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera)

        mode = intent.getStringExtra("mode") ?: "preview"
        objectViewEnabled = (mode == "objects" || mode == "object_report")

        previewView = findViewById(R.id.camera_preview)
        overlay = findViewById(R.id.detection_overlay)
        statusText = findViewById(R.id.camera_status_text)
        fpsText = findViewById(R.id.camera_fps_text)
        countsPanel = findViewById(R.id.counts_panel)
        countsListText = findViewById(R.id.counts_list_text)

        detector = ObjectDetectorHelper(this, confidenceThreshold = 0.50f)
        updateObjectPanelVisibility()

        findViewById<Button>(R.id.btn_toggle_objects).setOnClickListener {
            objectViewEnabled = !objectViewEnabled
            if (!objectViewEnabled) overlay.clearAll()
            updateObjectPanelVisibility()
        }

        findViewById<Button>(R.id.btn_mode_tracking).setOnClickListener {
            trackingMode = true
            statusText.text = "Tracking mode • Conf 0.50"
        }

        findViewById<Button>(R.id.btn_mode_analysis).setOnClickListener {
            trackingMode = false
            statusText.text = "Analysis mode • Conf 0.50"
            reportCurrentObjects()
        }

        findViewById<Button>(R.id.btn_page_ocr).setOnClickListener {
            captureAndReadPage()
        }

        findViewById<Button>(R.id.btn_capture).setOnClickListener {
            if (mode == "what_is_this") {
                captureForWhatIsThis()
            } else {
                captureSavePhoto()
            }
        }

        findViewById<Button>(R.id.btn_close_camera).setOnClickListener {
            finish()
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            camPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun updateObjectPanelVisibility() {
        countsPanel.visibility = if (objectViewEnabled) View.VISIBLE else View.GONE
        statusText.text = when {
            mode == "what_is_this" -> "Tap Capture to ask Gemini (will confirm first)"
            mode == "page_ocr" -> "Align page & tap Read Page"
            objectViewEnabled -> "Object View • Conf 0.50 (can miss small items)"
            else -> "Camera Preview • Live"
        }
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()

            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            analysis.setAnalyzer(analysisExecutor) { proxy ->
                analyzeFrame(proxy)
            }

            try {
                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageCapture,
                    analysis
                )
            } catch (e: Exception) {
                Toast.makeText(this, "Camera failed to start.", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyzeFrame(proxy: ImageProxy) {
        if (!objectViewEnabled) {
            proxy.close()
            return
        }
        val det = detector
        if (det == null || !det.isModelLoaded) {
            runOnUiThread {
                countsListText.text = "Model unavailable: ${det?.loadError.orEmpty()}"
            }
            proxy.close()
            return
        }

        val now = System.currentTimeMillis()
        // In analysis mode throttle slightly to keep UI calm
        if (!trackingMode && now - lastFrameMs < 900L) {
            proxy.close()
            return
        }

        try {
            val rawBitmap = proxy.toBitmap()
            val rotated = rotateBitmap(rawBitmap, proxy.imageInfo.rotationDegrees.toFloat())
            val frame = det.detect(rotated)
            if (rotated !== rawBitmap) rotated.recycle()
            rawBitmap.recycle()

            val fps = if (lastFrameMs > 0L) {
                (1000f / (now - lastFrameMs).coerceAtLeast(1L)).coerceAtMost(60f)
            } else 0f
            lastFrameMs = now
            lastDetections = frame.detections

            runOnUiThread {
                overlay.setDetections(frame.detections)
                fpsText.text = "${"%.1f".format(fps)} FPS"
                countsListText.text = if (frame.counts.isEmpty()) {
                    "No objects ≥50%"
                } else {
                    frame.counts.entries.joinToString("\n") { "${it.key}: ${it.value}" }
                }
                if (mode == "object_report" && !reportedObjectsOnce && frame.detections.isNotEmpty()) {
                    reportedObjectsOnce = true
                    reportCurrentObjects()
                }
            }
        } catch (_: Throwable) {
        } finally {
            proxy.close()
        }
    }

    private fun reportCurrentObjects() {
        val list = lastDetections
        val summary = if (list.isEmpty()) {
            "The model did not detect any objects at or above 50 percent confidence. Remember, it can miss objects."
        } else {
            val items = list.joinToString(", ") { "${it.label} ${(it.confidence * 100).toInt()} percent" }
            "Objects reported by the model: $items. This list may not be complete; small objects like pencils and erasers can be missed."
        }
        UltronApp.instance.voiceSpeaker.speak(summary, tag = "camera_obj")
        Toast.makeText(this, summary, Toast.LENGTH_LONG).show()
    }

    private fun captureBitmapAsync(onResult: (Bitmap?) -> Unit) {
        val cap = imageCapture ?: return onResult(null)
        cap.takePicture(
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val bmp = try {
                        val raw = image.toBitmap()
                        val rot = rotateBitmap(raw, image.imageInfo.rotationDegrees.toFloat())
                        if (rot !== raw) raw.recycle()
                        rot
                    } catch (_: Exception) {
                        null
                    } finally {
                        image.close()
                    }
                    onResult(bmp)
                }

                override fun onError(exception: ImageCaptureException) {
                    onResult(null)
                }
            }
        )
    }

    private fun captureSavePhoto() {
        captureBitmapAsync { bmp ->
            if (bmp == null) {
                Toast.makeText(this, "Capture failed.", Toast.LENGTH_SHORT).show()
                return@captureBitmapAsync
            }
            val file = ImageUtils.saveInternalPhoto(this, bmp, "cam")
            bmp.recycle()
            Toast.makeText(this, "Saved to Ultron photos: ${file.name}", Toast.LENGTH_SHORT).show()
            UltronApp.instance.traceLogger.log("Action", "Camera photo saved locally (not uploaded)")
        }
    }

    private fun captureForWhatIsThis() {
        captureBitmapAsync { bmp ->
            if (bmp == null) {
                Toast.makeText(this, "Capture failed.", Toast.LENGTH_SHORT).show()
                return@captureBitmapAsync
            }
            val file = ImageUtils.saveInternalPhoto(this, bmp, "ask")
            val jpegBytes = ImageUtils.bitmapToJpegBytes(bmp, quality = 80)
            bmp.recycle()

            val app = UltronApp.instance
            val prompt = "Sending this photo to Gemini. Say yes to continue."
            lifecycleScope.launch(Dispatchers.IO) {
                app.database.dao().insertConversation(
                    ConversationEntity(
                        role = "assistant",
                        text = prompt,
                        photoPath = file.absolutePath,
                        mode = app.currentMode
                    )
                )
                app.confirmationManager.set(
                    ConfirmationManager.PendingAction(
                        id = "photo_${System.currentTimeMillis()}",
                        kind = "gemini_photo",
                        promptText = prompt,
                        onConfirm = {
                            val res = app.geminiClient.askAboutImage(
                                jpegBytes = jpegBytes,
                                question = "Identify what is in this photo concisely in 1 to 3 sentences."
                            )
                            res.text
                        }
                    )
                )
                app.notifyPendingConfirmation(prompt)
                app.notifyChatRefresh()
                app.voiceSpeaker.speak(prompt, tag = "photo_confirm")
                withContext(Dispatchers.Main) {
                    finish()
                }
            }
        }
    }

    private fun captureAndReadPage() {
        statusText.text = "Reading page on-device..."
        captureBitmapAsync { bmp ->
            if (bmp == null) {
                Toast.makeText(this, "Capture failed.", Toast.LENGTH_SHORT).show()
                return@captureBitmapAsync
            }
            lifecycleScope.launch {
                val ocr = PageOcrHelper.recognize(bmp)
                bmp.recycle()
                if (ocr.fullText.isBlank()) {
                    Toast.makeText(
                        this@CameraActivity,
                        "No text detected. Handwritten text and angled pages may be inaccurate.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                // Highlight first important keywords on-device and show honest disclaimer
                val sampleWords = ocr.words.take(6).map { it.text }
                overlay.setUnderlines(PageOcrHelper.findUnderlineRects(ocr, sampleWords))
                val msg = ocr.fullText.take(900) +
                    "\n\n(Note: Handwritten text and angled pages may be inaccurate. Ask Gemini for key points only after saying yes.)"
                AlertDialog.Builder(this@CameraActivity)
                    .setTitle("Page Text (On-Device OCR)")
                    .setMessage(msg)
                    .setPositiveButton("Underline Key Points (Gemini)") { _, _ ->
                        val app = UltronApp.instance
                        val prompt = "Sending this page text to Gemini to pick key points. Say yes to continue."
                        app.confirmationManager.set(
                            ConfirmationManager.PendingAction(
                                id = "ocr_${System.currentTimeMillis()}",
                                kind = "ocr_gemini",
                                promptText = prompt,
                                onConfirm = {
                                    val r = app.geminiClient.extractKeyPoints(ocr.fullText, "main key points")
                                    val phrases = r.text.lines().map { it.trim() }.filter { it.isNotEmpty() }
                                    runOnUiThread {
                                        overlay.setUnderlines(PageOcrHelper.findUnderlineRects(ocr, phrases))
                                    }
                                    "Key points: ${phrases.joinToString("; ")}"
                                }
                            )
                        )
                        app.notifyPendingConfirmation(prompt)
                        app.voiceSpeaker.speak(prompt, tag = "ocr_confirm")
                        finish()
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }
    }

    private fun rotateBitmap(src: Bitmap, degrees: Float): Bitmap {
        if (degrees == 0f) return src
        val m = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    override fun onDestroy() {
        detector?.close()
        analysisExecutor.shutdown()
        super.onDestroy()
    }
}
