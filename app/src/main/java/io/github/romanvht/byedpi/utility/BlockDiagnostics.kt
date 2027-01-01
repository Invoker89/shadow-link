package io.github.romanvht.byedpi.utility

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.services.appStatus
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SNIServerName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Диагностика типа блокировки по хосту.
 *
 * 1. Резолвит хост через DoH (dns.google -> Cloudflare -> AdGuard) и через системный DNS.
 * 2. Для КАЖДОГО пула IP (системный и DoH) проверяет:
 *    - TCP:443 (не открывается -> IP-блок)
 *    - TLS-рукопожатие с SNI хоста (TCP есть, TLS не проходит -> SNI/DPI-блок)
 * 3. Вердикт:
 *    - OK — пул(ы) рабочие (разные пулы с рабочими IP помечаются как гео/кэш, не подмена)
 *    - DNS-БЛОК — системный резолвер не отдал IP, но DoH-пул работает
 *    - DNS-БЛОК/ПОДМЕНА — системный IP не работает, а DoH-IP работает
 *    - IP-БЛОК / SNI-БЛОК — не работает ни один из пулов
 */
object BlockDiagnostics {
    private val INTERESTING_HOSTS = listOf(
        "youtube.com",
        "manifest.googlevideo.com",
        "instagram.com",
        "web.telegram.org",
        "web.whatsapp.com",
    )
    private val DOH_ENDPOINTS = listOf(
        "https://dns.google/resolve?name=%s&type=%s",
        "https://cloudflare-dns.com/dns-query?name=%s&type=%s",
        "https://dns.adguard-dns.com/resolve?name=%s&type=%s",
    )
    private val HOSTS get() = INTERESTING_HOSTS

