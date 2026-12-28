package com.ultron.assistant.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.ultron.assistant.R

/**
 * Simple on-device photo editor:
 * - Crop (center 4:3)
 * - Rotate 90°
 * - Brightness & Contrast
 * - Live Preview
 * - Saves a NEW copy inside Ultron's photo storage so the original is always kept safe.
 */
class PhotoEditorActivity : AppCompatActivity() {

    private lateinit var preview: ImageView
    private lateinit var brightnessLabel: TextView
    private lateinit var contrastLabel: TextView

    private var baseBitmap: Bitmap? = null
    private var renderedBitmap: Bitmap? = null
    private var brightnessOffset = 0f // [-100..100]
    private var contrastScale = 1f // [0.2..2.0]

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_photo_editor)

        preview = findViewById(R.id.editor_preview)
        brightnessLabel = findViewById(R.id.editor_brightness_label)
        contrastLabel = findViewById(R.id.editor_contrast_label)

        val uriStr = intent.getStringExtra("image_uri")
        if (uriStr != null) {
            baseBitmap = ImageUtils.loadOrientedBitmap(this, Uri.parse(uriStr), maxDim = 1400)
            renderPreview()
        }

        findViewById<Button>(R.id.btn_editor_close).setOnClickListener { finish() }

        findViewById<SeekBar>(R.id.seek_brightness).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                brightnessOffset = (progress - 100).toFloat()
                brightnessLabel.text = "Brightness: ${brightnessOffset.toInt()}"
                renderPreview()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        findViewById<SeekBar>(R.id.seek_contrast).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                contrastScale = (progress / 100f).coerceIn(0.2f, 2.0f)
                contrastLabel.text = "Contrast: ${"%.2f".format(contrastScale)}"
                renderPreview()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        findViewById<Button>(R.id.btn_rotate).setOnClickListener {
            val b = baseBitmap ?: return@setOnClickListener
            val m = Matrix().apply { postRotate(90f) }
            val rotated = Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
            if (rotated !== b) b.recycle()
            baseBitmap = rotated
            renderPreview()
        }

        findViewById<Button>(R.id.btn_crop).setOnClickListener {
            val b = baseBitmap ?: return@setOnClickListener
            val targetRatio = 4f / 3f
            val srcRatio = b.width.toFloat() / b.height.toFloat()
            val cropW: Int
            val cropH: Int
            if (srcRatio > targetRatio) {
                cropH = b.height
                cropW = (cropH * targetRatio).toInt().coerceAtMost(b.width)
            } else {
                cropW = b.width
                cropH = (cropW / targetRatio).toInt().coerceAtMost(b.height)
            }
            val x = ((b.width - cropW) / 2).coerceAtLeast(0)
            val y = ((b.height - cropH) / 2).coerceAtLeast(0)
            val cropped = Bitmap.createBitmap(b, x, y, cropW, cropH)
            if (cropped !== b) b.recycle()
            baseBitmap = cropped
            renderPreview()
        }

        findViewById<Button>(R.id.btn_save_copy).setOnClickListener {
            val out = renderedBitmap ?: baseBitmap ?: return@setOnClickListener
            val file = ImageUtils.saveInternalPhoto(this, out, "edited")
            Toast.makeText(
                this,
                "Saved edited copy (${file.name}). Original kept unchanged.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun renderPreview() {
        val src = baseBitmap ?: return
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val translate = (-0.5f * contrastScale + 0.5f) * 255f + brightnessOffset
        val cm = ColorMatrix(
            floatArrayOf(
                contrastScale, 0f, 0f, 0f, translate,
                0f, contrastScale, 0f, 0f, translate,
                0f, 0f, contrastScale, 0f, translate,
                0f, 0f, 0f, 1f, 0f
            )
        )
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(cm) }
        canvas.drawBitmap(src, 0f, 0f, paint)
        renderedBitmap?.recycle()
        renderedBitmap = out
        preview.setImageBitmap(out)
    }

    override fun onDestroy() {
        renderedBitmap?.recycle()
        baseBitmap?.recycle()
        super.onDestroy()
    }
}
