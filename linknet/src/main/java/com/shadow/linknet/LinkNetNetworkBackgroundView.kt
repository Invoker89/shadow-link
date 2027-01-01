package com.shadow.linknet

import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Фон активного туннеля Link NET в стиле «Теневого ретранслятора»: космос
 * со звёздами, планетой выбранного режима и метеоритным дождём
 * ([RelaySpaceScene]). Публичный API сохранён прежним.
 */
class LinkNetNetworkBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var running = false
    private var startMs = 0L
    private var scheduled = false
    private var planetKey: String = "auto"

    fun setModeKey(key: String) {
        val normalized = RelaySpaceCache.normalizePlanetKey(key)
        if (normalized == planetKey) return
        planetKey = normalized
        invalidate()
    }

    /** Оставлено для совместимости: космос нейтрален, акцент не требуется. */
    fun applyAccent(color: Int) = Unit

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
        if (width <= 0 || height <= 0) return
        val scene = RelaySpaceCache.scene(width, height, resources.displayMetrics.density, planetKey) ?: return
        val elapsed = if (running) {
            ((SystemClock.uptimeMillis() - startMs).coerceAtLeast(0L) % 1_000_000L) / 1000f
        } else {
            0f
        }
        scene.draw(canvas, elapsed)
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
}
