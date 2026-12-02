package com.rawcam.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/** Рисует сетку и кольцо фокуса поверх видоискателя, ловит касания. */
class OverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** Касание в нормализованных координатах кадра (0..1). */
    var onTap: ((nx: Float, ny: Float, x: Float, y: Float) -> Unit)? = null

    var gridEnabled = true
        set(value) { field = value; invalidate() }

    private val frame = RectF()
    private val density = resources.displayMetrics.density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 255, 255, 255)
        strokeWidth = 1f * density
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private var ringX = 0f
    private var ringY = 0f
    private var ringShownAt = 0L
    private var ringColor = Color.WHITE

    fun setFrame(l: Float, t: Float, r: Float, b: Float) {
        frame.set(l, t, r, b)
        invalidate()
    }

    fun showRing(x: Float, y: Float) {
        ringX = x; ringY = y
        ringColor = Color.WHITE
        ringShownAt = System.currentTimeMillis()
        invalidate()
    }

    fun ringResult(success: Boolean) {
        if (ringShownAt == 0L) return
        ringColor = if (success) Color.rgb(255, 200, 61) else Color.rgb(255, 90, 90)
        ringShownAt = System.currentTimeMillis()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (frame.width() <= 0f) return
        if (gridEnabled) {
            for (i in 1..2) {
                val x = frame.left + frame.width() * i / 3f
                val y = frame.top + frame.height() * i / 3f
                canvas.drawLine(x, frame.top, x, frame.bottom, gridPaint)
                canvas.drawLine(frame.left, y, frame.right, y, gridPaint)
            }
        }
        if (ringShownAt != 0L) {
            val age = System.currentTimeMillis() - ringShownAt
            if (age < 1800) {
                ringPaint.color = ringColor
                ringPaint.alpha = (255 * (1f - age / 1800f)).toInt().coerceIn(0, 255)
                canvas.drawCircle(ringX, ringY, 36f * density, ringPaint)
                postInvalidateOnAnimation()
            } else {
                ringShownAt = 0L
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) return frame.contains(event.x, event.y)
        if (event.action == MotionEvent.ACTION_UP && frame.contains(event.x, event.y)) {
            val nx = (event.x - frame.left) / frame.width()
            val ny = (event.y - frame.top) / frame.height()
            onTap?.invoke(nx, ny, event.x, event.y)
            performClick()
            return true
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
