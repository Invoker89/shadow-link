package io.github.romanvht.byedpi.utility

import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Замер пропускной способности через локальный SOCKS-прокси (скачивание объекта с youtube). */
object VideoSpeedProbe {
    private const val URL_STR = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"

    data class StreamResult(
        val ok: Boolean,
        val bytes: Long,
        val durationMs: Long,
        val kbps: Long,
        val httpCode: Int = 0,
    )

    /**
     * Реальная Range-загрузка видеопотока с googlevideo через локальный SOCKS:
     * читаем до maxBytes, чтобы отличить рабочую стратегию от «сайты открываются,
     * а видео стоит». Замер ограничен общим окном [budgetMs] (а не только
     * таймаутом на один read), иначе медленная стратегия с буферизацией могла
     * тянуть 512 КБ десятки секунд. Порог успеха — хотя бы minOkBytes (32 КБ).
     */
    suspend fun measureStream(
        proxyIp: String,
        proxyPort: Int,
        url: String,
        maxBytes: Int = 512 * 1024,
        timeoutMs: Int = 6000,
        minOkBytes: Int = 32 * 1024,
        minOkKbps: Long = 0L,
        budgetMs: Long = 12_000L,
        userAgent: String = "com.google.android.youtube/19.09.37 (Linux; U; Android 11) gzip",
    ): StreamResult = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        var total = 0L
        val startedAt = System.nanoTime()
        val deadlineNs = startedAt + budgetMs.coerceAtLeast(1000L) * 1_000_000L
        try {
            val connection = URL(url).openConnection(
                Proxy(Proxy.Type.SOCKS, InetSocketAddress(proxyIp, proxyPort))
            ) as HttpURLConnection
            conn = connection
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Range", "bytes=0-${maxBytes - 1}")
            connection.setRequestProperty("Connection", "close")
            connection.setRequestProperty("User-Agent", userAgent)
            val code = connection.responseCode
            if (code !in 200..299) {
                return@withContext StreamResult(false, 0, elapsedMs(startedAt), 0, code)
            }
            val buf = ByteArray(16384)
            connection.inputStream.use { input ->
                while (total < maxBytes) {
                    if (System.nanoTime() >= deadlineNs) break
                    val want = minOf(buf.size.toLong(), maxBytes - total).toInt()
                    val n = input.read(buf, 0, want)
                    if (n < 0) break
                    total += n
                }
            }
            val ms = elapsedMs(startedAt)
            val kbps = if (ms > 0) total * 1000L / ms / 1024L else 0L
            val ok = total >= minOkBytes && (minOkKbps <= 0L || kbps >= minOkKbps)
            StreamResult(ok, total, ms, kbps, code)
        } catch (_: Exception) {
            val ms = elapsedMs(startedAt)
            val kbps = if (total > 0) total * 1000L / ms / 1024L else 0L
            StreamResult(false, total, ms, kbps, 0)
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun elapsedMs(startedAt: Long): Long =
        ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(1L)

    suspend fun measure(proxyIp: String, proxyPort: Int, timeoutMs: Int = 8000): Long = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val url = URL(URL_STR)
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(proxyIp, proxyPort))
            conn = url.openConnection(proxy) as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Connection", "close")
            val start = System.currentTimeMillis()
            val code = conn.responseCode
            if (code !in 200..299) return@withContext 0L
            var total = 0L
            val buf = ByteArray(16384)
            conn.inputStream.use { input ->
                while (total < 512 * 1024) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                }
            }
            val ms = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            if (total < 8192) return@withContext 0L
            total * 1000L / ms / 1024L
        } catch (_: Exception) {
            0L
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }
}
