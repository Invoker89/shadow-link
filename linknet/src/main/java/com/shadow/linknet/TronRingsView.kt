package com.shadow.linknet

import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View

/**
 * Фон этапа подключения Link NET в стиле «Теневого ретранслятора».
 *
 * Пока идёт подключение, экран показывает космос: звёзды, планету выбранного
 * режима и яркий метеоритный дождь ([RelaySpaceScene]). Публичный API сохранён
 * прежним, чтобы главный экран управлял видом так же, как раньше.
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
    private var scheduled: Boolean = false
    private var planetKey: String = "auto"

    fun setModeKey(key: String) {
        val normalized = RelaySpaceCache.normalizePlanetKey(key)
        if (normalized == planetKey) return
        planetKey = normalized
        invalidate()
    }

    /** Оставлено для совместимости: пульсация больше не расходится от кнопки. */
    fun setPulseOrigin(centerX: Float, centerY: Float, halfWidth: Float, halfHeight: Float) = Unit

    /** Оставлено для совместимости: акцент задаёт только HUD-шкала, космос нейтрален. */
    fun applyAccent(color: Int) = Unit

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
        val scene = RelaySpaceCache.scene(width, height, resources.displayMetrics.density, planetKey) ?: return
        val elapsed = ((SystemClock.uptimeMillis() - startMs).coerceAtLeast(0L) % 1_000_000L) / 1000f
        scene.draw(canvas, elapsed)
    }

    private val ticker = object : Runnable {
        override fun run() {
            scheduled = false
            if (mode != Mode.CONNECTING || !isAttachedToWindow) return
            invalidate()
            schedule()
        }
    }

    private fun schedule() {
        if (scheduled || mode != Mode.CONNECTING || !isAttachedToWindow) return
        scheduled = true
        postOnAnimation(ticker)
    }
}
