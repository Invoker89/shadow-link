package io.github.romanvht.byedpi.utility

import android.content.Context
import android.content.SharedPreferences
import io.github.romanvht.byedpi.R
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * Общий DoH-резолвер (JSON API): dns.google -> Cloudflare -> AdGuard,
 * с кэшем ответов по TTL и prewarm. Основа для встроенного DoH-сервера и диагностики.
 */
object DohResolver {
    data class Entry(val ips: List<String>, val expiresAtMs: Long)

    /** Результат замера одного DoH-провайдера по реальному GGC-хосту. */
    data class ProviderScore(
        val id: String,
        val handshakeMs: Long,
        val dohMs: Long,
        val host: String,
        val ip: String,
    )

    /** Провайдер, чей DoH-запрос реально ответил (даже если TCP+TLS до GGC не прошёл). */
    data class ProviderDoh(
        val id: String,
        val dohMs: Long,
        val host: String,
    )

    data class GgcProbeReport(
        val selected: ProviderScore?,
        val results: List<ProviderScore>,
        val dohResponded: List<ProviderDoh> = emptyList(),
    )

    data class AutoProviderSnapshot(
        val providerId: String,
        val handshakeMs: Long,
        val dohMs: Long,
        val host: String,
        val ip: String,
        val measuredAtMs: Long,
        val networkType: String,
    )

    private val ENDPOINTS = listOf(
        "https://dns.google/resolve?name=%s&type=%s",
        "https://cloudflare-dns.com/dns-query?name=%s&type=%s",
        "https://dns.adguard-dns.com/resolve?name=%s&type=%s",
    )
    private val cache = ConcurrentHashMap<String, Entry>()
    private const val MIN_TTL_SEC = 60
    private const val MAX_TTL_SEC = 600
    private const val DEFAULT_TTL_SEC = 120

    fun providerCount(): Int = ENDPOINTS.size

