package com.bee.ibnulheysem

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** Dokunulan yerde odak halkası ve üçte bir çizgileri. */
class FocusRingView(context: Context, attrs: AttributeSet?) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = Color.WHITE
    }
    private val grid = Paint().apply {
        color = Color.argb(70, 255, 255, 255)
        strokeWidth = 1f * density
    }

    private var cx = 0f
    private var cy = 0f
    private var visible = false
    private val hide = Runnable { visible = false; invalidate() }

    var showGrid = true
        set(v) { field = v; invalidate() }

    fun show(x: Float, y: Float) {
        cx = x; cy = y
        ring.color = Color.WHITE
        visible = true
        removeCallbacks(hide)
        postDelayed(hide, 3000)
        invalidate()
    }

    fun result(success: Boolean) {
        if (!visible) return
        ring.color = if (success) Color.rgb(255, 213, 79) else Color.rgb(239, 83, 80)
        removeCallbacks(hide)
        postDelayed(hide, 1200)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (showGrid) {
            val w = width.toFloat(); val h = height.toFloat()
            canvas.drawLine(w / 3, 0f, w / 3, h, grid)
            canvas.drawLine(2 * w / 3, 0f, 2 * w / 3, h, grid)
            canvas.drawLine(0f, h / 3, w, h / 3, grid)
            canvas.drawLine(0f, 2 * h / 3, w, 2 * h / 3, grid)
        }
        if (visible) canvas.drawCircle(cx, cy, 36 * density, ring)
    }
}
