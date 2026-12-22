package io.github.romanvht.byedpi.utility

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Получает временные прямые URL видеопотока YouTube (googlevideo) для проверки
 * реальной Range-загрузки в «Подборе».
 *
 * InnerTube player вызывается через тот же локальный SOCKS-прокси, что и
 * проверяемая стратегия, с полным набором клиентских заголовков
 * (X-YouTube-Client-Name/Version, Origin, клиентский User-Agent). Без этих
 * заголовков YouTube часто отвечает ошибкой, ссылки не выдаются, и «Подбор»
 * скатывается к замеру Яндекс-зеркала вместо реального googlevideo.
 *
 * Плюс запасной разбор HTML watch-страницы (ytInitialPlayerResponse и сырые
 * ссылки videoplayback). Возвращаем несколько кандидатов: если CDN отвечает
 * 403/410 на один, проверка возьмёт следующий.
 */
object YouTubeMediaProbe {
    private const val TAG = "YouTubeMediaProbe"
    private const val API_URL =
        "https://www.youtube.com/youtubei/v1/player?key=AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8&prettyPrint=false"
    private const val WATCH_URL_TEMPLATE = "https://www.youtube.com/watch?v=%s&hl=en"
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
    private val VIDEO_IDS = listOf(
        "aqz-KE-bpKQ",
        "dQw4w9WgXcQ",
        "jNQXAC9IVRw",
        "M7lc1UVf-VE",
        "ScMzIvxBSi4",
    )

    fun videoIdCount(): Int = VIDEO_IDS.size

    private data class Client(
        val name: String,
        val version: String,
        val clientId: String,
        val userAgent: String,
        val extra: Map<String, Any>,
    )

