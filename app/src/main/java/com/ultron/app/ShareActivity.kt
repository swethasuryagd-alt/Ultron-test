package com.ultron.app

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.Executors

class ShareActivity : AppCompatActivity() {

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var resultView: TextView
    private lateinit var subtitleView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#07070A")
        window.navigationBarColor = Color.parseColor("#07070A")

        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#07070A")) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(32))
        }
        scroll.addView(root)

        val title = TextView(this).apply {
            text = "Ultron File Analysis"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        subtitleView = TextView(this).apply {
            text = "Reading shared content..."
            textSize = 13f
            setTextColor(Color.parseColor("#FF5868"))
            setPadding(0, dp(4), 0, dp(14))
        }
        resultView = TextView(this).apply {
            text = "Analyzing with Gemini..."
            textSize = 14.5f
            setTextColor(Color.parseColor("#E8ECF6"))
            setLineSpacing(dp(4).toFloat(), 1f)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#13131C"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#2E2E3E"))
            }
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val openBtn = Button(this).apply {
            text = "Open Ultron Chat"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF2A3C"))
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener {
                startActivity(Intent(this@ShareActivity, MainActivity::class.java))
                finish()
            }
        }
        root.addView(title)
        root.addView(subtitleView)
        root.addView(resultView)
        root.addView(openBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(16) })

        setContentView(scroll)
        handleShareIntent(intent)
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) {
            resultView.text = "No shared content received."
            return
        }
        val mime = intent.type.orEmpty()
        val streamUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)

        subtitleView.text = "Type: ${mime.ifBlank { "text/plain" }}"

        executor.execute {
            val resp = when {
                streamUri != null -> FileBrain.analyzeUri(this, streamUri, mime)
                !sharedText.isNullOrBlank() -> FileBrain.analyzeSharedText(this, sharedText)
                else -> GeminiResponse(ok = false, text = "", error = "No supported file or text found in share intent.")
            }
            val output = if (resp.ok) resp.text else resp.error
            UltronService.addChatMessage(this, "user", "[Shared ${mime.ifBlank { "item" }}]")
            UltronService.addChatMessage(this, "ultron", output)
            runOnUiThread {
                subtitleView.text = if (resp.ok) "Analyzed with ${resp.apiVersion}/${resp.model}" else "Analysis error"
                resultView.text = output
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
