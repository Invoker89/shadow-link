package io.github.romanvht.byedpi.utility

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import kotlin.coroutines.coroutineContext

class SiteCheckUtils(
    private val proxyIp: String,
    private val proxyPort: Int
) {

    private data class SiteOutcome(
        val successCount: Int,
        val avgTimeMs: Long,
        val avgTtfbMs: Long,
    )

    suspend fun checkSitesAsync(
        sites: List<String>,
        requestsCount: Int,
        requestTimeout: Long,
        concurrentRequests: Int = 20,
        fullLog: Boolean,
        onSiteChecked: (suspend (String, Int, Int, Long, Long) -> Unit)? = null
    ): List<Pair<String, Int>> {
        val semaphore = Semaphore(concurrentRequests)
        return withContext(Dispatchers.IO) {
            sites.map { site ->
                async {
                    semaphore.withPermit {
                        val outcome = checkSiteAccess(site, requestsCount, requestTimeout)
                        coroutineContext.ensureActive()
                        if (fullLog) {
                            onSiteChecked?.invoke(
                                site,
                                outcome.successCount,
                                requestsCount,
                                outcome.avgTimeMs,
                                outcome.avgTtfbMs,
                            )
                        }
                        site to outcome.successCount
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun checkSiteAccess(
        site: String,
        requestsCount: Int,
        timeout: Long
    ): SiteOutcome = withContext(Dispatchers.IO) {
        var responseCount = 0
        var totalTimeMs = 0L
        var totalTtfbMs = 0L

        val formattedUrl = if (site.startsWith("http://") || site.startsWith("https://")) site
        else "https://$site"

        val url = try {
            URL(formattedUrl)
        } catch (_: Exception) {
            Log.e("SiteChecker", "Invalid URL: $formattedUrl")
            return@withContext SiteOutcome(0, 0L, 0L)
        }

        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(proxyIp, proxyPort))

        repeat(requestsCount) { attempt ->
            coroutineContext.ensureActive()
            Log.i("SiteChecker", "Attempt ${attempt + 1}/$requestsCount for $site")

            var connection: HttpURLConnection? = null
            try {
                connection = url.openConnection(proxy) as HttpURLConnection
                connection.connectTimeout = (timeout * 1000).toInt()
                connection.readTimeout = (timeout * 1000).toInt()
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("Connection", "close")

                val startedAtNs = System.nanoTime()
                val responseCode = connection.responseCode
                val headersAtNs = System.nanoTime()
                val declaredLength = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                    connection.contentLengthLong
                } else {
                    connection.contentLength.toLong()
                }

                var actualLength = 0L
                var firstByteMs = -1L
                try {
                    val inputStream = if (responseCode in 200..299) connection.inputStream else connection.errorStream
                    if (inputStream != null) {
                        val buffer = ByteArray(8192)
                        var bytesRead: Int

                        val limit = if (declaredLength > 0) declaredLength else 1024L * 1024

                        while (actualLength < limit) {
                            coroutineContext.ensureActive()
                            val remaining = limit - actualLength
                            val toRead = if (remaining > buffer.size) buffer.size else remaining.toInt()
                            bytesRead = inputStream.read(buffer, 0, toRead)
                            if (bytesRead == -1) break
                            if (firstByteMs < 0) {
                                firstByteMs = (System.nanoTime() - startedAtNs) / 1_000_000L
                            }
                            actualLength += bytesRead
                        }
                    }
                } catch (_: IOException) {
                    // Stream reading failed
                }

                // Критерий зачёта: успешный HTTP-статус (2xx) и полный ответ
                // в пределах Content-Length. Раньше 403/451-заглушки DPI с
                // полным телом ошибки тоже считались успехом стратегии.
                if (responseCode in 200..299 && (declaredLength <= 0L || actualLength >= declaredLength)) {
                    Log.i("SiteChecker", "Response for $site: $responseCode, Declared: $declaredLength, Actual: $actualLength")
                    val totalMs = (System.nanoTime() - startedAtNs) / 1_000_000L
                    val ttfbMs = if (firstByteMs >= 0) {
                        firstByteMs
                    } else {
                        (headersAtNs - startedAtNs) / 1_000_000L
                    }
                    responseCount++
                    totalTimeMs += totalMs
                    totalTtfbMs += ttfbMs
                } else {
                    Log.w("SiteChecker", "Block detected for $site: HTTP $responseCode, Declared: $declaredLength, Actual: $actualLength")
                }

            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SiteChecker", "Error accessing $site: ${e.message}")
            } finally {
                connection?.disconnect()
            }
        }

        val avgTimeMs = if (responseCount > 0) totalTimeMs / responseCount else 0L
        val avgTtfbMs = if (responseCount > 0) totalTtfbMs / responseCount else 0L
        SiteOutcome(responseCount, avgTimeMs, avgTtfbMs)
    }
}
