package com.shadow.linknet

import android.graphics.Bitmap
import android.graphics.Color
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Процедурный рендерер планет для космического фона Link NET.
 *
 * Каждая планета считается попиксельно как сфера: нормаль, широта/долгота,
 * процедурная текстура (полосы и вихри газовых гигантов, континенты/облака
 * Земли, кратеры Меркурия, полярные шапки Марса и т.д.), освещение от верхнего
 * левого источника, лимбовое затемнение и тонкий атмосферный ореол. Результат
 * кэшируется в bitmap, поэтому повторный выбор режима не пересчитывает пиксели.
 */
internal object RelayPlanetRenderer {

    private val cache = HashMap<String, Bitmap>()
    private val cacheOrder = ArrayDeque<String>()

    fun render(kind: String, size: Int): Bitmap {
        val key = "$kind@$size"
        synchronized(this) {
            cache[key]?.let { if (!it.isRecycled) return it }
        }
        val built = build(kind, size)
        synchronized(this) {
            cache[key] = built
            cacheOrder.addLast(key)
            while (cacheOrder.size > 4) {
                val oldest = cacheOrder.removeFirst()
                if (oldest != key) cache.remove(oldest)?.recycle()
            }
        }
        return built
    }

    private class Crater(val lon: Float, val lat: Float, val rad: Float, val depth: Float)

    private fun buildCraters(): List<Crater> {
        val rng = Random(20270101L)
        val list = ArrayList<Crater>(34)
        for (i in 0 until 34) {
            val rad = 0.035f + rng.nextFloat().pow(1.6f) * 0.12f
            list.add(
                Crater(
                    lon = (rng.nextFloat() * 2f - 1f) * 0.88f,
                    lat = (rng.nextFloat() * 2f - 1f) * 0.86f,
                    rad = rad,
                    depth = 0.30f + rng.nextFloat() * 0.28f,
                )
            )
        }
        return list
    }

    private val jupiterPalette = intArrayOf(
        0xFFEADAC2.toInt(), 0xFFCBA37C.toInt(), 0xFFEEDFCB.toInt(), 0xFFAE7C56.toInt(),
        0xFFE5C9A4.toInt(), 0xFFC08A63.toInt(), 0xFFF1E3CC.toInt(), 0xFFA67551.toInt(),
        0xFFD7B189.toInt(),
    )
    private val saturnPalette = intArrayOf(
        0xFFF2E4C4.toInt(), 0xFFDFC99E.toInt(), 0xFFECDAB4.toInt(), 0xFFCEB486.toInt(),
        0xFFE7D2A8.toInt(), 0xFFD6BE90.toInt(), 0xFFE2CA98.toInt(),
    )
    private val neptunePalette = intArrayOf(
        0xFF3A6FD8.toInt(), 0xFF244DC0.toInt(), 0xFF3B6CCC.toInt(), 0xFF1B3F92.toInt(),
        0xFF2F5CBC.toInt(), 0xFF1F459A.toInt(),
    )
    private val uranusPalette = intArrayOf(
        0xFFBCEEF0.toInt(), 0xFF9EDCE3.toInt(), 0xFFB0E6EA.toInt(), 0xFF91D4DC.toInt(),
        0xFFA8E0E6.toInt(),
    )

