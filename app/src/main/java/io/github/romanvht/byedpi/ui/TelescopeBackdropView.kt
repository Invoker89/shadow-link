package io.github.romanvht.byedpi.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import io.github.romanvht.byedpi.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Анимированный фон «Теневой ретранслятор» для DPI · Shadow: ночное небо,
 * Луна в правом верхнем углу, лес и детализированный радиотелескоп.
 *
 * Статическая сцена (небо, звёзды, Луна с туманностью, лес, телескоп)
 * закэширована в ресурсе bg_telescope_scene.webp; поверх неё Canvas рисует
 * только анимацию: волновые фронты сигнала к звезде, вспышки у облучателя и
 * звезды-цели, а также медленно мигающие красные маячки на тарелке.
 *
 * Состояния: OFF (только ночное небо и силуэт, сигнал погашен),
 * CONNECTING (быстрые яркие импульсы), CONNECTED (спокойный ровный сигнал).
 */
class TelescopeBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    enum class State { OFF, CONNECTING, CONNECTED }

    private val sceneBitmap: Bitmap? = runCatching {
        BitmapFactory.decodeResource(
            resources,
            R.drawable.bg_telescope_scene,
            BitmapFactory.Options().apply { inScaled = false },
        )
    }.getOrNull()

    private val bgPaint = Paint().apply { color = Color.rgb(2, 3, 5) }
    private val scenePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val sceneRect = RectF()
    private val arcRect = RectF()
    private val highlightRect = RectF()

    // Мягкие ореолы — радиальные градиенты, масштабируются через canvas.
    private val starHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = RadialGradient(
            0f, 0f, STAR_HALO_RADIUS,
            intArrayOf(
                Color.argb(135, 176, 228, 255),
                Color.argb(60, 150, 214, 252),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    private val feedHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = RadialGradient(
            0f, 0f, FEED_HALO_RADIUS,
            intArrayOf(
                Color.argb(155, 196, 244, 255),
                Color.argb(78, 150, 232, 255),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.36f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    private val beaconGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = RadialGradient(
            0f, 0f, BEACON_GLOW_RADIUS,
            intArrayOf(
                Color.argb(245, 255, 120, 96),
                Color.argb(206, 255, 70, 54),
                Color.argb(120, 255, 54, 42),
                Color.argb(0, 255, 40, 32),
            ),
            floatArrayOf(0f, 0.23f, 0.52f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    private var targetState: State = State.OFF

    // Анимационные часы
    private var energy: Float = 0f          // 0 — сигнал погашен, 1 — идёт
    private var phase: Float = 0f           // фаза волновых фронтов, циклы
    private var beaconClock: Float = 0.31f * BEACON_PERIOD_SEC // старт с яркой вспышки

    private var animating = false
    private var frameScheduled = false
    private var lastFrameNanos = 0L
    private val choreographer = Choreographer.getInstance()

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        frameScheduled = false
        if (animating && isAttachedToWindow) {
            if (lastFrameNanos == 0L) lastFrameNanos = frameTimeNanos
            val dt = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.05f)
            lastFrameNanos = frameTimeNanos
            advance(dt)
            invalidate()
            scheduleFrame()
        }
    }

    fun setState(state: State) {
        targetState = state
    }

    /** Запускает анимацию (вызывать из Activity.onResume). */
    fun startAnimation() {
        if (animating) return
        animating = true
        lastFrameNanos = 0L
        scheduleFrame()
        invalidate()
    }

    /** Останавливает анимацию (вызывать из Activity.onPause). */
    fun stopAnimation() {
        animating = false
        frameScheduled = false
        choreographer.removeFrameCallback(frameCallback)
    }

    private fun scheduleFrame() {
        if (frameScheduled || !animating || !isAttachedToWindow) return
        frameScheduled = true
        choreographer.postFrameCallback(frameCallback)
    }

    private fun advance(dt: Float) {
        val targetEnergy = if (targetState == State.OFF) 0f else 1f
        if (energy < targetEnergy) {
            energy = (energy + dt * 1.75f).coerceAtMost(targetEnergy)
        } else if (energy > targetEnergy) {
            energy = (energy - dt * 0.95f).coerceAtLeast(targetEnergy)
        }
        val speed = when (targetState) {
            State.CONNECTING -> 0.95f
            State.CONNECTED -> 0.26f
            State.OFF -> if (energy > 0.02f) 0.18f else 0f
        }
        if (speed > 0f) {
            phase += dt * speed
            if (phase >= 1f) phase -= phase.toInt()
        }
        beaconClock += dt
        if (beaconClock > BEACON_PERIOD_SEC * 100f) beaconClock -= BEACON_PERIOD_SEC * 100f
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (animating) scheduleFrame()
    }

    override fun onDetachedFromWindow() {
        frameScheduled = false
        choreographer.removeFrameCallback(frameCallback)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        val bmp = sceneBitmap ?: return

        // Портретные экраны: сцена заполняет ширину, якорь сверху (небо и Луна
        // всегда видны, низ уходит под блок кнопок). Альбомные: вписываем по
        // высоте фрагмент до тарелки и центрируем по горизонтали.
        val scale: Float
        val tx: Float
        if (w > h) {
            scale = h / LANDSCAPE_DESIGN_HEIGHT
            tx = (w - DESIGN_W * scale) / 2f
        } else {
            scale = max(w / DESIGN_W, h / DESIGN_H)
            tx = (w - DESIGN_W * scale) / 2f
        }
        sceneRect.set(tx, 0f, tx + DESIGN_W * scale, DESIGN_H * scale)
        canvas.drawBitmap(bmp, null, sceneRect, scenePaint)

        canvas.save()
        canvas.translate(tx, 0f)
        canvas.scale(scale, scale)
        drawWavefronts(canvas)
        drawStarTarget(canvas)
        drawFeedFlare(canvas)
        drawBeacons(canvas)
        canvas.restore()
    }

    // ---- Волновые фронты: пунктирные дуги, бегущие от облучателя к звезде ----

    private fun drawWavefronts(canvas: Canvas) {
        val e = energy
        if (e <= 0.02f) return
        val maxR = BEAM_LEN + 560f
        val halfAngle = 25f
        val segments = 13
        val span = 2f * halfAngle / segments
        for (j in 0 until PULSES) {
            var t = j / PULSES.toFloat() + phase
            if (t >= 1f) t -= 1f
            val r = 82f + t * maxR
            val baseAlpha = Math.pow((1f - t).toDouble(), 1.15).toFloat() * e
            if (baseAlpha < 0.02f) continue
            val cr = (104f + (150f - 104f) * t).toInt()
            val cg = (230f + (128f - 230f) * t).toInt()
            val cb = 255
            arcRect.set(FEED_X - r, FEED_Y - r, FEED_X + r, FEED_Y + r)
            for (s in 0 until segments) {
                val a0 = ANGLE_DEG - halfAngle + s * span + span * 0.22f
                val ext = span * 0.56f
                // не рисуем фронты поверх увеличенной Луны (она в правом верхнем углу)
                val midAng = Math.toRadians((a0 + ext * 0.5f).toDouble())
                val mx = FEED_X + r * cos(midAng).toFloat()
                val my = FEED_Y + r * sin(midAng).toFloat()
                val mdx = mx - MOON_CX_APP
                val mdy = my - MOON_CY_APP
                val skipR = MOON_R_APP + 26f
                if (mdx * mdx + mdy * mdy < skipR * skipR) continue

                strokePaint.strokeWidth = max(3f, 9f - 4f * t)
                strokePaint.color = Color.argb(
                    (70f * baseAlpha).toInt().coerceIn(0, 255), cr, cg, cb,
                )
                canvas.drawArc(arcRect, a0, ext, false, strokePaint)

                strokePaint.strokeWidth = max(2f, 3.8f - 1.5f * t)
                strokePaint.color = Color.argb(
                    (230f * baseAlpha).toInt().coerceIn(0, 255), cr, cg, cb,
                )
                canvas.drawArc(arcRect, a0, ext, false, strokePaint)
            }
        }
    }

    // ---- Звезда-цель: ореол, догоняющие кольца, лучи и ядро -------------------

    private fun drawStarTarget(canvas: Canvas) {
        val e = energy.coerceIn(0f, 1f)
        val pulse = 0.78f + 0.22f * sin(phase * 2.0 * PI).toFloat()
        if (e > 0.02f) {
            canvas.save()
            canvas.translate(STAR_X, STAR_Y)
            starHaloPaint.alpha = (255f * pulse * e).toInt().coerceIn(0, 255)
            canvas.drawCircle(0f, 0f, STAR_HALO_RADIUS, starHaloPaint)
            canvas.restore()

            for (k in 0 until 2) {
                var t = phase + k * 0.5f
                if (t >= 1f) t -= 1f
                val rr = 26f + t * 86f
                strokePaint.strokeWidth = max(1f, 2.4f - 1.2f * t)
                strokePaint.color = Color.argb(
                    ((1f - t) * 100f * e).toInt().coerceIn(0, 255), 170, 226, 255,
                )
                canvas.drawCircle(STAR_X, STAR_Y, rr, strokePaint)
            }

            val cr = 148f * pulse * (0.35f + 0.65f * e)
            drawStarRay(canvas, 0.0, cr, 2.4f, 175f, e)
            drawStarRay(canvas, 90.0, cr, 2.4f, 175f, e)
            drawStarRay(canvas, 45.0, cr * 0.48f, 1.5f, 95f, e)
            drawStarRay(canvas, 135.0, cr * 0.48f, 1.5f, 95f, e)
        }

        val idle = 1f - e
        if (idle > 0.02f) {
            fillPaint.color = Color.argb((idle * 32f).toInt().coerceIn(0, 255), 190, 220, 255)
            canvas.drawCircle(STAR_X, STAR_Y, 10f, fillPaint)
        }
        val coreAlpha = (255f * (0.62f + 0.38f * e)).toInt().coerceIn(0, 255)
        fillPaint.color = Color.argb(coreAlpha, 232, 242, 255)
        canvas.drawCircle(STAR_X, STAR_Y, 4f + 4f * e, fillPaint)
        fillPaint.color = Color.argb(coreAlpha, 255, 255, 255)
        canvas.drawCircle(STAR_X, STAR_Y, 3.5f * (0.6f + 0.4f * e), fillPaint)
    }

    private fun drawStarRay(canvas: Canvas, angleDeg: Double, length: Float, width: Float, alpha: Float, e: Float) {
        val rad = Math.toRadians(angleDeg)
        val dx = cos(rad).toFloat()
        val dy = sin(rad).toFloat()
        strokePaint.strokeWidth = max(1f, width)
        strokePaint.color = Color.argb((alpha * e).toInt().coerceIn(0, 255), 215, 242, 255)
        canvas.drawLine(
            STAR_X - dx * length, STAR_Y - dy * length,
            STAR_X + dx * length, STAR_Y + dy * length,
            strokePaint,
        )
    }

    // ---- Вспышка у облучателя -------------------------------------------------

    private fun drawFeedFlare(canvas: Canvas) {
        val e = energy.coerceIn(0f, 1f)
        if (e <= 0.02f) return
        val fl = 0.65f + 0.35f * sin(phase * 4.0 * PI).toFloat()

        canvas.save()
        canvas.translate(FEED_X, FEED_Y)
        feedHaloPaint.alpha = (255f * fl * e).toInt().coerceIn(0, 255)
        canvas.drawCircle(0f, 0f, FEED_HALO_RADIUS, feedHaloPaint)
        canvas.restore()

        fillPaint.color = Color.argb((230f * fl * e).toInt().coerceIn(0, 255), 245, 250, 255)
        canvas.drawCircle(FEED_X, FEED_Y, 7f, fillPaint)

        val fc = 26f * fl
        strokePaint.strokeWidth = 1.8f
        strokePaint.color = Color.argb((200f * e).toInt().coerceIn(0, 255), 200, 242, 255)
        canvas.drawLine(
            FEED_X - PERP_X * fc, FEED_Y - PERP_Y * fc,
            FEED_X + PERP_X * fc, FEED_Y + PERP_Y * fc,
            strokePaint,
        )
        val fa = fc * 1.4f
        canvas.drawLine(
            FEED_X - AXIS_X * fa, FEED_Y - AXIS_Y * fa,
            FEED_X + AXIS_X * fa, FEED_Y + AXIS_Y * fa,
            strokePaint,
        )
    }

    // ---- Красные маячки: медленное плавное моргание, период 2,4 с -------------

    private fun drawBeacons(canvas: Canvas) {
        val wave = 0.5f + 0.5f * sin(beaconClock / BEACON_PERIOD_SEC * 2.0 * PI).toFloat()
        val tOn = ((wave - 0.22f) / 0.68f).coerceIn(0f, 1f)
        val smooth = tOn * tOn * (3f - 2f * tOn)
        val bl = smooth * 0.94f + 0.06f

        for (i in BEACONS.indices) {
            val bx = BEACONS[i][0]
            val by = BEACONS[i][1]
            val sc = BEACONS[i][2]

            // мягкий красный ореол
            val glowR = BEACON_GLOW_RADIUS * sc * (0.55f + 0.65f * bl)
            val k = glowR / BEACON_GLOW_RADIUS
            canvas.save()
            canvas.translate(bx, by)
            canvas.scale(k, k)
            beaconGlowPaint.alpha = (bl * 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(0f, 0f, BEACON_GLOW_RADIUS, beaconGlowPaint)
            canvas.restore()

            // колпак: тлеет в паузе и вспыхивает на пике
            val domeR = 6.4f * sc
            fillPaint.color = Color.rgb(
                lerpInt(112, 255, bl), lerpInt(26, 88, bl), lerpInt(28, 76, bl),
            )
            canvas.drawCircle(bx, by, domeR, fillPaint)
            fillPaint.color = Color.rgb(
                lerpInt(170, 255, bl), lerpInt(40, 158, bl), lerpInt(38, 142, bl),
            )
            canvas.drawCircle(bx, by, domeR * 0.74f, fillPaint)
            fillPaint.color = Color.argb(
                (110f + 130f * bl).toInt().coerceIn(0, 255), 255, 214, 198,
            )
            highlightRect.set(bx - 3.4f * sc, by - 4.4f * sc, bx - 0.4f * sc, by - 1.4f * sc)
            canvas.drawOval(highlightRect, fillPaint)
        }
    }

    private fun lerpInt(a: Int, b: Int, t: Float): Int =
        (a + (b - a) * t).toInt().coerceIn(0, 255)

    companion object {
        // Дизайн-координаты сцены 1080×2400
        private const val DESIGN_W = 1080f
        private const val DESIGN_H = 2400f
        private const val LANDSCAPE_DESIGN_HEIGHT = 1700f

        // Облучатель, звезда-цель и ось антенны (из процедурной сцены)
        private const val FEED_X = 502.8124f
        // Сцена в приложении поднята на 150 px ближе к Луне (см. bg_telescope_scene.webp).
        private const val FEED_Y = 1017.5165f
        private const val STAR_X = 262f
        private const val STAR_Y = 282f
        private const val AXIS_X = -0.31115334f
        private const val AXIS_Y = -0.9503597f
        private const val PERP_X = 0.9503597f
        private const val PERP_Y = -0.31115334f
        private const val BEAM_LEN = 773.9349f
        private const val ANGLE_DEG = 251.87125f
        private const val PULSES = 6

        // Увеличенная Луна в приложении (под кнопкой включения)
        private const val MOON_CX_APP = 822f
        private const val MOON_CY_APP = 480f
        private const val MOON_R_APP = 240f

        // Красные маячки: кромка слева/справа и мачта облучателя
        private const val BEACON_PERIOD_SEC = 2.4f
        private val BEACONS = arrayOf(
            floatArrayOf(250.0006f, 1278.4647f, 1.0f),
            floatArrayOf(899.0839f, 1143.0612f, 1.0f),
            floatArrayOf(511.9303f, 968.2330f, 0.76f),
        )

        private const val STAR_HALO_RADIUS = 58f
        private const val FEED_HALO_RADIUS = 46f
        private const val BEACON_GLOW_RADIUS = 58f
    }
}
