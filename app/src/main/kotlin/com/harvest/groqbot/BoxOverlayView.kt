package com.harvest.groqbot

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import com.harvest.groqbot.network.DetectedBox

/**
 * Full-screen, touch-transparent overlay that draws one live-tracked bounding box (from
 * [FloatingButtonService]'s Track loop) plus a status line, given normalized (0..1) screen
 * coordinates. Never intercepts touches — added with FLAG_NOT_TOUCHABLE — so it never blocks
 * interacting with whatever app is underneath.
 */
class BoxOverlayView(context: Context) : View(context) {

    private var box: DetectedBox? = null
    private var status: String = ""

    private val density = resources.displayMetrics.density
    private val boxPaint = Paint().apply {
        color = Color.parseColor("#FF4CAF50")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }
    private val labelBgPaint = Paint().apply {
        color = Color.parseColor("#CC000000")
        style = Paint.Style.FILL
    }
    private val labelTextPaint = Paint().apply {
        color = Color.WHITE
        textSize = 14f * density
        isAntiAlias = true
    }

    fun setBox(newBox: DetectedBox?, label: String) {
        box = newBox
        status = label
        postInvalidate()
    }

    fun setStatus(label: String) {
        status = label
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val b = box
        if (b != null) {
            val left = (b.xMin * width).toFloat()
            val top = (b.yMin * height).toFloat()
            val right = (b.xMax * width).toFloat()
            val bottom = (b.yMax * height).toFloat()
            canvas.drawRect(left, top, right, bottom, boxPaint)

            val textWidth = labelTextPaint.measureText(status)
            val pad = 6f * density
            val labelTop = (top - labelTextPaint.textSize - pad * 2).coerceAtLeast(0f)
            canvas.drawRect(left, labelTop, left + textWidth + pad * 2, labelTop + labelTextPaint.textSize + pad * 2, labelBgPaint)
            canvas.drawText(status, left + pad, labelTop + labelTextPaint.textSize + pad / 2, labelTextPaint)
        } else if (status.isNotBlank()) {
            val pad = 6f * density
            val textWidth = labelTextPaint.measureText(status)
            canvas.drawRect(pad, pad, pad * 2 + textWidth, pad * 2 + labelTextPaint.textSize + pad, labelBgPaint)
            canvas.drawText(status, pad * 1.5f, pad + labelTextPaint.textSize, labelTextPaint)
        }
    }
}
