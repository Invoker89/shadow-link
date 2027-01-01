package com.shadow.linknet

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Фон активного туннеля в стиле «Теневого ретранслятора».
 *
 * Вместо прежних парящих узлов, треугольников и цветной заливки — тонкие
 * горизонтальные линии-«каналы» с короткими пакетами, бегущими слева направо
 * с разной скоростью. Всё приглушено: линии почти прозрачные, пакеты — 20–35%
 * акцента; фон не спорит с контентом.
 */
class LinkNetNetworkBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val laneSpacing = 56f * density
    private val packetLength = 46f * density
    private val packetGap = 300f * density

    private val lanePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = Color.argb(9, 255, 255, 255)
    }
    private val packetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    private var accent: Int = Color.rgb(92, 224, 255)
    private var running = false
    private var startMs = 0L
    private var scheduled = false

    fun applyAccent(color: Int) {
        if (accent == color) return
        accent = color
        invalidate()
    }

    fun startAnimation() {
        if (running) return
        running = true
        startMs = SystemClock.uptimeMillis()
        schedule()
        invalidate()
    }

    fun stopAnimation() {
        running = false
        removeCallbacks(ticker)
        scheduled = false
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (running) schedule()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(ticker)
        scheduled = false
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && running) {
            schedule()
            invalidate()
        }
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val elapsed = if (running) (SystemClock.uptimeMillis() - startMs) / 1000f else 0f
        var y = laneSpacing * 0.5f
        var lane = 0
        while (y < h) {
            canvas.drawLine(0f, y, w, y, lanePaint)
            markerPaint.color = withAlpha(accent, 38)
            canvas.drawLine(0f, y - 2.5f * density, 0f, y + 2.5f * density, markerPaint)
            canvas.drawLine(w, y - 2.5f * density, w, y + 2.5f * density, markerPaint)
            if (running) {
                val speed = (48f + (lane % 4) * 16f) * density
                val gap = packetGap + packetLength
                val offset = (elapsed * speed + lane * 113f * density) % gap
                packetPaint.color = withAlpha(accent, 52 + (lane % 3) * 18)
                var x = -packetLength + offset
                while (x < w) {
                    canvas.drawLine(x, y, x + packetLength, y, packetPaint)
                    x += gap
                }
            }
            y += laneSpacing
            lane++
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            scheduled = false
            if (!running || !isAttachedToWindow) return
            invalidate()
            schedule()
        }
    }

    private fun schedule() {
        if (scheduled || !running || !isAttachedToWindow) return
        scheduled = true
        postOnAnimation(ticker)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)
}
