package com.ultron.assistant.vision

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.ultron.assistant.R
import com.ultron.assistant.UltronApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Gallery Lab (100% on-device, never uploads photos automatically):
 * - Pick photo -> runs TFLite object boxes + OCR underlining
 * - "Find photos with a table" -> searches selected photos locally for matching COCO label
 * - "Pick the best photo of me" -> ranks selected photos purely by sharpness & lighting (NO face recognition!)
 * - Opens Photo Editor (crop, rotate, brightness, contrast, save copy)
 */
class GalleryActivity : AppCompatActivity() {

    private lateinit var imageView: ImageView
    private lateinit var overlay: DetectionOverlayView
    private lateinit var resultText: TextView

    private var currentUri: Uri? = null
    private var currentBitmap: Bitmap? = null
    private var detector: ObjectDetectorHelper? = null
    private var pendingMultiMode: String = "best_photo"
    private var findQuery: String = "table"

    private val pickSingleLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@registerForActivityResult
        loadAndInspectSingle(uri)
    }

    private val pickMultiLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        if (pendingMultiMode == "find") {
            searchMultipleForObject(uris, findQuery)
        } else {
            rankBestPhotos(uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_gallery)

        imageView = findViewById(R.id.gallery_image)
        overlay = findViewById(R.id.gallery_overlay)
        resultText = findViewById(R.id.gallery_result_text)

        detector = ObjectDetectorHelper(this, confidenceThreshold = 0.50f)

        val startMode = intent.getStringExtra("mode") ?: "browse"
        findQuery = intent.getStringExtra("query") ?: "table"

        findViewById<Button>(R.id.btn_gallery_close).setOnClickListener { finish() }

        findViewById<Button>(R.id.btn_pick_single).setOnClickListener {
            pickSingleLauncher.launch(arrayOf("image/*"))
        }

        findViewById<Button>(R.id.btn_pick_multi).setOnClickListener {
            pendingMultiMode = "best_photo"
            pickMultiLauncher.launch(arrayOf("image/*"))
        }

        findViewById<Button>(R.id.btn_find_table).setOnClickListener {
            pendingMultiMode = "find"
            findQuery = "table"
            pickMultiLauncher.launch(arrayOf("image/*"))
        }

        findViewById<Button>(R.id.btn_gallery_ocr).setOnClickListener {
            runOcrOnCurrent()
        }

        findViewById<Button>(R.id.btn_gallery_edit).setOnClickListener {
            val uri = currentUri
            if (uri == null) {
                Toast.makeText(this, "Pick a photo first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val editIntent = Intent(this, PhotoEditorActivity::class.java).apply {
                putExtra("image_uri", uri.toString())
            }
            startActivity(editIntent)
        }

        when (startMode) {
            "best_photo" -> {
                pendingMultiMode = "best_photo"
                pickMultiLauncher.launch(arrayOf("image/*"))
            }
            "find" -> {
                pendingMultiMode = "find"
                pickMultiLauncher.launch(arrayOf("image/*"))
            }
        }
    }

    private fun loadAndInspectSingle(uri: Uri) {
        currentUri = uri
        resultText.text = "Analyzing on-device..."
        lifecycleScope.launch(Dispatchers.IO) {
            val bmp = ImageUtils.loadOrientedBitmap(this@GalleryActivity, uri)
            if (bmp == null) {
                withContext(Dispatchers.Main) { resultText.text = "Could not load photo." }
                return@launch
            }
            val frame = detector?.detect(bmp)
            withContext(Dispatchers.Main) {
                currentBitmap?.recycle()
                currentBitmap = bmp
                imageView.setImageBitmap(bmp)
                overlay.clearAll()
                val dets = frame?.detections.orEmpty()
                overlay.setDetections(dets)
                resultText.text = if (dets.isEmpty()) {
                    "No objects found at ≥50% confidence (on-device model can miss small items)."
                } else {
                    "Detected on-device:\n" + dets.joinToString(", ") {
                        "${it.label} ${(it.confidence * 100).toInt()}%"
                    }
                }
            }
        }
    }

    private fun runOcrOnCurrent() {
        val bmp = currentBitmap ?: run {
            Toast.makeText(this, "Pick a photo first.", Toast.LENGTH_SHORT).show()
            return
        }
        resultText.text = "Reading text on-device..."
        lifecycleScope.launch {
            val ocr = PageOcrHelper.recognize(bmp)
            if (ocr.fullText.isBlank()) {
                resultText.text = "No text found. Handwritten text and angled pages may be inaccurate."
            } else {
                val highlightWords = ocr.words.take(6).map { it.text }
                overlay.setUnderlines(PageOcrHelper.findUnderlineRects(ocr, highlightWords))
                resultText.text = ocr.fullText.take(600) +
                    "\n(Handwritten/angled text may be inaccurate.)"
            }
        }
    }

    private fun searchMultipleForObject(uris: List<Uri>, query: String) {
        resultText.text = "Scanning ${uris.size} photo(s) on-device for \"$query\"..."
        lifecycleScope.launch(Dispatchers.IO) {
            val q = query.lowercase()
            val matches = mutableListOf<Pair<Uri, String>>()
            for (uri in uris) {
                val bmp = ImageUtils.loadOrientedBitmap(this@GalleryActivity, uri, maxDim = 640) ?: continue
                val frame = detector?.detect(bmp)
                bmp.recycle()
                val hit = frame?.detections?.firstOrNull {
                    it.label.lowercase().contains(q)
                }
                if (hit != null) {
                    matches.add(uri to "${hit.label} ${(hit.confidence * 100).toInt()}%")
                }
            }
            withContext(Dispatchers.Main) {
                if (matches.isEmpty()) {
                    resultText.text = "No photo matched \"$query\" at ≥50% confidence (scanned on-device only)."
                } else {
                    loadAndInspectSingle(matches.first().first)
                    resultText.text = "Found ${matches.size} match(es) for \"$query\": " +
                        matches.joinToString(", ") { it.second }
                    UltronApp.instance.voiceSpeaker.speak(
                        "Found ${matches.size} photo matching $query on your phone.",
                        tag = "gallery"
                    )
                }
            }
        }
    }

    private fun rankBestPhotos(uris: List<Uri>) {
        resultText.text = "Ranking ${uris.size} photo(s) by sharpness and lighting (no face recognition)..."
        lifecycleScope.launch(Dispatchers.IO) {
            data class Scored(val uri: Uri, val idx: Int, val score: Double, val sharp: Double, val light: Double)
            val ranked = mutableListOf<Scored>()
            uris.forEachIndexed { idx, uri ->
                val bmp = ImageUtils.loadOrientedBitmap(this@GalleryActivity, uri, maxDim = 640) ?: return@forEachIndexed
                val (combined, sharp, light) = ImageUtils.qualityScore(bmp)
                bmp.recycle()
                ranked.add(Scored(uri, idx + 1, combined, sharp, light))
            }
            ranked.sortByDescending { it.score }
            withContext(Dispatchers.Main) {
                val best = ranked.firstOrNull()
                if (best != null) {
                    loadAndInspectSingle(best.uri)
                    val summary = ranked.take(4).joinToString("\n") {
                        "Photo #${it.idx}: score ${"%.1f".format(it.score)} (sharp ${"%.0f".format(it.sharp)}, light ${"%.0f".format(it.light)})"
                    }
                    resultText.text = "Ranked by sharpness & lighting (no face recognition):\n$summary\nWhich one would you like to keep?"
                    UltronApp.instance.voiceSpeaker.speak(
                        "Photo number ${best.idx} ranked highest for sharpness and lighting. Which one would you like to keep?",
                        tag = "best_photo"
                    )
                } else {
                    resultText.text = "Could not evaluate selected photos."
                }
            }
        }
    }

    override fun onDestroy() {
        detector?.close()
        currentBitmap?.recycle()
        super.onDestroy()
    }
}