    // С 2026 YouTube требует GVS PO Token для большинства клиентов
    // (WEB/ANDROID/IOS/старый TVHTML5 отдают ссылки, но GGC отвечает 403).
    // yt-dlp сейчас использует по умолчанию tv_samsung и visionos: у них нет
    // обязательного PO Token, а visionos вообще не требует JS-плеера.
    // Поэтому сначала пробуем VISIONOS (101), затем Samsung TVHTML5 (7) и
    // IOS_PRODUCER (92); ANDROID_VR оставляем запасным.
    private val CLIENTS = listOf(
        Client(
            name = "VISIONOS",
            version = "1.02",
            clientId = "101",
            userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
            extra = mapOf(
                "deviceMake" to "Apple",
                "deviceModel" to "RealityDevice17,1",
                "osName" to "visionOS",
                "osVersion" to "26.5.23O471",
            ),
        ),
        Client(
            name = "TVHTML5",
            version = "5.20260707",
            clientId = "7",
            userAgent = "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1",
            extra = mapOf(
                "deviceMake" to "Samsung",
                "deviceModel" to "UKS9800",
                "osName" to "Tizen",
                "osVersion" to "2.4.0",
            ),
        ),
        Client(
            name = "IOS_PRODUCER",
            version = "0.147.945",
            clientId = "92",
            userAgent = "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            extra = mapOf(
                "deviceMake" to "Apple",
                "deviceModel" to "iPhone16,2",
                "osName" to "iPhone",
                "osVersion" to "18.3.2.22D82",
            ),
        ),
        Client(
            name = "ANDROID_VR",
            version = "1.60.19",
            clientId = "28",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12; en_US; Quest 3 Build/SQ3A.220605.009.A1) gzip",
            extra = mapOf(
                "androidSdkVersion" to 32,
                "deviceMake" to "Oculus",
                "deviceModel" to "Quest 3",
                "osName" to "Android",
                "osVersion" to "12",
            ),
        ),
    )

    data class Candidate(val url: String, val userAgent: String)

    data class ResolveResult(val urls: List<Candidate>, val detail: String)

    private data class PlayerResult(val urls: List<Candidate>, val status: String)

    suspend fun resolveStreamUrls(
        proxyHost: String,
        proxyPort: Int,
        timeoutMs: Int = 3500,
        videoIdIndex: Int = 0,
    ): ResolveResult = withContext(Dispatchers.IO) {
        val urls = LinkedHashSet<Candidate>()
        val details = ArrayList<String>()
        val chosenIndex = ((videoIdIndex % VIDEO_IDS.size) + VIDEO_IDS.size) % VIDEO_IDS.size
        val videoId = VIDEO_IDS[chosenIndex]
        // Опрашиваем клиентов параллельно: TVHTML5 может не ответить за
        // таймаут, но ANDROID_VR/IOS/ANDROID/WEB успевают вернуть ссылки.
        // Раньше первый же SocketTimeoutException останавливал перебор, и
        // видео-проверка целиком срывалась.
        val results = coroutineScope {
            CLIENTS.map { client ->
                async {
                    runCatching {
                        resolveViaPlayer(proxyHost, proxyPort, client, videoId, timeoutMs)
                    }.getOrElse { PlayerResult(emptyList(), "net:${it.javaClass.simpleName}") }
                }
            }.awaitAll()
        }
        var networkFailures = 0
        results.forEachIndexed { index, result ->
            val client = CLIENTS[index]
            details.add("${client.name}@${client.version}:${result.status}")
            urls.addAll(result.urls)
            if (result.status.startsWith("net:")) networkFailures++
        }
        val allNetworkFailed = networkFailures == CLIENTS.size
        if (urls.isEmpty() && !allNetworkFailed) {
            val watch = runCatching {
                resolveFromWatchPage(proxyHost, proxyPort, videoId, timeoutMs)
            }.getOrNull() ?: emptyList()
            details.add("watch:${if (watch.isEmpty()) "none" else "ok(${watch.size})"}")
            urls.addAll(watch)
        }
        val secondVideoId = VIDEO_IDS.firstOrNull { it != videoId }
        if (urls.isEmpty() && !allNetworkFailed && secondVideoId != null) {
            // Второй ролик — на случай, если первый недоступен в регионе/аккаунте.
            // Пробуем клиента, который ответил не сетевой ошибкой, иначе первого.
            val client = CLIENTS[results.indexOfFirst { !it.status.startsWith("net:") }
                .takeIf { it >= 0 } ?: 0]
            val result = runCatching {
                resolveViaPlayer(proxyHost, proxyPort, client, secondVideoId, timeoutMs)
            }.getOrElse { PlayerResult(emptyList(), "net:${it.javaClass.simpleName}") }
            details.add("v2-${client.name}:${result.status}")
            urls.addAll(result.urls)
        }
        ResolveResult(urls.toList(), details.joinToString("; ").take(420))
    }

    private fun resolveViaPlayer(
        proxyHost: String,
        proxyPort: Int,
        client: Client,
        videoId: String,
        timeoutMs: Int,
    ): PlayerResult {
        var conn: HttpURLConnection? = null
        try {
            val clientJson = JSONObject()
                .put("clientName", client.name)
                .put("clientVersion", client.version)
                .put("hl", "en")
                .put("gl", "US")
                .put("userAgent", client.userAgent)
            client.extra.forEach { (key, value) -> clientJson.put(key, value) }
            val payload = JSONObject()
                .put("context", JSONObject().put("client", clientJson))
                .put("videoId", videoId)
                .put("contentCheckOk", true)
                .put("racyCheckOk", true)
                .toString()
                .toByteArray(Charsets.UTF_8)

            val connection = URL(API_URL).openConnection(
                Proxy(Proxy.Type.SOCKS, InetSocketAddress(proxyHost, proxyPort))
            ) as HttpURLConnection
            conn = connection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", client.userAgent)
            connection.setRequestProperty("X-YouTube-Client-Name", client.clientId)
            connection.setRequestProperty("X-YouTube-Client-Version", client.version)
            connection.setRequestProperty("Origin", "https://www.youtube.com")
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.d(TAG, "player ${client.name}@${client.version}: HTTP $code")
                return PlayerResult(emptyList(), "HTTP$code")
            }
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            return extractPlayerResult(body, client.userAgent)
        } catch (e: Exception) {
            Log.d(TAG, "player ${client.name}@${client.version}: ${e.javaClass.simpleName}")
            return PlayerResult(emptyList(), "net:${e.javaClass.simpleName}")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun extractPlayerResult(jsonText: String, userAgent: String): PlayerResult {
        val root = runCatching { JSONObject(jsonText) }.getOrNull()
            ?: return PlayerResult(emptyList(), "bad_json")
        return extractPlayerResult(root, userAgent)
    }

    private fun extractPlayerResult(root: JSONObject, userAgent: String): PlayerResult {
        val playability = root.optJSONObject("playabilityStatus")
        val status = playability?.optString("status").orEmpty()
        if (status.isNotEmpty() && status != "OK") {
            Log.d(TAG, "player status: $status ${playability?.optString("reason").orEmpty()}")
            return PlayerResult(emptyList(), "status=$status")
        }
        val streaming = root.optJSONObject("streamingData")
            ?: return PlayerResult(emptyList(), "no_streamingData")
        val result = LinkedHashSet<Candidate>()
        pickVideoUrls(streaming.optJSONArray("formats"), 8, userAgent).forEach(result::add)
        pickVideoUrls(streaming.optJSONArray("adaptiveFormats"), 8, userAgent).forEach(result::add)
        return PlayerResult(result.toList(), if (result.isEmpty()) "no_urls" else "ok(${result.size})")
    }

    /**
     * Возвращает video/mp4-ссылки. Для каждой отдаём два варианта: исходный
     * URL (Range передаётся HTTP-заголовком) и URL с query `range=0-...` —
     * разные CDN/клиенты по-разному относятся к параметру, и при 403/404
     * проба проверит следующий вариант, а не отбросит всю стратегию.
     */
    private fun pickVideoUrls(array: JSONArray?, limit: Int, userAgent: String): List<Candidate> {
        if (array == null || array.length() == 0) return emptyList()
        val result = ArrayList<Candidate>()
        var found = 0
        var i = 0
        while (i < array.length() && found < limit) {
            val fmt = array.optJSONObject(i)
            i++
            if (fmt == null) continue
            val mime = fmt.optString("mimeType")
            // Разные форматы/качества YouTube нередко отдаются с разных GGC-хостов
            // (часть хостов может не работать у провайдера). Раньше брали только
            // первые 2 mp4-формата — почти всегда один и тот же мёртвый хост.
            if (!mime.startsWith("video/")) continue
            val url = fmt.optString("url").trim()
            if (url.isBlank() || !url.startsWith("http")) continue
            found++
            val withRange = if (url.contains("range=")) url else "$url&range=0-524287"
            val raw = Candidate(url, userAgent)
            if (raw !in result) result.add(raw)
            if (withRange != url) {
                val ranged = Candidate(withRange, userAgent)
                if (ranged !in result) result.add(ranged)
            }
        }
        return result
    }

    /** Запасной путь: страница watch (ytInitialPlayerResponse или сырые ссылки). */
    private fun resolveFromWatchPage(
        proxyHost: String,
        proxyPort: Int,
        videoId: String,
        timeoutMs: Int,
    ): List<Candidate> {
        var conn: HttpURLConnection? = null
        try {
            val connection = URL(String.format(WATCH_URL_TEMPLATE, videoId)).openConnection(
                Proxy(Proxy.Type.SOCKS, InetSocketAddress(proxyHost, proxyPort))
            ) as HttpURLConnection
            conn = connection
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.setRequestProperty("User-Agent", BROWSER_UA)
            connection.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            connection.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            if (connection.responseCode !in 200..299) return emptyList()
            val html = connection.inputStream.bufferedReader().use { it.readText() }
            val result = ArrayList<Candidate>()
            extractInitialPlayerJson(html)?.let { json ->
                val root = runCatching { JSONObject(json) }.getOrNull()
                if (root != null) {
                    result.addAll(extractPlayerResult(root, BROWSER_UA).urls)
                }
            }
            val match = Regex("""https:(?:\\?/){2}[^"\\]+googlevideo\.com(?:[^"\\]|\\.)+videoplayback(?:[^"\\]|\\.)*""").find(html)
            if (match != null) {
                val url = match.value
                    .replace("\\u0026", "&")
                    .replace("\\u003d", "=")
                    .replace("\\/", "/")
                val raw = Candidate(url, BROWSER_UA)
                if (raw !in result) result.add(raw)
                if (!url.contains("range=")) {
                    val ranged = Candidate("$url&range=0-524287", BROWSER_UA)
                    if (ranged !in result) result.add(ranged)
                }
            }
            return result.take(8)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** Вырезает объект после `ytInitialPlayerResponse` с учётом вложенности и строк. */
    private fun extractInitialPlayerJson(html: String): String? {
        val marker = "ytInitialPlayerResponse"
        var from = 0
        while (true) {
            val idx = html.indexOf(marker, from)
            if (idx < 0) return null
            from = idx + marker.length
            val start = html.indexOf('{', from)
            if (start < 0) return null
            val end = findJsonObjectEnd(html, start)
            if (end > start) {
                val candidate = html.substring(start, end + 1)
                if (candidate.contains("\"streamingData\"")) return candidate
            }
        }
    }

    private fun findJsonObjectEnd(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }
}