    private fun build(kind: String, size: Int): Bitmap {
        val pixels = IntArray(size * size)
        val half = size / 2f
        val radiusPx = (size - 2) / 2f
        // Свет сверху-слева-спереди.
        val lx0 = -0.54f
        val ly0 = -0.42f
        val lz0 = 0.73f
        val lLen = sqrt(lx0 * lx0 + ly0 * ly0 + lz0 * lz0)
        val lx = lx0 / lLen
        val ly = ly0 / lLen
        val lz = lz0 / lLen
        val seed = kind.hashCode() and 0x7fffffff
        val craters = if (kind == "mercury") buildCraters() else emptyList()
        val rgb = FloatArray(3)
        val ambient = when (kind) {
            "earth" -> 0.12f
            "neptune" -> 0.14f
            "mercury", "mars", "pluto" -> 0.14f
            else -> 0.17f
        }
        val rimR: Float
        val rimG: Float
        val rimB: Float
        when (kind) {
            "earth" -> { rimR = 95f; rimG = 165f; rimB = 240f }
            "neptune" -> { rimR = 80f; rimG = 140f; rimB = 255f }
            "uranus" -> { rimR = 150f; rimG = 232f; rimB = 240f }
            "mars" -> { rimR = 226f; rimG = 132f; rimB = 90f }
            "jupiter", "saturn" -> { rimR = 226f; rimG = 196f; rimB = 160f }
            else -> { rimR = 0f; rimG = 0f; rimB = 0f }
        }

        for (py in 0 until size) {
            val ny = (py + 0.5f - half) / radiusPx
            for (px in 0 until size) {
                val nx = (px + 0.5f - half) / radiusPx
                val d2 = nx * nx + ny * ny
                if (d2 > 1f) continue
                val dist = sqrt(d2)
                val nz = sqrt(max(0f, 1f - d2))

                // Долгота/широта видимой полусферы: текстура «обёрнута» на шар.
                val lon = atan2(nx, nz) / (PI.toFloat() * 0.5f)
                val lat = asin(ny.coerceIn(-1f, 1f)) / (PI.toFloat() * 0.5f)

                when (kind) {
                    "jupiter" -> jupiterColor(lon, lat, seed, rgb)
                    "saturn" -> saturnColor(lon, lat, seed, rgb)
                    "neptune" -> neptuneColor(lon, lat, seed, rgb)
                    "uranus" -> uranusColor(lon, lat, seed, rgb)
                    "earth" -> earthColor(lon, lat, rgb)
                    "mars" -> marsColor(lon, lat, seed, rgb)
                    "pluto" -> plutoColor(lon, lat, seed, rgb)
                    else -> mercuryColor(lon, lat, seed, craters, rgb)
                }

                // Освещение: diffuse + мягкий лимб + тонкий атмосферный ореол.
                val ndl = max(0f, nx * lx + ny * ly + nz * lz)
                val diff = ndl.pow(0.88f)
                val lit = ambient + (1f - ambient) * diff
                val limb = 0.68f + 0.32f * nz.pow(0.42f)
                var r = rgb[0] * lit * limb
                var g = rgb[1] * lit * limb
                var b = rgb[2] * lit * limb
                if (rimR > 0f) {
                    val rim = (1f - nz).pow(2.6f) * (0.30f + 0.70f * diff)
                    r += rimR * rim * 0.55f
                    g += rimG * rim * 0.55f
                    b += rimB * rim * 0.55f
                }
                val alpha = (radiusPx * (1f - dist) / 1.4f).coerceIn(0f, 1f) * 255f
                if (alpha <= 0f) continue
                pixels[py * size + px] = Color.argb(
                    alpha.toInt().coerceIn(0, 255),
                    r.toInt().coerceIn(0, 255),
                    g.toInt().coerceIn(0, 255),
                    b.toInt().coerceIn(0, 255),
                )
            }
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
    }

    // ---- газовые гиганты ------------------------------------------------------

    private fun jupiterColor(lon: Float, lat: Float, seed: Int, out: FloatArray) {
        val turb = (fbm(lon * 2.4f + 1.1f, lat * 2.0f, 4, seed) - 0.5f) * 0.55f
        val bandCoord = ((lat + 1f) * 0.5f + turb * 0.32f).coerceIn(0f, 1f)
        paletteInto(jupiterPalette, bandCoord, out)
        // Тонкие волнистые полосы и турбулентность.
        val fine = fbm(lon * 3.6f + 0.4f, lat * 15f, 3, seed + 21) - 0.5f
        val wave = sin((lat * 26f + turb * 9f) * PI.toFloat())
        val k = 1f + fine * 0.20f + wave * 0.04f
        out[0] *= k; out[1] *= k; out[2] *= k
        // Большое красное пятно с завихрением и светлым воротником.
        val dx = (lon - 0.44f) / 0.27f
        val dy = (lat - 0.24f) / 0.115f
        val sd = dx * dx + dy * dy
        if (sd < 1.75f) {
            if (sd < 1f) {
                val swirl = 0.82f + 0.30f * fbm(lon * 9f, lat * 12f, 3, seed + 33)
                val kk = (1f - sd).pow(0.55f)
                out[0] = lerp(out[0], 190f * swirl, kk)
                out[1] = lerp(out[1], 84f * swirl, kk)
                out[2] = lerp(out[2], 56f * swirl, kk)
            } else {
                val kk = (1.75f - sd) / 0.75f * 0.22f
                out[0] = lerp(out[0], 238f, kk)
                out[1] = lerp(out[1], 226f, kk)
                out[2] = lerp(out[2], 208f, kk)
            }
        }
        // Полярные области темнее и холоднее.
        val pole = (abs(lat) - 0.70f) / 0.30f
        if (pole > 0f) {
            val kk = min(1f, pole) * 0.36f
            out[0] = lerp(out[0], 120f, kk)
            out[1] = lerp(out[1], 96f, kk)
            out[2] = lerp(out[2], 84f, kk)
        }
    }

    private fun saturnColor(lon: Float, lat: Float, seed: Int, out: FloatArray) {
        val turb = (fbm(lon * 2.2f + 2.4f, lat * 2.1f, 4, seed) - 0.5f) * 0.34f
        val bandCoord = ((lat + 1f) * 0.5f + turb * 0.22f).coerceIn(0f, 1f)
        paletteInto(saturnPalette, bandCoord, out)
        val fine = fbm(lon * 3.4f, lat * 17f, 3, seed + 5) - 0.5f
        val k = 1f + fine * 0.12f
        out[0] *= k; out[1] *= k; out[2] *= k
        if (lat < -0.80f) {
            // Северный полюс Сатурна — холодный синевато-золотой вихрь.
            val kk = ((-lat - 0.80f) / 0.20f).coerceIn(0f, 1f) * 0.30f
            out[0] = lerp(out[0], 170f, kk)
            out[1] = lerp(out[1], 168f, kk)
            out[2] = lerp(out[2], 148f, kk)
        } else if (lat > 0.84f) {
            val kk = ((lat - 0.84f) / 0.16f).coerceIn(0f, 1f) * 0.22f
            out[0] = lerp(out[0], 170f, kk)
            out[1] = lerp(out[1], 154f, kk)
            out[2] = lerp(out[2], 128f, kk)
        }
    }

    private fun neptuneColor(lon: Float, lat: Float, seed: Int, out: FloatArray) {
        val turb = (fbm(lon * 2.0f + 0.8f, lat * 2.4f, 4, seed) - 0.5f) * 0.34f
        val bandCoord = ((lat + 1f) * 0.5f + turb * 0.20f).coerceIn(0f, 1f)
        paletteInto(neptunePalette, bandCoord, out)
        // Тёмное Большое пятно.
        val dx = (lon + 0.30f) / 0.25f
        val dy = (lat + 0.26f) / 0.12f
        val sd = dx * dx + dy * dy
        if (sd < 1f) {
            val k = (1f - sd).pow(0.6f) * 0.65f
            out[0] = lerp(out[0], 14f, k)
            out[1] = lerp(out[1], 34f, k)
            out[2] = lerp(out[2], 92f, k)
        }
        // Перистые метановые облака.
        val streak = fbm(lon * 1.5f + 0.6f, lat * 9.5f, 4, seed + 9)
        if (streak > 0.60f) {
            val k = smoothstep(0.60f, 0.72f, streak) * 0.52f
            out[0] = lerp(out[0], 220f, k)
            out[1] = lerp(out[1], 236f, k)
            out[2] = lerp(out[2], 255f, k)
        }
        val pole = (abs(lat) - 0.72f) / 0.28f
        if (pole > 0f) {
            val k = min(1f, pole) * 0.24f
            out[0] = lerp(out[0], 96f, k)
            out[1] = lerp(out[1], 150f, k)
            out[2] = lerp(out[2], 240f, k)
        }
    }

    private fun uranusColor(lon: Float, lat: Float, seed: Int, out: FloatArray) {
        val turb = (fbm(lon * 1.8f + 0.3f, lat * 2.2f, 4, seed) - 0.5f) * 0.18f
        val bandCoord = ((lat + 1f) * 0.5f + turb * 0.12f).coerceIn(0f, 1f)
        paletteInto(uranusPalette, bandCoord, out)
        val fine = fbm(lon * 2.8f, lat * 12f, 3, seed + 3) - 0.5f
        val k = 1f + fine * 0.07f
        out[0] *= k; out[1] *= k; out[2] *= k
        // Светлая полярная шапка.
        if (lat < -0.52f) {
            val kk = ((-lat - 0.52f) / 0.48f).coerceIn(0f, 1f) * 0.30f
            out[0] = lerp(out[0], 212f, kk)
            out[1] = lerp(out[1], 246f, kk)
            out[2] = lerp(out[2], 248f, kk)
        }
    }

    // ---- Земля ---------------------------------------------------------------

    private fun earthColor(lon: Float, lat: Float, out: FloatArray) {
        val cont = fbm(lon * 2.25f + 1.35f, lat * 2.1f, 5, 101) +
            0.34f * fbm(lon * 5.4f + 4.1f, lat * 5.0f, 4, 211) -
            0.10f * cos(lat * 2.2f)
        val iceEdge = 0.80f - 0.07f * fbm(lon * 3.0f, lat * 2.0f, 3, 401)
        val isIce = abs(lat) > iceEdge + (if (lat > 0f) 0.02f else 0f)
        if (isIce) {
            out[0] = 236f; out[1] = 243f; out[2] = 250f
        } else if (cont > 0.555f) {
            val moisture = fbm(lon * 4.0f + 2.2f, lat * 4.0f, 4, 307)
            val elevation = ((cont - 0.555f) / 0.25f).coerceIn(0f, 1f)
            // Зелень у побережий и в умеренных широтах, пески в глубине материков.
            val dry = smoothstep(0.50f, 0.72f, moisture) * 0.75f + elevation * 0.25f
            val r0 = lerp(52f, 168f, dry)
            val g0 = lerp(118f, 146f, dry)
            val b0 = lerp(66f, 96f, dry)
            val fine = 0.88f + 0.24f * fbm(lon * 12f, lat * 12f, 3, 613)
            val high = (elevation - 0.72f).coerceAtLeast(0f) * 2.2f
            out[0] = lerp(r0, 206f, high) * fine
            out[1] = lerp(g0, 196f, high) * fine
            out[2] = lerp(b0, 178f, high) * fine
        } else {
            // Океан: тёмная глубина и светлая отмель у берега.
            val coast = (0.555f - cont).coerceAtLeast(0f) / 0.22f
            val shallow = (1f - coast).coerceIn(0f, 1f).pow(1.6f)
            val r0 = lerp(14f, 42f, shallow)
            val g0 = lerp(48f, 112f, shallow)
            val b0 = lerp(96f, 164f, shallow)
            val waves = 0.94f + 0.12f * fbm(lon * 9f, lat * 9f, 3, 733)
            out[0] = r0 * waves
            out[1] = g0 * waves
            out[2] = b0 * waves
        }
        // Облачный слой с завихрениями.
        val cl = fbm(lon * 3.9f + 2.0f, lat * 6.4f, 4, 509) +
            0.12f * sin((lon * 5f + lat * 4f) * PI.toFloat())
        val ca = smoothstep(0.535f, 0.665f, cl) * 0.82f
        if (ca > 0.01f) {
            out[0] = lerp(out[0], 246f, ca)
            out[1] = lerp(out[1], 250f, ca)
            out[2] = lerp(out[2], 255f, ca)
        }
    }

    // ---- rocky planets --------------------------------------------------------

    private fun marsColor(lon: Float, lat: Float, seed: Int, out: FloatArray) {
        val albedo = fbm(lon * 1.8f + 2.0f, lat * 1.9f, 4, 17) +
            0.22f * fbm(lon * 4.2f, lat * 4.2f, 3, 29)
        val fine = fbm(lon * 9f, lat * 9f, 3, 43) - 0.5f
        // Ржавая база с перепадами высот.
        val hills = 0.5f + 0.5f * sin(lat * 7f + fine * 3f)
        out[0] = 190f + fine * 28f + hills * 14f
        out[1] = 98f + fine * 20f + hills * 10f
        out[2] = 64f + fine * 14f + hills * 6f
        // Тёмные базальтовые области.
        if (albedo < 0.45f) {
            val k = smoothstep(0.45f, 0.30f, albedo) * 0.62f
            out[0] = lerp(out[0], 92f, k)
            out[1] = lerp(out[1], 54f, k)
            out[2] = lerp(out[2], 42f, k)
        } else if (albedo > 0.68f) {
            val k = smoothstep(0.68f, 0.80f, albedo) * 0.32f
            out[0] = lerp(out[0], 222f, k)
            out[1] = lerp(out[1], 158f, k)
            out[2] = lerp(out[2], 118f, k)
        }
        // Полярные шапки.
        val capEdge = 0.84f - 0.05f * fbm(lon * 4f, lat * 3f, 3, 57)
        if (abs(lat) > capEdge) {
            val k = ((abs(lat) - capEdge) / 0.12f).coerceIn(0f, 1f) * 0.88f
            out[0] = lerp(out[0], 242f, k)
            out[1] = lerp(out[1], 232f, k)
            out[2] = lerp(out[2], 226f, k)
        }
    }

    private fun mercuryColor(lon: Float, lat: Float, seed: Int, craters: List<Crater>, out: FloatArray) {
        val mottle = fbm(lon * 2.2f + 0.5f, lat * 2.2f, 5, seed + 3)
        val fine = fbm(lon * 8f, lat * 8f, 3, seed + 9) - 0.5f
        val base = 72f + mottle * 78f + fine * 26f
        // Тёплый серо-коричневый оттенок реголита.
        out[0] = base + 6f
        out[1] = base + 2f
        out[2] = base - 4f

        for (c in craters) {
            val dx = (lon - c.lon) / c.rad
            val dy = (lat - c.lat) / (c.rad * 0.88f)
            val d2 = dx * dx + dy * dy
            if (d2 < 1.9f) {
                if (d2 < 1f) {
                    // Тёмное дно кратера.
                    val k = c.depth * (1f - d2 * 0.25f)
                    out[0] = lerp(out[0], out[0] * 0.50f, k)
                    out[1] = lerp(out[1], out[1] * 0.50f, k)
                    out[2] = lerp(out[2], out[2] * 0.50f, k)
                } else {
                    // Светлый вал по краю.
                    val rim = (1f - (d2 - 1f) / 0.9f).coerceIn(0f, 1f)
                    val k = rim * 0.34f
                    out[0] = lerp(out[0], 214f, k)
                    out[1] = lerp(out[1], 208f, k)
                    out[2] = lerp(out[2], 200f, k)
                }
            }
        }
        // Лучевые системы у крупных кратеров.
        val ray = fbm(lon * 14f, lat * 14f, 2, seed + 77)
        if (mottle > 0.58f && ray > 0.70f) {
            val k = smoothstep(0.70f, 0.82f, ray) * 0.20f
            out[0] = lerp(out[0], 206f, k)
            out[1] = lerp(out[1], 202f, k)
            out[2] = lerp(out[2], 196f, k)
        }
    }

    private fun plutoColor(lon: Float, lat: Float, seed: Int, out: FloatArray) {
        val mottle = fbm(lon * 2.3f + 1.0f, lat * 2.1f, 4, 21)
        val fine = fbm(lon * 7f, lat * 7f, 3, 31) - 0.5f
        out[0] = 118f + mottle * 64f + fine * 26f
        out[1] = 104f + mottle * 58f + fine * 24f
        out[2] = 94f + mottle * 52f + fine * 22f
        // Светлое «сердце» Томбо — две слитые области со светлой каймой.
        val h1 = ((lon + 0.08f) / 0.44f) * ((lon + 0.08f) / 0.44f) +
            ((lat - 0.10f) / 0.33f) * ((lat - 0.10f) / 0.33f)
        val h2 = ((lon - 0.20f) / 0.30f) * ((lon - 0.20f) / 0.30f) +
            ((lat - 0.10f) / 0.30f) * ((lat - 0.10f) / 0.30f)
        val heart = min(h1, h2) + (mottle - 0.5f) * 0.25f
        if (heart < 1.05f) {
            val k = (1.05f - heart).coerceIn(0f, 1f).pow(0.55f) * 0.70f
            out[0] = lerp(out[0], 232f, k)
            out[1] = lerp(out[1], 222f, k)
            out[2] = lerp(out[2], 210f, k)
        }
        // Тёмный экваториальный пояс.
        val belt = 1f - ((lat + 0.36f).abs() / 0.22f).coerceIn(0f, 1f)
        if (belt > 0f) {
            val k = belt * 0.26f
            out[0] = lerp(out[0], 74f, k)
            out[1] = lerp(out[1], 62f, k)
            out[2] = lerp(out[2], 56f, k)
        }
    }

    // ---- вспомогательное ------------------------------------------------------

    private fun paletteInto(colors: IntArray, t: Float, out: FloatArray) {
        val clamped = t.coerceIn(0f, 1f) * (colors.size - 1)
        val index = floor(clamped).toInt().coerceIn(0, colors.size - 2)
        val f = clamped - index
        val c0 = colors[index]
        val c1 = colors[index + 1]
        out[0] = lerp(((c0 shr 16) and 255).toFloat(), ((c1 shr 16) and 255).toFloat(), f)
        out[1] = lerp(((c0 shr 8) and 255).toFloat(), ((c1 shr 8) and 255).toFloat(), f)
        out[2] = lerp((c0 and 255).toFloat(), (c1 and 255).toFloat(), f)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (edge0 == edge1) return if (x < edge0) 0f else 1f
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun hash(ix: Int, iy: Int, seed: Int): Float {
        var h = ix * 374761393 + iy * 668265263 + seed * 1442695041
        h = (h xor (h ushr 13)) * 1274126177
        h = h xor (h ushr 16)
        return (h and 0x7fffffff) / 2147483647f
    }

    private fun valueNoise(x: Float, y: Float, seed: Int): Float {
        val ix = floor(x).toInt()
        val iy = floor(y).toInt()
        val fx = x - ix
        val fy = y - iy
        val sx = fx * fx * (3f - 2f * fx)
        val sy = fy * fy * (3f - 2f * fy)
        val a = hash(ix, iy, seed)
        val b = hash(ix + 1, iy, seed)
        val c = hash(ix, iy + 1, seed)
        val d = hash(ix + 1, iy + 1, seed)
        val top = a + (b - a) * sx
        val bottom = c + (d - c) * sx
        return top + (bottom - top) * sy
    }

    private fun fbm(x: Float, y: Float, octaves: Int, seed: Int): Float {
        var sum = 0f
        var amp = 0.5f
        var norm = 0f
        var fx = x
        var fy = y
        for (i in 0 until octaves) {
            sum += amp * valueNoise(fx, fy, seed + i * 1013)
            norm += amp
            amp *= 0.5f
            fx *= 2.03f
            fy *= 2.03f
        }
        return sum / norm
    }
}
