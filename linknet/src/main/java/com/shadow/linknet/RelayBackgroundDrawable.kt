package com.shadow.linknet

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * Фон «Теневого ретранслятора»: почти чёрный вертикальный градиент, едва
 * заметная HUD-сетка и мягкое пятно акцента у верхнего края.
 *
 * Без анимации и без яркого свечения: фон не спорит с контентом и остаётся
 * спокойным даже на AMOLED. Используется главными экранами DPI · Shadow и
 * Link NET, чтобы оба режима жили в одной визуальной среде.
 */
class RelayBackgroundDrawable(
    context: Context,
    private val accent: Int = 0xFF5CE0FF.toInt(),
) : Drawable() {

    private val density = context.resources.displayMetrics.density
    private val gridStep = 28f * density
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = Color.argb(12, 255, 255, 255)
    }
    private val backgroundPaint = Paint()
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var alphaScale = 255

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        backgroundPaint.shader = LinearGradient(
            0f, b.top.toFloat(), 0f, b.bottom.toFloat(),
            intArrayOf(0xFF070A12.toInt(), 0xFF05060A.toInt(), 0xFF04050A.toInt()),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        backgroundPaint.alpha = alphaScale
        canvas.drawRect(b, backgroundPaint)

        glowPaint.shader = RadialGradient(
            b.exactCenterX(),
            b.top + b.height() * 0.06f,
            b.width() * 0.85f,
            intArrayOf(withAlpha(accent, 18), withAlpha(accent, 5), Color.TRANSPARENT),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        glowPaint.alpha = alphaScale
        canvas.drawRect(b, glowPaint)

        gridPaint.alpha = 12 * alphaScale / 255
        val step = gridStep
        var x = b.left + (b.width() % step) / 2f
        while (x < b.right) {
            canvas.drawLine(x, b.top.toFloat(), x, b.bottom.toFloat(), gridPaint)
            x += step
        }
        var y = b.top + (b.height() % step) / 2f
        while (y < b.bottom) {
            canvas.drawLine(b.left.toFloat(), y, b.right.toFloat(), y, gridPaint)
            y += step
        }
    }

    override fun setAlpha(alpha: Int) {
        alphaScale = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        backgroundPaint.colorFilter = colorFilter
        glowPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)
}
