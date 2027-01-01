package io.github.romanvht.byedpi.utility

import android.content.Context
import io.github.romanvht.byedpi.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * Blockcheck2-подобная экспресс-классификация сети без прокси:
 * системный DNS → TCP/TLS:443 → QUIC/UDP:443 для одного опорного хоста.
 *
 * Это не приговор конкретному сайту, а подсказка о типе блокировки, которую
 * «Подбор» показывает над списком стратегий и учитывает при доводке.
 */
object NetworkBlockClassifier {
    data class Report(
        val dnsOk: Boolean?,
        val tlsOk: Boolean?,
        val quicOk: Boolean?,
        val quicVersionNegotiation: Boolean = false,
        val quicDetail: String? = null,
    )

    private const val PROBE_HOST = "www.google.com"
    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    suspend fun classify(context: Context): Report = withContext(Dispatchers.IO) {
        val ips = try {
            InetAddress.getAllByName(PROBE_HOST)
                .mapNotNull { it.hostAddress?.substringBefore('%') }
                .filter { IPV4.matches(it) }
                .distinct()
        } catch (_: Exception) {
            emptyList()
        }
        val dnsOk = ips.isNotEmpty()
        val ip = ips.firstOrNull()
        if (ip == null) {
            return@withContext Report(dnsOk = false, tlsOk = null, quicOk = null)
        }
        coroutineScope {
            val tls = async { probeTls(ip, PROBE_HOST, 3000) }
            val quic = async {
                runCatching {
                    QuicProbe.probeDirect(context.applicationContext, PROBE_HOST, ip, 1800)
                }.getOrNull()
            }
            val tlsOk = tls.await()
            val quicResult = quic.await()
            Report(
                dnsOk = true,
                tlsOk = tlsOk,
                quicOk = quicResult?.ok ?: false,
                quicVersionNegotiation = quicResult?.versionNegotiation == true,
                quicDetail = quicResult?.detail,
            )
        }
    }

    private fun probeTls(ip: String, host: String, timeoutMs: Int): Boolean {
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        return try {
            val rawSocket = Socket()
            raw = rawSocket
            rawSocket.tcpNoDelay = true
            rawSocket.connect(InetSocketAddress(ip, 443), timeoutMs)
            rawSocket.soTimeout = timeoutMs
            val socket = SSLContext.getInstance("TLS")
                .apply { init(null, null, null) }
                .socketFactory
                .createSocket(rawSocket, host, 443, true) as SSLSocket
            ssl = socket
            socket.soTimeout = timeoutMs
            val params = socket.sslParameters
            params.serverNames = listOf(SNIHostName(host))
            socket.sslParameters = params
            socket.startHandshake()
            true
        } catch (_: Exception) {
            false
        } finally {
            runCatching { ssl?.close() }
            runCatching { raw?.close() }
        }
    }

    fun summary(context: Context, report: Report): String {
        fun label(value: Boolean?): String = context.getString(
            when (value) {
                true -> R.string.blockcheck_ok
                false -> R.string.blockcheck_blocked
                null -> R.string.blockcheck_unknown
            }
        )
        val quicLabel = when {
            report.quicOk == true -> context.getString(R.string.blockcheck_ok)
            report.quicVersionNegotiation -> context.getString(R.string.blockcheck_quic_vn)
            report.quicDetail != null -> context.getString(R.string.blockcheck_blocked)
            else -> context.getString(R.string.blockcheck_unknown)
        }
        return context.getString(
            R.string.blockcheck_notice,
            label(report.dnsOk),
            label(report.tlsOk),
            quicLabel,
        )
    }
}
