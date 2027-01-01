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

        val circle = Path().apply { addCircle(cx, cy, r, Path.Direction.CW) }
        c.save()
        c.clipPath(circle)
        drawSurface(c, cx, cy, r, kind, rng)
        drawShading(c, cx, cy, r)
        c.restore()

        if (kind == "saturn" || kind == "uranus") {
            c.save()
            // Передняя половина кольца — только ниже центра планеты.
            c.clipRect(0f, cy, w, h)
            drawRing(c, cx, cy, r, kind)
            c.restore()
        }

        // Тонкий светлый серп на освещённой стороне.
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
            color = Color.argb(82, 255, 255, 255)
        }
        c.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), 168f, 118f, false, rim)
    }

    private fun drawRing(c: Canvas, cx: Float, cy: Float, r: Float, kind: String) {
        c.save()
        if (kind == "saturn") {
            c.rotate(-17f, cx, cy)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
            val rings = arrayOf(
                floatArrayOf(1.94f, 0.115f, 155f, 216f, 192f, 144f),
                floatArrayOf(1.78f, 0.070f, 195f, 236f, 216f, 174f),
                floatArrayOf(1.58f, 0.050f, 100f, 202f, 178f, 130f),
                floatArrayOf(1.40f, 0.045f, 155f, 198f, 172f, 124f),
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
                strokeWidth = r * 0.03f
                color = Color.argb(140, 24, 22, 20)
            }
            c.drawOval(RectF(cx - r * 1.67f, cy - r * 0.50f, cx + r * 1.67f, cy + r * 0.50f), gap)
        } else {
            c.rotate(8f, cx, cy)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = r * 0.035f
                color = Color.argb(112, 176, 232, 238)
            }
            c.drawOval(RectF(cx - r * 0.34f, cy - r * 1.66f, cx + r * 0.34f, cy + r * 1.66f), p)
            p.strokeWidth = r * 0.02f
            p.color = Color.argb(64, 200, 240, 244)
            c.drawOval(RectF(cx - r * 0.28f, cy - r * 1.55f, cx + r * 0.28f, cy + r * 1.55f), p)
        }
        c.restore()
    }

    private fun drawSurface(c: Canvas, cx: Float, cy: Float, r: Float, kind: String, rng: Random) {
        val base = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, cy - r, 0f, cy + r,
                when (kind) {
                    "earth" -> intArrayOf(0xFF2C6DB0.toInt(), 0xFF1F4C86.toInt(), 0xFF173B6A.toInt())
                    "saturn" -> intArrayOf(0xFFE8D5A8.toInt(), 0xFFD2B988.toInt(), 0xFFE0C692.toInt(), 0xFFBFA271.toInt(), 0xFFD4BA86.toInt())
                    "jupiter" -> intArrayOf(0xFFE4D0B0.toInt(), 0xFFC69A70.toInt(), 0xFFE9D9BE.toInt(), 0xFFA97854.toInt(), 0xFFE0C39A.toInt(), 0xFFC18A62.toInt(), 0xFFEADBC2.toInt(), 0xFF9F7150.toInt(), 0xFFD8B68A.toInt())
                    "neptune" -> intArrayOf(0xFF2E63C8.toInt(), 0xFF1E4696.toInt(), 0xFF2A58B6.toInt(), 0xFF173A84.toInt())
                    "mars" -> intArrayOf(0xFFD08258.toInt(), 0xFFB5603C.toInt(), 0xFFC97650.toInt(), 0xFF9C5236.toInt())
                    "uranus" -> intArrayOf(0xFFA8E2E6.toInt(), 0xFF7EC8D2.toInt(), 0xFF96D8DE.toInt(), 0xFF6DB8C4.toInt())
                    "pluto" -> intArrayOf(0xFFB7A696.toInt(), 0xFF8E7C70.toInt(), 0xFFA89688.toInt(), 0xFF77675E.toInt())
                    else -> intArrayOf(0xFFA6A29C.toInt(), 0xFF807D79.toInt(), 0xFF93908B.toInt(), 0xFF6B6966.toInt())
                },
                null,
                Shader.TileMode.CLAMP,
            )
        }
        c.drawCircle(cx, cy, r, base)

        when (kind) {
            "earth" -> {
                val land = Paint(Paint.ANTI_ALIAS_FLAG)
                val greens = intArrayOf(0xFF3F7A52.toInt(), 0xFF4E8A5E.toInt(), 0xFF6C7E50.toInt(), 0xFF8C7A55.toInt())
                for (i in 0 until 9) {
                    val px = cx + (rng.nextFloat() * 2f - 1f) * r * 0.8f
                    val py = cy + (rng.nextFloat() * 2f - 1f) * r * 0.75f
                    val rw = r * (0.18f + rng.nextFloat() * 0.34f)
                    val rh = r * (0.12f + rng.nextFloat() * 0.25f)
                    land.color = greens[i % greens.size]
                    land.alpha = 205
                    c.drawOval(RectF(px - rw, py - rh, px + rw, py + rh), land)
                }
                // Облака.
                val cloud = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
                for (i in 0 until 10) {
                    cloud.color = Color.argb(85 + rng.nextInt(55), 240, 246, 255)
                    cloud.strokeWidth = r * (0.025f + rng.nextFloat() * 0.04f)
                    val px = cx + (rng.nextFloat() * 2f - 1f) * r * 0.85f
                    val py = cy + (rng.nextFloat() * 2f - 1f) * r * 0.8f
                    val rw = r * (0.16f + rng.nextFloat() * 0.28f)
                    val rh = r * (0.04f + rng.nextFloat() * 0.05f)
                    c.drawArc(RectF(px - rw, py - rh, px + rw, py + rh), rng.nextFloat() * 120f, 110f + rng.nextFloat() * 130f, false, cloud)
                }
                val cap = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 238, 245, 252) }
                c.drawOval(RectF(cx - r * 0.62f, cy - r * 1.06f, cx + r * 0.62f, cy - r * 0.72f), cap)
                c.drawOval(RectF(cx - r * 0.58f, cy + r * 0.76f, cx + r * 0.58f, cy + r * 1.05f), cap)
            }
            "saturn" -> {
                val band = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(34, 92, 72, 40) }
                for (i in 0 until 6) {
                    val py = cy + (rng.nextFloat() * 2f - 1f) * r * 0.8f
                    val rh = r * (0.03f + rng.nextFloat() * 0.05f)
                    c.drawOval(RectF(cx - r * 1.2f, py - rh, cx + r * 1.2f, py + rh), band)
                }
            }
            "jupiter" -> {
                // Волнистые полосы и Большое красное пятно.
                val band = Paint(Paint.ANTI_ALIAS_FLAG)
                for (i in 0 until 11) {
                    val py = cy - r + (i + 0.5f) / 11f * 2f * r
                    band.color = if (i % 2 == 0) Color.argb(34, 255, 238, 212) else Color.argb(30, 96, 60, 40)
                    val rh = r * (0.025f + rng.nextFloat() * 0.035f)
                    c.drawOval(RectF(cx - r * 1.15f, py - rh, cx + r * 1.15f, py + rh), band)
                }
                val spot = Paint(Paint.ANTI_ALIAS_FLAG)
                val sx = cx + r * 0.30f
                val sy = cy + r * 0.30f
                spot.shader = RadialGradient(
                    sx, sy, r * 0.24f,
                    intArrayOf(Color.argb(225, 188, 92, 62), Color.argb(170, 160, 70, 50), Color.TRANSPARENT),
                    floatArrayOf(0f, 0.62f, 1f),
                    Shader.TileMode.CLAMP,
                )
                c.drawOval(RectF(sx - r * 0.24f, sy - r * 0.13f, sx + r * 0.24f, sy + r * 0.13f), spot)
            }
            "neptune" -> {
                val band = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(30, 140, 190, 255) }
                for (i in 0 until 5) {
                    val py = cy + (rng.nextFloat() * 2f - 1f) * r * 0.75f
                    val rh = r * (0.025f + rng.nextFloat() * 0.04f)
                    c.drawOval(RectF(cx - r * 1.1f, py - rh, cx + r * 1.1f, py + rh), band)
                }
                val streak = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(120, 190, 220, 255) }
                c.save()
                c.rotate(-16f, cx, cy)
                c.drawOval(RectF(cx - r * 0.55f, cy - r * 0.20f, cx + r * 0.35f, cy - r * 0.10f), streak)
                c.restore()
            }
            "mars" -> {
                val patch = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(84, 92, 46, 34) }
                for (i in 0 until 6) {
                    val px = cx + (rng.nextFloat() * 2f - 1f) * r * 0.65f
                    val py = cy + (rng.nextFloat() * 2f - 1f) * r * 0.6f
                    val rw = r * (0.12f + rng.nextFloat() * 0.24f)
                    val rh = r * (0.08f + rng.nextFloat() * 0.16f)
                    c.drawOval(RectF(px - rw, py - rh, px + rw, py + rh), patch)
                }
                val cap = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(205, 240, 236, 230) }
                c.drawOval(RectF(cx - r * 0.42f, cy - r * 1.04f, cx + r * 0.42f, cy - r * 0.78f), cap)
            }
            "uranus" -> {
                val band = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(26, 255, 255, 255) }
                for (i in 0 until 4) {
                    val py = cy + (rng.nextFloat() * 2f - 1f) * r * 0.65f
                    val rh = r * (0.025f + rng.nextFloat() * 0.03f)
                    c.drawOval(RectF(cx - r * 1.05f, py - rh, cx + r * 1.05f, py + rh), band)
                }
            }
            "pluto" -> {
                val heart = Paint(Paint.ANTI_ALIAS_FLAG)
                for (i in 0 until 5) {
                    heart.color = Color.argb(38, 70, 58, 52)
                    val px = cx + (rng.nextFloat() * 2f - 1f) * r * 0.6f
                    val py = cy + (rng.nextFloat() * 2f - 1f) * r * 0.6f
                    val rw = r * (0.14f + rng.nextFloat() * 0.2f)
                    val rh = r * (0.1f + rng.nextFloat() * 0.15f)
                    c.drawOval(RectF(px - rw, py - rh, px + rw, py + rh), heart)
                }
                val light = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 226, 214, 200) }
                c.drawOval(RectF(cx - r * 0.42f, cy - r * 0.05f, cx + r * 0.08f, cy + r * 0.42f), light)
                c.drawOval(RectF(cx - r * 0.10f, cy - r * 0.02f, cx + r * 0.42f, cy + r * 0.40f), light)
            }
            else -> {
                // Меркурий: кратеры с тёмным дном и светлым краем.
                val crater = Paint(Paint.ANTI_ALIAS_FLAG)
                val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
                for (i in 0 until 42) {
                    val angle = rng.nextFloat() * 6.2832f
                    val dist = rng.nextFloat().pow(0.65f) * r * 0.9f
                    val px = cx + kotlin.math.cos(angle) * dist
                    val py = cy + kotlin.math.sin(angle) * dist
                    val cr = r * (0.035f + rng.nextFloat() * 0.09f)
                    crater.color = Color.argb(55 + rng.nextInt(55), 48, 46, 46)
                    c.drawCircle(px, py, cr, crater)
                    rim.strokeWidth = maxOf(1f, cr * 0.22f)
                    rim.color = Color.argb(75 + rng.nextInt(60), 218, 216, 212)
                    c.drawArc(RectF(px - cr, py - cr, px + cr, py + cr), 190f + rng.nextFloat() * 30f, 120f + rng.nextFloat() * 30f, false, rim)
                }
            }
        }
    }

    private fun drawShading(c: Canvas, cx: Float, cy: Float, r: Float) {
        val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx - r * 0.38f, cy - r * 0.38f, r * 1.62f,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.argb(24, 0, 0, 0),
                    Color.argb(120, 0, 0, 8),
                    Color.argb(214, 0, 0, 6),
                ),
                floatArrayOf(0f, 0.48f, 0.82f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawCircle(cx, cy, r, shadow)
        val light = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx - r * 0.44f, cy - r * 0.44f, r * 0.85f,
                intArrayOf(
                    Color.argb(44, 255, 255, 255),
                    Color.argb(13, 255, 255, 255),
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawCircle(cx, cy, r, light)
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
