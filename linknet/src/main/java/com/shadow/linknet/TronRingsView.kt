package com.shadow.linknet

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View

/**
 * Анимация установления канала в стиле «Теневого ретранслятора».
 *
 * Вместо прежних неоновых колец и созвездия — тонкие контуры-«каналы»,
 * расходящиеся от кнопки подключения, и короткие пакеты, бегущие по верхней
 * кромке каждого контура. Рисуются только линии 1.2–1.8dp и приглушённый
 * акцент: без ореола, градиентной заливки и ярких вспышек.
 *
 * Публичный API сохранён прежним: экран MainActivity управляет режимом,
 * акцентом и точкой пульсации так же, как раньше.
 */
class TronRingsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    enum class Mode {
        STOPPED,
        CONNECTING,
    }

    private var mode: Mode = Mode.STOPPED
    private var startMs: Long = 0L
    private var phase: Float = 0f
    private var scheduled: Boolean = false

    private val density = resources.displayMetrics.density
    private var accent: Int = Color.rgb(92, 224, 255)

    private var originX = 0f
    private var originY = 0f
    private var baseHalfW = 0f
    private var baseHalfH = 0f

    private val contourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val packetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val rect = RectF()

    fun setPulseOrigin(centerX: Float, centerY: Float, halfWidth: Float, halfHeight: Float) {
        originX = centerX
        originY = centerY
        baseHalfW = halfWidth
        baseHalfH = halfHeight
        invalidate()
    }

    fun applyAccent(color: Int) {
        accent = color
        invalidate()
    }

    /** Оставлено для совместимости: «йогуртовый» индиго больше не используется. */
    fun setYogurtIndigoEnabled(enabled: Boolean) = Unit

    fun resumeAnimation() {
        if (mode == Mode.CONNECTING) {
            schedule()
            invalidate()
        }
    }

    fun setMode(value: Mode, restart: Boolean = false) {
        if (value == mode && !restart) return
        mode = value
        if (value == Mode.CONNECTING) {
            startMs = SystemClock.uptimeMillis()
            phase = 0f
            schedule()
        } else {
            removeCallbacks(ticker)
            scheduled = false
        }
        invalidate()
    }

    fun restartAnimation() {
        if (mode != Mode.CONNECTING) return
        startMs = SystemClock.uptimeMillis()
        phase = 0f
        schedule()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (mode == Mode.CONNECTING) schedule()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(ticker)
        scheduled = false
    }

    override fun onDraw(canvas: Canvas) {
        if (mode != Mode.CONNECTING || width <= 0 || height <= 0) return

        val cx = if (baseHalfW > 0f) originX else width / 2f
        val cy = if (baseHalfH > 0f) originY else height / 2f
        val baseW = if (baseHalfW > 0f) baseHalfW else width * 0.28f
        val baseH = if (baseHalfH > 0f) baseHalfH else height * 0.08f
        val maxGrow = minOf(width * 0.42f, height * 0.30f).coerceAtLeast(24f * density)

        // Шкала по верхнему и нижнему краю экрана — как риски на приборе.
        tickPaint.color = withAlpha(accent, 40)
        val step = 28f * density
        var x = (width % step) / 2f
        while (x < width) {
            canvas.drawLine(x, 0f, x, 5f * density, tickPaint)
            canvas.drawLine(x, height - 5f * density, x, height.toFloat(), tickPaint)
            x += step
        }

        val rings = 3
        for (index in 0 until rings) {
            val t = (phase + index / rings.toFloat()) % 1f
            val grow = maxGrow * (0.10f + 0.90f * t)
            val halfW = baseW + grow
            val halfH = baseH + grow * 0.55f
            val alpha = ((1f - t) * 95f).toInt().coerceIn(14, 95)
            contourPaint.color = withAlpha(accent, alpha)
            rect.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
            canvas.drawRoundRect(rect, halfH, halfH, contourPaint)

            // Короткий «пакет» бежит по верхней кромке контура.
            val run = ((phase * 2f + index * 0.31f) % 1f)
            val px = cx - halfW + run * 2f * halfW
            val segment = 14f * density
            val left = maxOf(cx - halfW, px - segment)
            val right = minOf(cx + halfW, px + segment)
            packetPaint.color = withAlpha(accent, (alpha + 70).coerceAtMost(165))
            canvas.drawLine(left, cy - halfH, right, cy - halfH, packetPaint)
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            scheduled = false
            if (mode != Mode.CONNECTING || !isAttachedToWindow) return
            phase = ((SystemClock.uptimeMillis() - startMs) % CYCLE_MS) / CYCLE_MS.toFloat()
            invalidate()
            schedule()
        }
    }

    private fun schedule() {
        if (scheduled || mode != Mode.CONNECTING || !isAttachedToWindow) return
        scheduled = true
        postOnAnimation(ticker)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

    private companion object {
        const val CYCLE_MS = 3200L
    }
}
