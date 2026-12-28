package com.ultron.assistant.vision

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Draws neon gold/red bounding boxes with labels & confidence %,
 * plus OCR underline highlights drawn directly at word coordinates.
 */
class DetectionOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var detections: List<ObjectDetectorHelper.Detection> = emptyList()
    private var underlinesNormalized: List<RectF> = emptyList()

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        color = Color.parseColor("#F5C542")
    }

    private val boxBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#CC0A0A0E")
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F5C542")
        textSize = 34f
        isFakeBoldText = true
    }

    private val underlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7f
        color = Color.parseColor("#FF2E3B")
    }

    fun setDetections(items: List<ObjectDetectorHelper.Detection>) {
        detections = items
        postInvalidate()
    }

    fun setUnderlines(rectsNormalized: List<RectF>) {
        underlinesNormalized = rectsNormalized
        postInvalidate()
    }

    fun clearAll() {
        detections = emptyList()
        underlinesNormalized = emptyList()
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        for (d in detections) {
            val left = d.boxNormalized.left * w
            val top = d.boxNormalized.top * h
            val right = d.boxNormalized.right * w
            val bottom = d.boxNormalized.bottom * h
            val rect = RectF(left, top, right, bottom)
            canvas.drawRoundRect(rect, 10f, 10f, boxPaint)

            val pct = (d.confidence * 100f).toInt()
            val text = "${d.label} ${pct}%"
            val tw = labelPaint.measureText(text)
            val labelTop = (top - 46f).coerceAtLeast(4f)
            canvas.drawRect(left, labelTop, left + tw + 18f, labelTop + 42f, boxBgPaint)
            canvas.drawText(text, left + 9f, labelTop + 31f, labelPaint)
        }

        for (u in underlinesNormalized) {
            val y = (u.bottom * h).coerceIn(0f, h - 2f)
            canvas.drawLine(u.left * w, y, u.right * w, y, underlinePaint)
        }
    }
}
