package io.github.romanvht.byedpi.utility

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/**
 * Динамическое определение текущего GGC-узла через
 * redirector.googlevideo.com/report_mapping?di=no (идея из DreddZapretTV, MIT).
 *
 * Возвращает хост вида rr1---sn-xxxx.googlevideo.com, который реально
 * обслуживает этот клиент/сеть сейчас. Его можно добавить в список сайтов
 * «Подбора», чтобы проверять стратегии на актуальном GGC-хосте, а не только
 * на статическом списке rr*-хостов.
 */
object GgcNodeProbe {
    private const val TAG = "GgcNodeProbe"
    private const val REDIRECTOR_HOST = "redirector.googlevideo.com"
    private const val REPORT_URL = "https://$REDIRECTOR_HOST/report_mapping?di=no"

    suspend fun discover(
        socksHost: String,
        socksPort: Int,
        timeoutMs: Int = 3000,
    ): String? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val connection = URL(REPORT_URL).openConnection(
                Proxy(Proxy.Type.SOCKS, InetSocketAddress(socksHost, socksPort))
            ) as HttpURLConnection
            conn = connection
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "Mozilla/5.0")
            connection.setRequestProperty("Connection", "close")
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.d(TAG, "report_mapping HTTP $code")
                return@withContext null
            }
            val body = connection.inputStream.bufferedReader().use { it.readText() }.take(16384)
            val sn = Regex("""=>\s*(sn-[a-z0-9-]+)""").find(body)?.groupValues?.getOrNull(1)
                ?: Regex("""\b(sn-[a-z0-9]+(?:-[a-z0-9]+)*)""").find(body)?.groupValues?.getOrNull(1)
            if (sn.isNullOrBlank()) {
                Log.d(TAG, "report_mapping: no sn-* in response")
                return@withContext null
            }
            val host = "rr1---$sn.googlevideo.com".lowercase()
            Log.d(TAG, "discovered GGC host: $host")
            host
        } catch (e: Exception) {
            Log.d(TAG, "discover failed: ${e.javaClass.simpleName}")
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
