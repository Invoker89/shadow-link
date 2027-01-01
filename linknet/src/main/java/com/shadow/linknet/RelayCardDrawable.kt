package com.shadow.linknet

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.util.TypedValue
import androidx.core.content.ContextCompat

/**
 * Фон карточки в стиле «Теневого ретранслятора»: прямоугольник со срезанными
 * противоположными углами (верхний правый и нижний левый) и тонким контуром.
 *
 * Размер среза фиксирован в dp и не растягивается на высоких карточках, как это
 * было бы у векторного фона. Цвета берутся из ролей темы; в фокусе/нажатии
 * контур становится акцентным. Неон приглушён намеренно: без свечения, только
 * тонкая линия и срез.
 */
class RelayCardDrawable(
    private val context: Context,
    private val cutDp: Float = 12f,
) : Drawable() {

    private val density = context.resources.displayMetrics.density
    private val cut = cutDp * density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    private var focused = false

    private val fillColor = themeColor(R.attr.novaCardFill, 0xFF0B0E16.toInt())
    private val strokeColor = themeColor(R.attr.novaCardStroke, 0xFF1E2638.toInt())
    private val focusFillColor = themeColor(R.attr.novaFocusFill, 0x335CE0FF)
    private val focusStrokeColor = themeColor(R.attr.novaFocusStroke, 0xFF5CE0FF.toInt())

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val stroke = (if (focused) 1.5f else 1f) * density
        val half = stroke / 2f
        val left = b.left + half
        val top = b.top + half
        val right = b.right - half
        val bottom = b.bottom - half
        val c = minOf(cut, (right - left) / 3f, (bottom - top) / 3f)
        path.reset()
        path.moveTo(left, top)
        path.lineTo(right - c, top)
        path.lineTo(right, top + c)
        path.lineTo(right, bottom)
        path.lineTo(left + c, bottom)
        path.lineTo(left, bottom - c)
        path.close()
        fillPaint.color = if (focused) focusFillColor else fillColor
        strokePaint.color = if (focused) focusStrokeColor else strokeColor
        strokePaint.strokeWidth = stroke
        canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, strokePaint)
    }

    override fun isStateful(): Boolean = true

    override fun onStateChange(state: IntArray): Boolean {
        val next = state.contains(android.R.attr.state_focused) ||
            state.contains(android.R.attr.state_pressed)
        if (next == focused) return false
        focused = next
        invalidateSelf()
        return true
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private fun themeColor(attr: Int, fallback: Int): Int = runCatching {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(attr, value, true)) return@runCatching fallback
        if (value.resourceId != 0) ContextCompat.getColor(context, value.resourceId) else value.data
    }.getOrDefault(fallback)
}