    private data class Probe(val state: String, val ms: Long)

    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    /**
     * Проверка «через активный режим»: в туннеле — TCP+TLS через VPN-сеть,
     * в DPI — через локальный SOCKS-прокси движка. В отличие от report()
     * (базовая линия) показывает реальный путь пользователя.
     */
    fun reportThroughVpn(context: Context): String {
        val sb = StringBuilder()
        val modeLine: String
        val probe: (String) -> String
        var vpnNetwork: Network? = null
        var proxyHost = ""
        var proxyPort = 0
        if (ShadowLinkMode.isTunnel(context)) {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val network = cm?.allNetworks?.firstOrNull { network ->
                cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
            if (network == null) {
                return "=== Проверка через активный режим ===\nVPN-сеть Link NET не найдена (туннель не активен)"
            }
            vpnNetwork = network
            modeLine = "Через VPN-туннель Link NET:"
            probe = { host -> probeViaNetwork(network, host, 4500) }
        } else {
            if (appStatus.first != AppStatus.Running) {
                return "=== Проверка через активный режим ===\nDPI-режим Shadow NET не активен"
            }
            val prefs = context.getPreferences()
            proxyHost = prefs.getStringNotNull("byedpi_proxy_ip", "127.0.0.1")
            proxyPort = prefs.getIntStringNotNull("byedpi_proxy_port", 1080)
            modeLine = "Через DPI-прокси $proxyHost:$proxyPort:"
            probe = { host -> probeViaSocks(proxyHost, proxyPort, host, 4500) }
        }
        sb.appendLine("=== Проверка через активный режим ===")
        sb.appendLine(modeLine)
        val pool = Executors.newFixedThreadPool(HOSTS.size.coerceAtLeast(2))
        try {
            val futures = HOSTS.map { host -> pool.submit(Callable { probe(host) }) }
            futures.forEach { future ->
                runCatching { sb.appendLine(future.get()) }
            }
        } finally {
            pool.shutdownNow()
        }
        // QUIC-проба тем же путём, которым реально идёт трафик пользователя:
        // в туннеле — UDP-сокетом, привязанным к VPN-сети Link NET; в DPI —
        // через SOCKS5 UDP ASSOCIATE локального ciadpi.
        runCatching {
            val activeNetwork = vpnNetwork
            val quicResult = if (activeNetwork != null) {
                val targetIp = runCatching {
                    activeNetwork.getAllByName("www.google.com")
                        .firstOrNull()?.hostAddress?.substringBefore('%')
                }.getOrNull() ?: systemResolve("www.google.com").firstOrNull()
                if (targetIp == null) {
                    null
                } else {
                    runBlocking {
                        QuicProbe.probeViaNetwork(
                            context.applicationContext,
                            activeNetwork,
                            "www.google.com",
                            targetIp,
                            2500,
                        )
                    }
                }
            } else {
                runBlocking {
                    QuicProbe.probeViaSocks(
                        context.applicationContext,
                        proxyHost,
                        proxyPort,
                        timeoutMs = 2500,
                    )
                }
            }
            val path = if (activeNetwork != null) {
                context.getString(R.string.quic_diag_path_vpn)
            } else {
                context.getString(R.string.quic_diag_path_socks)
            }
            sb.appendLine(quicLine(context, path, quicResult))
        }.onFailure { error ->
            sb.appendLine("QUIC: FAIL (${error.javaClass.simpleName})")
        }
        return sb.toString().trim()
    }

    private fun quicLine(context: Context, path: String, result: QuicProbe.Result?): String {
        val text = when {
            result == null -> context.getString(
                R.string.quic_diag_fail,
                context.getString(R.string.quic_diag_no_ip),
                0L,
            )
            result.ok -> context.getString(R.string.quic_diag_ok, result.latencyMs)
            result.versionNegotiation -> context.getString(R.string.quic_diag_vn, result.latencyMs)
            else -> context.getString(
                R.string.quic_diag_fail,
                result.detail ?: "unknown",
                result.latencyMs,
            )
        }
        return context.getString(R.string.quic_diag_line, path, text)
    }

    private fun probeViaNetwork(network: Network, host: String, timeoutMs: Int): String {
        val started = System.currentTimeMillis()
        return try {
            val addresses = network.getAllByName(host)
            var lastError: Throwable? = null
            for (address in addresses.take(3)) {
                try {
                    val raw = network.socketFactory.createSocket()
                    raw.connect(InetSocketAddress(address, 443), timeoutMs)
                    val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                        .createSocket(raw, host, 443, true) as SSLSocket
                    ssl.soTimeout = timeoutMs
                    val params = ssl.sslParameters
                    params.serverNames = listOf(SNIHostName(host))
                    ssl.sslParameters = params
                    ssl.startHandshake()
                    runCatching { ssl.close() }
                    val ms = System.currentTimeMillis() - started
                    return "$host - OK (TLS, $ms мс)"
                } catch (t: Throwable) {
                    lastError = t
                }
            }
            val ms = System.currentTimeMillis() - started
            "$host - FAIL (${lastError?.javaClass?.simpleName ?: "no address"}, $ms мс)"
        } catch (t: Throwable) {
            val ms = System.currentTimeMillis() - started
            "$host - FAIL (${t.javaClass.simpleName}, $ms мс)"
        }
    }

    private fun probeViaSocks(proxyHost: String, proxyPort: Int, host: String, timeoutMs: Int): String {
        val started = System.currentTimeMillis()
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        return try {
            fun open(unresolved: Boolean): Socket {
                val socket = Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress(proxyHost, proxyPort)))
                socket.soTimeout = timeoutMs
                val address = if (unresolved) InetSocketAddress.createUnresolved(host, 443)
                else InetSocketAddress(host, 443)
                socket.connect(address, timeoutMs)
                return socket
            }
            val rawSocket = try {
                open(true)
            } catch (_: Exception) {
                open(false)
            }
            raw = rawSocket
            val sslSocket = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(rawSocket, host, 443, true) as SSLSocket
            ssl = sslSocket
            sslSocket.soTimeout = timeoutMs
            val params = sslSocket.sslParameters
            params.serverNames = listOf(SNIHostName(host))
            sslSocket.sslParameters = params
            sslSocket.startHandshake()
            val ms = System.currentTimeMillis() - started
            "$host - OK (SOCKS+TLS, $ms мс)"
        } catch (t: Throwable) {
            val ms = System.currentTimeMillis() - started
            "$host - FAIL (${t.javaClass.simpleName}, $ms мс)"
        } finally {
            runCatching { ssl?.close() }
            runCatching { raw?.close() }
        }
    }

    fun report(context: Context): String {
        val sb = StringBuilder()
        sb.appendLine("=== Диагностика блокировок (DoH + TCP/TLS по каждому пулу IP) ===")
        val pool = java.util.concurrent.Executors.newFixedThreadPool(HOSTS.size.coerceAtLeast(2))
        try {
            val futures = HOSTS.map { host ->
                pool.submit(java.util.concurrent.Callable {
                    val s4 = System.currentTimeMillis()
                    val v4 = try { checkHost(host) } catch (t: Throwable) { "ошибка проверки: ${t.javaClass.simpleName}" }
                    val ms4 = System.currentTimeMillis() - s4
                    val s6 = System.currentTimeMillis()
                    val v6 = try { checkHostV6(host) } catch (t: Throwable) { "ошибка проверки: ${t.javaClass.simpleName}" }
                    val ms6 = System.currentTimeMillis() - s6
                    Triple("$host — $v4 ($ms4 мс)", "   IPv6: $v6 ($ms6 мс)", host)
                })
            }
            for (f in futures) {
                try {
                    val r = f.get()
                    sb.appendLine(r.first)
                    sb.appendLine(r.second)
                } catch (_: Exception) {
                }
            }
        } finally {
            pool.shutdownNow()
        }
        runCatching {
            sb.appendLine()
            sb.appendLine("=== ${context.getString(R.string.diag_quic_title)} ===")
            val quicIp = systemResolve("www.google.com").firstOrNull()
            val quicResult = if (quicIp == null) {
                null
            } else {
                runBlocking {
                    QuicProbe.probeDirect(
                        context.applicationContext,
                        "www.google.com",
                        quicIp,
                        2500,
                    )
                }
            }
            sb.appendLine(
                quicLine(
                    context,
                    context.getString(R.string.quic_diag_path_direct),
                    quicResult,
                ),
            )
        }.onFailure { error ->
            sb.appendLine("QUIC: FAIL (${error.javaClass.simpleName})")
        }
        return sb.toString().trim()
    }

    /** Проверка IPv6-пути: AAAA через DoH/систему + TCP/TLS по IPv6-адресу. */
    private fun checkHostV6(host: String): String {
        val doh = dohResolve(host, "AAAA")
        val sys = try {
            InetAddress.getAllByName(host).filterIsInstance<Inet6Address>()
                .mapNotNull { it.hostAddress?.substringBefore('%') }
                .distinct()
        } catch (_: Exception) {
            emptyList()
        }
        val sysIp = sys.firstOrNull()
        val dohIp = doh?.firstOrNull()
        if (doh == null && sysIp == null) return "AAAA нет (IPv6-путь отсутствует)"
        if (doh == null) return "DoH(AAAA) недоступен; система ${sysIp ?: "—"}"

        fun state(ip: String): String {
            val p = probe(ip, host)
            return "${p.state} (${p.ms} мс)"
        }
        if (sysIp == null) {
            val d = dohIp ?: return "AAAA нет (IPv6-путь отсутствует)"
            return "DNS(AAAA) система молчит; DoH-пул $d — ${state(d)}"
        }
        if (dohIp == null) return "система $sysIp — ${state(sysIp)}; DoH(AAAA) пуст"
        return if (sysIp == dohIp) "совпадает ($sysIp) — ${state(sysIp)}"
        else "система $sysIp — ${state(sysIp)}; DoH $dohIp — ${state(dohIp)}"
    }

    private fun checkHost(host: String): String {
        val doh = dohResolve(host)
            ?: return "DoH недоступен (HTTPS к dns.google/Cloudflare/AdGuard не проходит)"
        val dohIp = doh.firstOrNull()
        val sys = systemResolve(host)
        val sysIp = sys.firstOrNull()

        if (dohIp == null && sysIp == null) {
            return "нет A-записей ни в системе, ни в DoH"
        }
        if (sysIp != null && dohIp == null) {
            val sp = probe(sysIp, host)
            return "DoH не вернул A-записи; система $sysIp — ${sp.state} (${sp.ms} мс)"
        }
        if (sysIp == null) {
            val dp = probe(dohIp!!, host)
            return "DNS-БЛОК: система не отдала IP; DoH-пул $dohIp — ${dp.state} (${dp.ms} мс)"
        }

        val samePool = sys.any { it in doh }
        val sp = probe(sysIp, host)
        if (samePool) {
            return when (sp.state) {
                "OK" -> "OK: DNS совпадает ($sysIp), TLS проходит (${sp.ms} мс)"
                "TCP-блок" -> "IP-БЛОК: TCP:443 до $sysIp не открывается (${sp.ms} мс)"
                else -> "SNI/DPI-БЛОК: TCP до $sysIp есть, TLS не проходит (${sp.ms} мс)"
            }
        }

        val dp = probe(dohIp!!, host)
        return when {
            sp.state == "OK" && dp.state == "OK" ->
                "OK: разные пулы, оба рабочие (гео/кэш) — система $sysIp (${sp.ms} мс), DoH $dohIp (${dp.ms} мс)"
            sp.state == "OK" ->
                "OK: системный пул работает — $sysIp (${sp.ms} мс); DoH-пул $dohIp — ${dp.state} (${dp.ms} мс)"
            dp.state == "OK" ->
                "DNS-БЛОК/ПОДМЕНА: системный $sysIp — ${sp.state} (${sp.ms} мс), а DoH-пул $dohIp работает (${dp.ms} мс) → нужен DoH"
            sp.state == "TCP-блок" && dp.state == "TCP-блок" ->
                "IP-БЛОК: TCP:443 не открывается (система $sysIp, DoH $dohIp)"
            else ->
                "БЛОК: система $sysIp — ${sp.state} (${sp.ms} мс); DoH $dohIp — ${dp.state} (${dp.ms} мс)"
        }
    }

    private fun systemResolve(host: String): List<String> = try {
        InetAddress.getAllByName(host)
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .filter { IPV4.matches(it) }
            .distinct()
    } catch (_: Exception) {
        emptyList()
    }

    private fun probe(ip: String, host: String): Probe {
        val started = System.currentTimeMillis()
        if (!tcpOpen(ip, 443, 2500)) return Probe("TCP-блок", System.currentTimeMillis() - started)
        if (!tlsOk(ip, host, 3000)) return Probe("TLS/SNI-блок", System.currentTimeMillis() - started)
        return Probe("OK", System.currentTimeMillis() - started)
    }

    private fun dohResolve(host: String, type: String = "A"): List<String>? {
        return DohResolver.resolve(host, type)
    }

    private fun tcpOpen(ip: String, port: Int, timeoutMs: Int): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(ip, port), timeoutMs)
            true
        }
    } catch (_: Exception) {
        false
    }

    /** TLS-рукопожатие с SNI=[host] именно к указанному IP + короткий HTTP/1.1 HEAD. */
    private fun tlsOk(ip: String, host: String, timeoutMs: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return httpsOk(host, timeoutMs)
        return try {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            (factory.createSocket() as SSLSocket).use { s ->
                s.connect(InetSocketAddress(ip, 443), timeoutMs)
                s.soTimeout = timeoutMs
                val params = s.sslParameters
                val names = ArrayList<SNIServerName>()
                names.add(SNIHostName(host))
                params.serverNames = names
                s.sslParameters = params
                s.startHandshake()
                val out = s.outputStream
                out.write("HEAD / HTTP/1.1\r\nHost: $host\r\nUser-Agent: ShadowNET\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val first = s.inputStream.bufferedReader().readLine() ?: return false
                first.startsWith("HTTP/")
            }
        } catch (_: Exception) {
            false
        }
    }

    /** Fallback для API < 24 без SNIHostName. */
    private fun httpsOk(host: String, timeoutMs: Int): Boolean = try {
        val conn = URL("https://$host/").openConnection() as HttpsURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.instanceFollowRedirects = false
        conn.requestMethod = "HEAD"
        val code = conn.responseCode
        conn.disconnect()
        code in 200..499
    } catch (_: Exception) {
        false
    }
}