    /** Возвращает список IP (A/AAAA) или null, если все DoH-эндпоинты недоступны. */
    fun resolve(host: String, type: String = "A", timeoutMs: Int = 2500): List<String>? {
        val wantedType = if (type.equals("AAAA", ignoreCase = true)) 28 else 1
        val key = "${type.uppercase()}:${host.lowercase()}"
        val now = System.currentTimeMillis()
        cache[key]?.let { if (it.expiresAtMs > now) return it.ips }

        for (tpl in ENDPOINTS) {
            try {
                val url = URL(String.format(tpl, host, type))
                val conn = url.openConnection() as HttpsURLConnection
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.setRequestProperty("Accept", "application/dns-json")
                if (conn.responseCode == 200) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(body)
                    val answers = json.optJSONArray("Answer")
                    val ips = ArrayList<String>()
                    if (answers != null) {
                        for (i in 0 until answers.length()) {
                            val o = answers.getJSONObject(i)
                            if (o.optInt("type") == wantedType) {
                                val data = o.optString("data")
                                if (data.isNotBlank()) ips.add(data)
                            }
                        }
                    }
                    val distinct = ips.distinct()
                    val ttl = json.optInt("TTL", DEFAULT_TTL_SEC).let {
                        if (it <= 0) DEFAULT_TTL_SEC else it.coerceIn(MIN_TTL_SEC, MAX_TTL_SEC)
                    }
                    cache[key] = Entry(distinct, now + ttl * 1000L)
                    return distinct
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    /**
     * Резолв A-записи через Google DoH, идущий через проверяемый SOCKS-прокси.
     * Нужен «Подбору»: в proxy-режиме системный DNS отдаёт для googlevideo
     * заблокированные адреса 64.233.x, а VPN использует именно Google DoH.
     */
    fun resolveViaGoogleProxy(
        host: String,
        proxyHost: String,
        proxyPort: Int,
        timeoutMs: Int = 1400,
    ): List<String>? {
        val key = "A:${host.lowercase()}"
        val now = System.currentTimeMillis()
        cache[key]?.let { if (it.expiresAtMs > now) return it.ips }
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(proxyHost, proxyPort))
        try {
            val url = URL(String.format(ENDPOINTS.first(), host, "A"))
            val conn = url.openConnection(proxy) as HttpsURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("Accept", "application/dns-json")
            try {
                if (conn.responseCode != 200) return null
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val answers = json.optJSONArray("Answer") ?: return emptyList()
                val ips = ArrayList<String>()
                for (i in 0 until answers.length()) {
                    val o = answers.getJSONObject(i)
                    if (o.optInt("type") == 1) {
                        val data = o.optString("data")
                        if (data.isNotBlank()) ips.add(data)
                    }
                }
                val distinct = ips.distinct()
                val ttl = json.optInt("TTL", DEFAULT_TTL_SEC).let {
                    if (it <= 0) DEFAULT_TTL_SEC else it.coerceIn(MIN_TTL_SEC, MAX_TTL_SEC)
                }
                cache[key] = Entry(distinct, now + ttl * 1000L)
                return distinct
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            return null
        }
    }

    /** Прогрев кэша для списка хостов (A и AAAA) — вызывать в фоне. */
    fun prewarm(hosts: List<String>) {
        for (host in hosts) {
            resolve(host, "A")
        }
    }

    fun clearCache() {
        cache.clear()
    }

    /** Замер HTTPS-доступности DoH-эндпоинтов, возвращает id быстрейшего (cloudflare/google/quad9/adguard). */
    // ---------------------------------------------------------------------
    // Автовыбор DoH-провайдера по реальной задержке до GGC (YouTube CDN).
    //
    // Разные резолверы возвращают разные пулы rr*.googlevideo.com (GGC),
    // поэтому выбираем провайдера по времени TCP+TLS-рукопожатия с реальным
    // SNI rr-хоста до полученного от этого провайдера IP. За один замер
    // каждому провайдеру предлагается один и тот же случайный набор из трёх
    // реальных rr-хостов YouTube, чтобы не зависеть от пары зашитых имён.
    // ---------------------------------------------------------------------

    /** Проверенные rr-хосты: всегда идут первыми, чтобы замер не зависел от случайного имени. */
    private val GGC_VERIFIED_HOSTS = listOf(
        "rr1---sn-4axm-n8vs.googlevideo.com",
        "rr1---sn-gvnuxaxjvh-o8ge.googlevideo.com",
        "rr4---sn-q4flrnsl.googlevideo.com",
    )

    /** Дополнительные реальные rr-хосты YouTube — запасной список для замера. */
    private val GGC_EXTRA_HOSTS = listOf(
        "rr1---sn-8vq54vuxaxjvh-5ual.googlevideo.com",
        "rr2---sn-npoe7ne6.googlevideo.com",
        "rr3---sn-o097znzd.googlevideo.com",
        "rr1---sn-gx5auxaxjvh-5go6.googlevideo.com",
        "rr2---sn-4g5e6nez.googlevideo.com",
        "rr5---sn-c0q7lnsl.googlevideo.com",
        "rr1---sn-hp57kn6e.googlevideo.com",
        "rr2---sn-gvnuxaxjvh-o8ge.googlevideo.com",
        "rr3---sn-4axm-n8vs.googlevideo.com",
    )

    private val GGC_PROVIDERS = listOf(
        "cloudflare" to "https://cloudflare-dns.com/dns-query?name=%s&type=A",
        "google" to "https://dns.google/resolve?name=%s&type=A",
        "quad9" to "https://dns.quad9.net/dns-query?name=%s&type=A",
        "adguard" to "https://dns.adguard-dns.com/resolve?name=%s&type=A",
    )

    private val PROVIDER_IDS = setOf("cloudflare", "google", "quad9", "adguard")

    fun providerDisplayName(id: String): String = when (id.lowercase(Locale.US)) {
        "cloudflare" -> "Cloudflare"
        "google" -> "Google"
        "quad9" -> "Quad9"
        "adguard" -> "AdGuard"
        else -> id
    }

    private fun queryProviderJson(template: String, host: String, timeoutMs: Int): Pair<List<String>, Long>? {
        val startedAt = System.nanoTime()
        return try {
            val url = URL(String.format(template, host))
            val conn = url.openConnection() as HttpsURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("Accept", "application/dns-json")
            if (conn.responseCode != 200) {
                conn.disconnect()
                return null
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val ms = (System.nanoTime() - startedAt) / 1_000_000L
            val json = JSONObject(body)
            val answers = json.optJSONArray("Answer") ?: return emptyList<String>() to ms
            val ips = ArrayList<String>()
            for (i in 0 until answers.length()) {
                val o = answers.getJSONObject(i)
                if (o.optInt("type") == 1) {
                    val data = o.optString("data").trim()
                    if (data.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))) ips.add(data)
                }
            }
            ips.distinct() to ms
        } catch (_: Exception) {
            null
        }
    }

    private fun measureGgcHandshakeMs(host: String, ip: String, timeoutMs: Int): Long? {
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        return try {
            val rawSocket = Socket()
            raw = rawSocket
            rawSocket.tcpNoDelay = true
            val startedAt = System.nanoTime()
            rawSocket.connect(InetSocketAddress(ip, 443), timeoutMs)
            val sslSocket = SSLContext.getInstance("TLS").apply { init(null, null, null) }
                .socketFactory.createSocket(rawSocket, host, 443, true) as SSLSocket
            ssl = sslSocket
            sslSocket.soTimeout = timeoutMs
            val params = sslSocket.sslParameters
            params.serverNames = listOf(SNIHostName(host))
            sslSocket.sslParameters = params
            sslSocket.startHandshake()
            (System.nanoTime() - startedAt) / 1_000_000L
        } catch (_: Exception) {
            null
        } finally {
            runCatching { ssl?.close() }
            runCatching { raw?.close() }
        }
    }

    private fun probeProviderGgc(
        id: String,
        template: String,
        hosts: List<String>,
        onDohOk: (dohMs: Long, host: String) -> Unit,
    ): ProviderScore? {
        for (host in hosts) {
            val resolved = queryProviderJson(template, host, 1600) ?: continue
            val ips = resolved.first
            if (ips.isEmpty()) continue
            val dohMs = resolved.second
            onDohOk(dohMs, host)
            var bestIp: String? = null
            var bestMs = Long.MAX_VALUE
            for (ip in ips.take(2)) {
                val ms = measureGgcHandshakeMs(host, ip, 1200) ?: continue
                if (ms < bestMs) {
                    bestMs = ms
                    bestIp = ip
                }
            }
            if (bestIp != null) {
                return ProviderScore(id, bestMs, dohMs, host, bestIp)
            }
        }
        return null
    }

    /**
     * Замеряет всех провайдеров на одном и том же наборе реальных rr-хостов
     * и возвращает полный отчёт (для настроек и диагностики).
     */
    fun measureGgcProviders(): GgcProbeReport {
        val hosts = GGC_VERIFIED_HOSTS.shuffled() + GGC_EXTRA_HOSTS.shuffled().take(1)
        val dohResponded = ConcurrentHashMap<String, ProviderDoh>()
        val pool = Executors.newFixedThreadPool(GGC_PROVIDERS.size) { r ->
            Thread(r, "ShadowLink-GgcProbe").apply { isDaemon = true }
        }
        return try {
            val tasks = GGC_PROVIDERS.map { (id, tpl) ->
                Callable {
                    probeProviderGgc(id, tpl, hosts) { dohMs, host ->
                        dohResponded.putIfAbsent(id, ProviderDoh(id, dohMs, host))
                    }
                }
            }
            // 8с: при заблокированном GGC каждый хост может «съесть» пару таймаутов,
            // а 5.2с не хватало даже на второй хост и давало ложное «никто не ответил».
            val futures = pool.invokeAll(tasks, 8000, TimeUnit.MILLISECONDS)
            val results = futures.mapNotNull { future ->
                runCatching { if (future.isDone && !future.isCancelled) future.get() else null }.getOrNull()
            }.sortedWith(compareBy<ProviderScore> { it.handshakeMs }.thenBy { it.dohMs })
            val responded = dohResponded.values.sortedBy { it.dohMs }
            GgcProbeReport(results.firstOrNull(), results, responded)
        } catch (_: Exception) {
            GgcProbeReport(null, emptyList(), emptyList())
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * Возвращает id провайдера с минимальной задержкой TCP+TLS до GGC (rr*.googlevideo.com)
     * или null, если ни один провайдер не дал пригодного ответа.
     */
    fun pickFastestGgcProvider(): String? = measureGgcProviders().selected?.id

    /** Простой замер HTTPS-ответа example.com — запасной путь, если GGC недоступен. */
    fun pickFastestBasicProvider(): String {
        val providers = listOf(
            "cloudflare" to "https://cloudflare-dns.com/dns-query?name=example.com&type=A",
            "google" to "https://dns.google/resolve?name=example.com&type=A",
            "quad9" to "https://dns.quad9.net/dns-query?name=example.com&type=A",
            "adguard" to "https://dns.adguard-dns.com/resolve?name=example.com&type=A",
        )
        var bestId: String? = null
        var bestMs = Long.MAX_VALUE
        for ((id, url) in providers) {
            try {
                val conn = URL(url).openConnection() as HttpsURLConnection
                conn.connectTimeout = 2500
                conn.readTimeout = 2500
                conn.setRequestProperty("Accept", "application/dns-json")
                val t0 = System.currentTimeMillis()
                val code = conn.responseCode
                val ms = System.currentTimeMillis() - t0
                conn.disconnect()
                if (code == 200 && ms < bestMs) {
                    bestMs = ms
                    bestId = id
                }
            } catch (_: Exception) {
            }
        }
        return bestId ?: "cloudflare"
    }

    /**
     * Когда прямой TLS-замер до GGC заблокирован (типично для мобильного TSPU),
     * Google DoH надёжнее отдаёт локальные GGC-адреса для googlevideo, чем
     * Cloudflare. Если Google через прокси недоступен, LocalDohServer сам
     * переключится на встроенные fallback-провайдеры.
     */
    fun pickGgcFallbackProvider(report: GgcProbeReport? = null): String {
        val responded = report?.dohResponded.orEmpty()
        // Google предпочтителен для GGC-адресов, но только если его DoH реально ответил;
        // иначе берём быстрейший ответивший DoH, чтобы не выбрать заблокированный провайдер.
        if (responded.any { it.id == "google" }) return "google"
        return responded.firstOrNull()?.id ?: "google"
    }

    fun pickFastestProvider(): String =
        measureGgcProviders().selected?.id ?: pickFastestBasicProvider()

    // ---------------------------------------------------------------------
    // Сохранение и отображение последнего автовыбора (общие ключи для
    // NativeSession, настроек и диагностики).
    // ---------------------------------------------------------------------

    fun saveAutoSnapshot(
        prefs: SharedPreferences,
        score: ProviderScore,
        networkType: String,
        measuredAtMs: Long,
    ) {
        prefs.edit()
            .putString("doh_ggc_provider", score.id)
            .putLong("doh_ggc_provider_at", measuredAtMs)
            .putString("doh_ggc_provider_net", networkType)
            .putLong("doh_ggc_provider_ms", score.handshakeMs)
            .putLong("doh_ggc_provider_doh_ms", score.dohMs)
            .putString("doh_ggc_provider_host", score.host)
            .putString("doh_ggc_provider_ip", score.ip)
            .apply()
    }

    fun saveAutoFallback(
        prefs: SharedPreferences,
        providerId: String,
        networkType: String,
        measuredAtMs: Long,
    ) {
        prefs.edit()
            .putString("doh_ggc_provider", providerId)
            .putLong("doh_ggc_provider_at", measuredAtMs)
            .putString("doh_ggc_provider_net", networkType)
            .putLong("doh_ggc_provider_ms", -1L)
            .putLong("doh_ggc_provider_doh_ms", -1L)
            .remove("doh_ggc_provider_host")
            .remove("doh_ggc_provider_ip")
            .apply()
    }

    fun readAutoSnapshot(prefs: SharedPreferences): AutoProviderSnapshot? {
        val id = prefs.getString("doh_ggc_provider", null)?.trim()?.lowercase(Locale.US)
            ?.takeIf { it in PROVIDER_IDS } ?: return null
        val at = prefs.getLong("doh_ggc_provider_at", 0L)
        if (at <= 0L) return null
        return AutoProviderSnapshot(
            providerId = id,
            handshakeMs = prefs.getLong("doh_ggc_provider_ms", -1L),
            dohMs = prefs.getLong("doh_ggc_provider_doh_ms", -1L),
            host = prefs.getString("doh_ggc_provider_host", "").orEmpty(),
            ip = prefs.getString("doh_ggc_provider_ip", "").orEmpty(),
            measuredAtMs = at,
            networkType = prefs.getString("doh_ggc_provider_net", "").orEmpty(),
        )
    }

    fun isAutoSnapshotFresh(
        snapshot: AutoProviderSnapshot?,
        networkType: String,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = 12L * 3600_000L,
    ): Boolean {
        if (snapshot == null) return false
        // Fallback-снимок без замера GGC (ms < 0) не держим 12 часов:
        // иначе Cloudflare, выбранный при недоступном замере, залипает надолго.
        if (snapshot.handshakeMs < 0L && snapshot.providerId != "google") return false
        return snapshot.networkType == networkType &&
            nowMs >= snapshot.measuredAtMs &&
            nowMs - snapshot.measuredAtMs < maxAgeMs
    }

    private fun networkLabel(context: Context, networkType: String): String =
        context.getString(
            if (networkType == "mobile") R.string.network_mobile else R.string.network_wifi
        )

    fun autoSnapshotSummary(context: Context, snapshot: AutoProviderSnapshot?): String {
        if (snapshot == null) return context.getString(R.string.doh_auto_not_measured)
        val label = providerDisplayName(snapshot.providerId)
        val netLabel = networkLabel(context, snapshot.networkType)
        val time = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())
            .format(Date(snapshot.measuredAtMs))
        return if (snapshot.handshakeMs >= 0 && snapshot.dohMs >= 0) {
            context.getString(
                R.string.doh_auto_summary,
                label,
                snapshot.handshakeMs,
                snapshot.dohMs,
                snapshot.host.ifBlank { "—" },
                snapshot.ip.ifBlank { "—" },
                netLabel,
                time,
            )
        } else {
            context.getString(R.string.doh_auto_fallback_summary, label, netLabel, time)
        }
    }

    fun formatProbeReport(context: Context, report: GgcProbeReport): String {
        val sb = StringBuilder()
        sb.appendLine(context.getString(R.string.doh_report_header))
        if (report.results.isEmpty()) {
            if (report.dohResponded.isNotEmpty()) {
                // DoH-запросы прошли, но TCP+TLS до GGC не установился: это блокировка GGC/SNI,
                // а не отказ DoH-провайдеров.
                sb.appendLine(context.getString(R.string.doh_report_doh_only_header))
                report.dohResponded.forEach { d ->
                    sb.appendLine(
                        "• " + context.getString(
                            R.string.doh_report_doh_line,
                            providerDisplayName(d.id),
                            d.dohMs,
                            d.host,
                        )
                    )
                }
                sb.appendLine()
                sb.append(context.getString(R.string.doh_report_ggc_unreachable))
            } else {
                sb.append(context.getString(R.string.doh_report_none))
            }
            return sb.toString().trim()
        }
        report.results.forEach { score ->
            val mark = if (score.id == report.selected?.id) "★ " else "• "
            sb.appendLine(
                mark + context.getString(
                    R.string.doh_report_line,
                    providerDisplayName(score.id),
                    score.handshakeMs,
                    score.dohMs,
                    score.host,
                    score.ip,
                )
            )
        }
        report.selected?.let { selected ->
            sb.appendLine()
            sb.append(
                context.getString(
                    R.string.doh_report_selected,
                    providerDisplayName(selected.id),
                    selected.handshakeMs,
                )
            )
        }
        return sb.toString().trim()
    }
}
