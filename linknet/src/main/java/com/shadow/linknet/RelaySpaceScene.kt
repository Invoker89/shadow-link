package com.shadow.linknet

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import java.util.Locale
import java.util.Random
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Космический фон «Теневого ретранслятора» для главного экрана Link NET.
 *
 * Статическая часть (градиент, туманность, звёзды, HUD-сетка, шкала рисок и
 * планета выбранного режима) рисуется один раз в bitmap и кэшируется; каждый
 * кадр поверх неё рисуется только анимация — яркий метеоритный дождь и мерцание
 * нескольких звёзд. Планета соответствует режиму:
 *
 *  AUTO — Земля, NOVA — Сатурн, WARP — Юпитер, MASQUE — Нептун,
 *  OPERA — Марс, PROTON — Уран, TOR — Плутон, WHITE — Меркурий.
 */
internal class RelaySpaceScene(
    private val width: Int,
    private val height: Int,
    private val density: Float,
    val planetKey: String,
) {
    private val staticLayer: Bitmap = buildStaticLayer()
    private val meteors: List<Meteor> = buildMeteors()
    private val twinkles: List<Twinkle> = buildTwinkles()

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    fun recycle() {
        if (!staticLayer.isRecycled) staticLayer.recycle()
    }

    fun draw(canvas: Canvas, elapsedSec: Float) {
        if (staticLayer.isRecycled) return
        canvas.drawBitmap(staticLayer, 0f, 0f, null)
        drawTwinkles(canvas, elapsedSec)
        drawMeteors(canvas, elapsedSec)
    }

    // ---- анимация ------------------------------------------------------------

    private data class Meteor(
        val cycle: Float,
        val phase: Float,
        val startX: Float,
        val startY: Float,
        val travel: Float,
        val length: Float,
        val width: Float,
        val peakAlpha: Float,
        val warm: Boolean,
    )

    private data class Twinkle(
        val x: Float,
        val y: Float,
        val radius: Float,
        val speed: Float,
        val phase: Float,
        val baseAlpha: Int,
    )

    private fun buildMeteors(): List<Meteor> {
        val rng = Random(0x5EED1234L + planetKey.hashCode())
        val list = ArrayList<Meteor>(22)
        for (i in 0 until 22) {
            val cycle = 4.2f + rng.nextFloat() * 5.6f
            val phase = rng.nextFloat()
            val startX = width * (0.22f + rng.nextFloat() * 1.02f)
            val startY = height * (-0.06f + rng.nextFloat() * 0.74f)
            val travel = maxOf(width, height) * (0.34f + rng.nextFloat() * 0.38f)
            val length = (110f + rng.nextFloat() * 300f) * density
            val widthDp = (1.2f + rng.nextFloat() * 2.0f) * density
            val peak = 0.60f + rng.nextFloat() * 0.40f
            list.add(Meteor(cycle, phase, startX, startY, travel, length, widthDp, peak, rng.nextBoolean()))
        }
        return list
    }

    private fun buildTwinkles(): List<Twinkle> {
        val rng = Random(0x71A2C3L + width * 17 + height)
        val list = ArrayList<Twinkle>(26)
        for (i in 0 until 26) {
            list.add(
                Twinkle(
                    x = rng.nextFloat() * width,
                    y = rng.nextFloat() * height * 0.86f,
                    radius = (0.9f + rng.nextFloat() * 1.7f) * density,
                    speed = 0.7f + rng.nextFloat() * 1.8f,
                    phase = rng.nextFloat() * 6.28f,
                    baseAlpha = 90 + rng.nextInt(100),
                )
            )
        }
        return list
    }

    private fun drawTwinkles(canvas: Canvas, elapsedSec: Float) {
        for (t in twinkles) {
            val pulse = 0.5f + 0.5f * sin(elapsedSec * t.speed + t.phase)
            val alpha = (t.baseAlpha * (0.35f + 0.65f * pulse)).toInt().coerceIn(0, 255)
            dotPaint.color = Color.argb(alpha, 235, 244, 255)
            canvas.drawCircle(t.x, t.y, t.radius, dotPaint)
            if (t.radius > 1.7f * density && pulse > 0.72f) {
                val a = (alpha * 0.35f).toInt()
                linePaint.color = Color.argb(a, 225, 240, 255)
                linePaint.strokeWidth = 1.1f * density
                val cr = t.radius * 3.4f
                canvas.drawLine(t.x - cr, t.y, t.x + cr, t.y, linePaint)
                canvas.drawLine(t.x, t.y - cr, t.x, t.y + cr, linePaint)
            }
        }
    }

    private fun drawMeteors(canvas: Canvas, elapsedSec: Float) {
        // Направление полёта: сверху-справа вниз-влево; хвост тянется назад.
        val dirX = -0.78f
        val dirY = 0.63f
        val tailX = 0.78f
        val tailY = -0.63f
        val activeFraction = 0.36f
        for (m in meteors) {
            val u = ((elapsedSec / m.cycle + m.phase) % 1f + 1f) % 1f
            if (u > activeFraction) continue
            val t = u / activeFraction
            val fadeIn = minOf(1f, t / 0.12f)
            val fadeOut = minOf(1f, (1f - t) / 0.32f)
            val alphaScale = sin(t * PI).toFloat().coerceIn(0f, 1f) *
                minOf(fadeIn, fadeOut) * m.peakAlpha
            if (alphaScale <= 0.01f) continue

            val hx = m.startX + dirX * m.travel * t
            val hy = m.startY + dirY * m.travel * t
            val tx = hx + tailX * m.length
            val ty = hy + tailY * m.length
            val r = if (m.warm) 255 else 228
            val g = if (m.warm) 246 else 244
            val b = if (m.warm) 232 else 255

            // Хвост: сегменты с затуханием к концу; ярче, чем в прежнем концепте.
            val segments = 12
            for (s in 0 until segments) {
                val t0 = s / segments.toFloat()
                val t1 = (s + 1) / segments.toFloat()
                val x0 = hx + (tx - hx) * t0
                val y0 = hy + (ty - hy) * t0
                val x1 = hx + (tx - hx) * t1
                val y1 = hy + (ty - hy) * t1
                val a = (alphaScale * 245f * (1f - t0).pow(1.35f)).toInt().coerceIn(0, 255)
                if (a <= 2) continue
                linePaint.color = Color.argb(a, r, g, b)
                linePaint.strokeWidth = (m.width * (0.32f + 0.68f * (1f - t0))).coerceAtLeast(1f)
                canvas.drawLine(x0, y0, x1, y1, linePaint)
            }

            // Яркая головка: мягкий ореол, белое ядро и короткий крест у ярких.
            val glowR = 9.5f * density * (0.72f + 0.45f * m.peakAlpha)
            dotPaint.color = Color.argb((72 * alphaScale).toInt().coerceIn(0, 255), r, g, b)
            canvas.drawCircle(hx, hy, glowR, dotPaint)
            dotPaint.color = Color.argb((165 * alphaScale).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawCircle(hx, hy, glowR * 0.44f, dotPaint)
            dotPaint.color = Color.argb((255 * alphaScale).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawCircle(hx, hy, m.width * 1.15f, dotPaint)
            if (m.peakAlpha > 0.86f) {
                linePaint.color = Color.argb((155 * alphaScale).toInt().coerceIn(0, 255), 255, 255, 255)
                linePaint.strokeWidth = 1.2f * density
                val cr = 7.5f * density
                canvas.drawLine(hx - cr, hy, hx + cr, hy, linePaint)
                canvas.drawLine(hx, hy - cr, hx, hy + cr, linePaint)
            }
        }
    }

    // ---- статический слой ----------------------------------------------------

    private fun buildStaticLayer(): Bitmap {
        val bmp = Bitmap.createBitmap(width.coerceAtLeast(1), height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val w = width.toFloat()
        val h = height.toFloat()
        val rng = Random(90210L + width * 31 + height)

        val bg = Paint().apply {
            shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(0xFF070A12.toInt(), 0xFF05060A.toInt(), 0xFF04050A.toInt()),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, w, h, bg)

        // Мягкие туманности.
        val nebula = Paint(Paint.ANTI_ALIAS_FLAG)
        val palette = arrayOf(
            intArrayOf(22, 58, 96),
            intArrayOf(44, 38, 96),
            intArrayOf(16, 52, 80),
        )
        for (i in 0 until 5) {
            val cx = rng.nextFloat() * w
            val cy = rng.nextFloat() * h * 0.85f
            val radius = (0.42f + rng.nextFloat() * 0.4f) * w
            val rgb = palette[i % palette.size]
            nebula.shader = RadialGradient(
                cx, cy, radius,
                intArrayOf(
                    Color.argb(20, rgb[0], rgb[1], rgb[2]),
                    Color.argb(8, rgb[0], rgb[1], rgb[2]),
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
            c.drawCircle(cx, cy, radius, nebula)
        }

        // HUD-сетка (та же, что у «Теневого ретранслятора»).
        val grid = Paint().apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = Color.argb(9, 255, 255, 255)
        }
        val step = 28f * density
        var gx = (width % step) / 2f
        while (gx < w) {
            c.drawLine(gx, 0f, gx, h, grid)
            gx += step
        }
        var gy = (height % step) / 2f
        while (gy < h) {
            c.drawLine(0f, gy, w, gy, grid)
            gy += step
        }

        // Звёзды.
        val star = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val count = (width * height / 5200.0).toInt().coerceIn(90, 440)
        val tints = arrayOf(
            intArrayOf(255, 255, 255),
            intArrayOf(205, 228, 255),
            intArrayOf(255, 240, 218),
            intArrayOf(185, 220, 255),
        )
        for (i in 0 until count) {
            val x = rng.nextFloat() * w
            val y = rng.nextFloat() * h
            val radius = (0.45f + rng.nextFloat() * rng.nextFloat() * 1.6f) * density
            val alpha = (70 + rng.nextInt(160)) * 0.72f
            val tint = tints[rng.nextInt(tints.size)]
            star.color = Color.argb(alpha.toInt().coerceIn(0, 255), tint[0], tint[1], tint[2])
            c.drawCircle(x, y, radius, star)
            if (radius > 1.5f * density && rng.nextFloat() < 0.3f) {
                star.style = Paint.Style.STROKE
                star.strokeWidth = 1f
                star.color = Color.argb(36, tint[0], tint[1], tint[2])
                val cr = radius * 3.1f
                c.drawLine(x - cr, y, x + cr, y, star)
                c.drawLine(x, y - cr, x, y + cr, star)
                star.style = Paint.Style.FILL
            }
        }

        // Риски по верхнему и нижнему краю.
        val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = maxOf(1f, 0.7f * density)
            color = Color.argb(56, 190, 226, 255)
        }
        val tickLen = 5f * density
        var tx = (width % step) / 2f
        while (tx < w) {
            c.drawLine(tx, 0f, tx, tickLen, tick)
            c.drawLine(tx, h - tickLen, tx, h, tick)
            tx += step
        }

        drawPlanet(c, w, h, rng)
        return bmp
    }

    // ---- планеты -------------------------------------------------------------

    private fun drawPlanet(c: Canvas, w: Float, h: Float, rng: Random) {
        val kind = when (planetKey) {
            "nova" -> "saturn"
            "ru" -> "jupiter"
            "masque" -> "neptune"
            "opera" -> "mars"
            "proton" -> "uranus"
            "tor" -> "pluto"
            "dns" -> "mercury"
            else -> "earth"
        }
        val cx = w * 0.80f
        val cy = h * 0.205f
        val r = when (kind) {
            "saturn" -> w * 0.255f
            "uranus" -> w * 0.275f
            "jupiter", "earth" -> w * 0.315f
            else -> w * 0.325f
        }

        val glowRgb = when (kind) {
            "earth" -> intArrayOf(90, 160, 235)
            "neptune" -> intArrayOf(70, 130, 255)
            "uranus" -> intArrayOf(140, 228, 236)
            "mars" -> intArrayOf(224, 126, 86)
            "jupiter" -> intArrayOf(224, 178, 130)
            "saturn" -> intArrayOf(226, 204, 154)
            else -> null
        }
        if (glowRgb != null) {
            val glow = Paint(Paint.ANTI_ALIAS_FLAG)
            glow.shader = RadialGradient(
                cx, cy, r * 1.18f,
                intArrayOf(
                    Color.argb(0, glowRgb[0], glowRgb[1], glowRgb[2]),
                    Color.argb(34, glowRgb[0], glowRgb[1], glowRgb[2]),
                    Color.argb(18, glowRgb[0], glowRgb[1], glowRgb[2]),
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0.72f, 0.88f, 0.95f, 1f),
                Shader.TileMode.CLAMP,
            )
            c.drawCircle(cx, cy, r * 1.18f, glow)
        }

        if (kind == "saturn" || kind == "uranus") drawRing(c, cx, cy, r, kind)

        // Планета рендерится процедурно попиксельно (сфера, текстура, свет)
        // и кэшируется в bitmap: см. RelayPlanetRenderer.
        val renderSize = if (width >= 1440) 512 else 384
        val planet = RelayPlanetRenderer.render(kind, renderSize)
        if (!planet.isRecycled) {
            c.drawBitmap(
                planet,
                null,
                RectF(cx - r, cy - r, cx + r, cy + r),
                Paint(Paint.FILTER_BITMAP_FLAG),
            )
        }

        if (kind == "saturn" || kind == "uranus") {
            c.save()
            // Передняя половина кольца — только ниже центра планеты.
            c.clipRect(0f, cy, w, h)
            drawRing(c, cx, cy, r, kind)
            c.restore()
        }
    }

    private fun drawRing(c: Canvas, cx: Float, cy: Float, r: Float, kind: String) {
        c.save()
        if (kind == "saturn") {
            c.rotate(-17f, cx, cy)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
            val rings = arrayOf(
                floatArrayOf(1.98f, 0.10f, 120f, 202f, 178f, 134f),
                floatArrayOf(1.86f, 0.10f, 175f, 226f, 204f, 160f),
                floatArrayOf(1.75f, 0.15f, 200f, 238f, 220f, 180f),
                floatArrayOf(1.60f, 0.06f, 85f, 206f, 182f, 140f),
                floatArrayOf(1.49f, 0.08f, 120f, 224f, 200f, 156f),
                floatArrayOf(1.36f, 0.05f, 95f, 198f, 174f, 130f),
            )
            for (ring in rings) {
                val rx = r * ring[0]
                val ry = rx * 0.30f
                p.strokeWidth = r * ring[1]
                p.color = Color.argb(ring[2].toInt(), ring[3].toInt(), ring[4].toInt(), ring[5].toInt())
                c.drawOval(RectF(cx - rx, cy - ry, cx + rx, cy + ry), p)
            }
            val gap = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = r * 0.028f
                color = Color.argb(170, 18, 16, 14)
            }
            c.drawOval(RectF(cx - r * 1.665f, cy - r * 0.50f, cx + r * 1.665f, cy + r * 0.50f), gap)
            p.strokeWidth = r * 0.014f
            p.color = Color.argb(140, 244, 232, 204)
            c.drawOval(RectF(cx - r * 2.03f, cy - r * 0.61f, cx + r * 2.03f, cy + r * 0.61f), p)
        } else {
            // Уран: тонкое плоское кольцо (а не «торчком»), чуть наклонённое.
            c.rotate(-14f, cx, cy)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
            val rings = arrayOf(
                floatArrayOf(1.62f, 0.020f, 92f),
                floatArrayOf(1.48f, 0.016f, 64f),
                floatArrayOf(1.34f, 0.012f, 44f),
            )
            for (ring in rings) {
                val rx = r * ring[0]
                val ry = rx * 0.28f
                p.strokeWidth = r * ring[1]
                p.color = Color.argb(ring[2].toInt(), 182, 234, 240)
                c.drawOval(RectF(cx - rx, cy - ry, cx + rx, cy + ry), p)
            }
        }
        c.restore()
    }
}


/** Общий кэш статического слоя: один bitmap на текущий размер и планету. */
internal object RelaySpaceCache {
    private var cachedScene: RelaySpaceScene? = null
    private var sizeKey: String = ""

    fun normalizePlanetKey(raw: String): String = when (raw.trim().lowercase(Locale.US)) {
        "nova" -> "nova"
        "ru", "warp" -> "ru"
        "masque" -> "masque"
        "opera" -> "opera"
        "proton" -> "proton"
        "tor" -> "tor"
        "dns", "white" -> "dns"
        else -> "auto"
    }

    @Synchronized
    fun scene(width: Int, height: Int, density: Float, planetKey: String): RelaySpaceScene? {
        if (width <= 0 || height <= 0) return null
        val normalized = normalizePlanetKey(planetKey)
        val key = "$width|$height|$density|$normalized"
        if (key == sizeKey) return cachedScene
        cachedScene?.recycle()
        val created = runCatching {
            RelaySpaceScene(width, height, density, normalized)
        }.getOrNull()
        cachedScene = created
        sizeKey = if (created != null) key else ""
        return created
    }
}
