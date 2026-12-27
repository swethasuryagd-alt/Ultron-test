package com.ultron.assistant.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.ultron.assistant.R
import com.ultron.assistant.UltronApp
import com.ultron.assistant.core.UltronEvents
import com.ultron.assistant.core.UltronLogger
import com.ultron.assistant.service.UltronListeningService
import java.io.File
import java.io.FileOutputStream

class CameraActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FOR_QUESTION = "extra_for_question"
        private const val REQ_CAMERA = 3102

        fun launch(context: Context, forQuestion: Boolean) {
            val intent = Intent(context, CameraActivity::class.java).apply {
                putExtra(EXTRA_FOR_QUESTION, forQuestion)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private lateinit var previewView: PreviewView
    private var imageCapture: ImageCapture? = null
    private var lensFacing: Int = CameraSelector.LENS_FACING_BACK
    private var forQuestion: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera)

        forQuestion = intent.getBooleanExtra(EXTRA_FOR_QUESTION, false)
        previewView = findViewById(R.id.camera_preview)

        findViewById<TextView>(R.id.btn_camera_close).setOnClickListener { finish() }
        findViewById<TextView>(R.id.btn_camera_flip).setOnClickListener {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraSelector.LENS_FACING_FRONT
            } else {
                CameraSelector.LENS_FACING_BACK
            }
            startCamera()
        }
        findViewById<TextView>(R.id.txt_camera_hint).text = if (forQuestion) {
            "Capture photo to ask Ultron (asks confirmation before sending)"
        } else {
            "Tap shutter to save locally for viewing or editing"
        }
        findViewById<Button>(R.id.btn_camera_capture).setOnClickListener { takePhoto() }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            Toast.makeText(this, "Camera permission is required.", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()

            val selector = CameraSelector.Builder()
                .requireLensFacing(lensFacing)
                .build()

            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, preview, imageCapture)
            } catch (e: Exception) {
                UltronLogger.error("CAM", "Camera bind failed: ${e.javaClass.simpleName}")
                Toast.makeText(this, "Could not start camera preview.", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        val dir = File(filesDir, "photos").apply { mkdirs() }
        val rawFile = File(dir, "ultron_${System.currentTimeMillis()}.jpg")

        val outputOpts = ImageCapture.OutputFileOptions.Builder(rawFile).build()
        capture.takePicture(
            outputOpts,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onError(exc: ImageCaptureException) {
                    UltronLogger.error("CAM", "Photo capture failed.")
                    Toast.makeText(this@CameraActivity, "Capture failed.", Toast.LENGTH_SHORT).show()
                }

                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    val savedPath = normalizeAndScalePhoto(rawFile)
                    UltronApp.instance.db.savePhotoRecord(savedPath, note = if (forQuestion) "Question capture" else "Camera capture")
                    UltronLogger.log("CAM", "Photo saved locally.")

                    if (forQuestion) {
                        UltronListeningService.instance?.commands?.stagePhotoQuestion(
                            question = "What is this?",
                            photoPath = savedPath
                        )
                    } else {
                        UltronEvents.emitChat("ultron", "Photo captured and saved locally. Open the Photo tab to crop, rotate, or adjust brightness and contrast.", photoPath = savedPath)
                    }
                    finish()
                }
            }
        )
    }

    private fun normalizeAndScalePhoto(file: File): String {
        return try {
            val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return file.absolutePath
            val exif = ExifInterface(file.absolutePath)
            val rot = when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            val maxDim = 1024f
            val scale = minOf(maxDim / bmp.width, maxDim / bmp.height, 1f)
            val matrix = Matrix().apply {
                if (rot != 0f) postRotate(rot)
                if (scale < 1f) postScale(scale, scale)
            }
            val transformed = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
            FileOutputStream(file).use { out ->
                transformed.compress(Bitmap.CompressFormat.JPEG, 86, out)
            }
            if (transformed != bmp) transformed.recycle()
            bmp.recycle()
            file.absolutePath
        } catch (_: Exception) {
            file.absolutePath
        }
    }
}
