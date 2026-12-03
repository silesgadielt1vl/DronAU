package com.dron.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.View

/** Dibuja el recuadro de la persona detectada sobre el video. */
class OverlayView(context: Context) : View(context) {

    private val paint = Paint().apply {
        color = Color.parseColor("#4CAF50")
        style = Paint.Style.STROKE
        strokeWidth = 5f
        isAntiAlias = true
    }
    private var box: Rect? = null
    private var srcW = 1
    private var srcH = 1

    fun setBox(r: Rect?, w: Int, h: Int) {
        box = r
        srcW = w
        srcH = h
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val b = box ?: return
        val sx = width.toFloat() / srcW
        val sy = height.toFloat() / srcH
        canvas.drawRect(b.left * sx, b.top * sy, b.right * sx, b.bottom * sy, paint)
    }
}
