package io.github.romanvht.byedpi.core

import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Built-in DNS-over-HTTPS provider presets with loop-free bootstrap IP addresses.
 */
enum class DohProvider(
    val id: String,
    val url: String,
    val bootstrapIps: List<String>,
    val sniHost: String,
) {
    CLOUDFLARE(
        id = "cloudflare",
        url = "https://cloudflare-dns.com/dns-query",
        bootstrapIps = listOf("1.1.1.1", "1.0.0.1"),
        sniHost = "cloudflare-dns.com",
    ),
    GOOGLE(
        id = "google",
        url = "https://dns.google/dns-query",
        bootstrapIps = listOf("8.8.8.8", "8.8.4.4"),
        sniHost = "dns.google",
    ),
    QUAD9(
        id = "quad9",
        url = "https://dns.quad9.net/dns-query",
        bootstrapIps = listOf("9.9.9.9", "149.112.112.112"),
        sniHost = "dns.quad9.net",
    ),
    ADGUARD(
        id = "adguard",
        url = "https://dns.adguard-dns.com/dns-query",
        bootstrapIps = listOf("94.140.14.14", "94.140.15.15"),
        sniHost = "dns.adguard-dns.com",
    ),
    CUSTOM(
        id = "custom",
        url = "",
        bootstrapIps = emptyList(),
        sniHost = "",
    );

    companion object {
        fun fromId(id: String?): DohProvider {
            if (id.isNullOrBlank()) return CLOUDFLARE
            val normalized = id.trim().lowercase(Locale.ROOT)
            return entries.firstOrNull {
                it.id == normalized || it.name.equals(normalized, ignoreCase = true)
            } ?: CLOUDFLARE
        }

        /**
         * Ordered list of built-in loop-free fallback DoH providers if [primary]
         * becomes unreachable on the current ISP / mobile operator.
         */
        fun fallbackProvidersFor(primary: DohProvider): List<DohProvider> {
            val allBuiltIn = listOf(CLOUDFLARE, GOOGLE, QUAD9, ADGUARD)
            return allBuiltIn.filter { it != primary }
        }
    }
}

/**
 * Normalized DNS question key used for in-memory caching.
 */
data class DnsQuestionKey(
    val qname: String,
    val qtype: Int,
    val qclass: Int,
)

/**
 * Pure RFC 1035 DNS wire-format helper utilities.
 */
object DnsPacketUtils {
    const val HEADER_SIZE = 12
    const val MIN_TTL_SECONDS = 30
    const val MAX_TTL_SECONDS = 3600
    private const val RR_TYPE_OPT = 41
    private const val MAX_NAME_LENGTH = 255
    private const val MAX_POINTER_JUMPS = 16

    private data class ParsedName(val name: String, val nextOffset: Int)

    /**
     * Parses the first DNS question (QNAME, QTYPE, QCLASS) from a raw DNS wire packet.
     * Supports standard and RFC 1035 pointer-compressed labels with loop protection.
     */
    fun parseQuestionKey(packet: ByteArray, length: Int = packet.size): DnsQuestionKey? {
        if (length < HEADER_SIZE || length > packet.size) return null
        val qdCount = readUInt16(packet, 4)
        if (qdCount < 1) return null

        val parsed = readName(packet, length, HEADER_SIZE) ?: return null
        val afterName = parsed.nextOffset
        if (afterName + 4 > length) return null

        val qtype = readUInt16(packet, afterName)
        val qclass = readUInt16(packet, afterName + 2)
        return DnsQuestionKey(
            qname = parsed.name,
            qtype = qtype,
            qclass = qclass,
        )
    }

    /**
     * Extracts the minimum TTL across answer RRs (or authority RRs if there are no answers),
     * ignoring EDNS0 OPT pseudo-records, clamped to [MIN_TTL_SECONDS]..[MAX_TTL_SECONDS].
     */
    fun extractMinTtlSeconds(response: ByteArray, length: Int = response.size): Int {
        if (length < HEADER_SIZE || length > response.size) return MIN_TTL_SECONDS

        val qdCount = readUInt16(response, 4)
        val anCount = readUInt16(response, 6)
        val nsCount = readUInt16(response, 8)

        var offset = HEADER_SIZE
        repeat(qdCount) {
            offset = skipName(response, length, offset) ?: return MIN_TTL_SECONDS
            if (offset + 4 > length) return MIN_TTL_SECONDS
            offset += 4
        }

        var minTtl: Long? = null

        // Inspect Answer section first.
        repeat(anCount) {
            offset = skipName(response, length, offset) ?: return clampTtl(minTtl)
            if (offset + 10 > length) return clampTtl(minTtl)
            val rrType = readUInt16(response, offset)
            val ttl = readUInt32(response, offset + 4)
            val rdLength = readUInt16(response, offset + 8)
            val nextOffset = offset + 10 + rdLength
            if (nextOffset > length) return clampTtl(minTtl)
            if (rrType != RR_TYPE_OPT) {
                minTtl = if (minTtl == null) ttl else minOf(minTtl!!, ttl)
            }
            offset = nextOffset
        }

        // If there were no Answer RRs (e.g. NXDOMAIN / NODATA), inspect Authority section.
        if (minTtl == null) {
            repeat(nsCount) {
                offset = skipName(response, length, offset) ?: return clampTtl(minTtl)
                if (offset + 10 > length) return clampTtl(minTtl)
                val rrType = readUInt16(response, offset)
                val ttl = readUInt32(response, offset + 4)
                val rdLength = readUInt16(response, offset + 8)
                val nextOffset = offset + 10 + rdLength
                if (nextOffset > length) return clampTtl(minTtl)
                if (rrType != RR_TYPE_OPT) {
                    minTtl = if (minTtl == null) ttl else minOf(minTtl!!, ttl)
                }
                offset = nextOffset
            }
        }

        return clampTtl(minTtl)
    }

    /**
     * Returns a copy of [response] with its 2-byte DNS transaction ID overwritten.
     */
    fun rewriteTxId(response: ByteArray, txId0: Byte, txId1: Byte): ByteArray {
        val copy = response.copyOf()
        if (copy.size >= 2) {
            copy[0] = txId0
            copy[1] = txId1
        }
        return copy
    }

    /**
     * Builds an RFC 1035 SERVFAIL (RCODE=2) response for [query], preserving the transaction ID,
     * OPCODE, RD bit, and question section when parseable.
     */
    fun buildServFail(query: ByteArray, length: Int = query.size): ByteArray? =
        buildEmptyResponse(query, length, rcode = 2)

    /**
     * Builds an RFC 1035 NOERROR empty (NODATA, RCODE=0) response for [query].
     * Used to suppress AAAA records when IPv6 is disabled on the VPN tunnel.
     */
    fun buildNoData(query: ByteArray, length: Int = query.size): ByteArray? =
        buildEmptyResponse(query, length, rcode = 0)

    private fun buildEmptyResponse(query: ByteArray, length: Int, rcode: Int): ByteArray? {
        if (length < HEADER_SIZE || length > query.size) return null

        val qdCount = readUInt16(query, 4)
        var questionEnd = HEADER_SIZE
        var preservedQdCount = 0
        if (qdCount > 0) {
            var pos = HEADER_SIZE
            var valid = true
            for (i in 0 until qdCount) {
                val next = skipName(query, length, pos)
                if (next == null || next + 4 > length) {
                    valid = false
                    break
                }
                pos = next + 4
            }
            if (valid) {
                questionEnd = pos
                preservedQdCount = qdCount
            }
        }

        val questionBytesLen = questionEnd - HEADER_SIZE
        val out = ByteArray(HEADER_SIZE + questionBytesLen)
        out[0] = query[0]
        out[1] = query[1]
        // QR = 1 (0x80), preserve OPCODE (0x78) and RD (0x01), clear AA/TC.
        out[2] = (0x80 or (query[2].toInt() and 0x79)).toByte()
        // RA = 1 (0x80), RCODE in lower 4 bits.
        out[3] = (0x80 or (rcode and 0x0F)).toByte()
        out[4] = ((preservedQdCount ushr 8) and 0xFF).toByte()
        out[5] = (preservedQdCount and 0xFF).toByte()
        // ANCOUNT, NSCOUNT, ARCOUNT = 0 (already zeroed).
        if (questionBytesLen > 0) {
            System.arraycopy(query, HEADER_SIZE, out, HEADER_SIZE, questionBytesLen)
        }
        return out
    }

    internal fun isCacheableResponse(response: ByteArray, length: Int = response.size): Boolean {
        if (length < HEADER_SIZE || length > response.size) return false
        val flags1 = response[2].toInt() and 0xFF
        val flags2 = response[3].toInt() and 0xFF
        val isResponse = (flags1 and 0x80) != 0
        val isTruncated = (flags1 and 0x02) != 0
        val rcode = flags2 and 0x0F
        return isResponse && !isTruncated && (rcode == 0 || rcode == 3)
    }

    /**
     * Builds a minimal RFC 1035 DNS A-record query (TXID=0, RD=1) for bootstrapping custom DoH hosts.
     */
    fun buildSimpleAQuery(hostname: String): ByteArray? {
        val clean = hostname.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (clean.isEmpty() || clean.length > 253) return null
        val labels = clean.split('.')
        val out = ByteArrayOutputStream(64)
        // Header: TXID=0, Flags=0x0100 (RD=1), QDCOUNT=1, AN/NS/AR=0
        out.write(byteArrayOf(0, 0, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0))
        for (label in labels) {
            val bytes = label.toByteArray(StandardCharsets.US_ASCII)
            if (bytes.isEmpty() || bytes.size > 63) return null
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0) // root terminator
        out.write(byteArrayOf(0, 1, 0, 1)) // QTYPE=A (1), QCLASS=IN (1)
        return out.toByteArray()
    }

    /**
     * Extracts IPv4 A-record addresses from the Answer section of an RFC 1035 DNS response.
     */
    fun extractIpv4Answers(response: ByteArray, length: Int = response.size): List<String> {
        if (length < HEADER_SIZE || length > response.size) return emptyList()
        val rcode = response[3].toInt() and 0x0F
        if (rcode != 0) return emptyList()
        val qdCount = readUInt16(response, 4)
        val anCount = readUInt16(response, 6)
        if (anCount <= 0) return emptyList()

        var pos = HEADER_SIZE
        for (i in 0 until qdCount) {
            val next = skipName(response, length, pos) ?: return emptyList()
            if (next + 4 > length) return emptyList()
            pos = next + 4
        }

        val ips = ArrayList<String>(anCount.coerceAtMost(8))
        for (i in 0 until anCount) {
            val nameEnd = skipName(response, length, pos) ?: break
            if (nameEnd + 10 > length) break
            val rrType = readUInt16(response, nameEnd)
            val rrClass = readUInt16(response, nameEnd + 2)
            val rdLength = readUInt16(response, nameEnd + 8)
            val rdStart = nameEnd + 10
            if (rdStart + rdLength > length) break
            if (rrType == 1 && rrClass == 1 && rdLength == 4) {
                val ip = "${response[rdStart].toInt() and 0xFF}." +
                    "${response[rdStart + 1].toInt() and 0xFF}." +
                    "${response[rdStart + 2].toInt() and 0xFF}." +
                    "${response[rdStart + 3].toInt() and 0xFF}"
                if (!ips.contains(ip)) ips.add(ip)
            }
            pos = rdStart + rdLength
        }
        return ips
    }

    private fun clampTtl(ttl: Long?): Int {
        if (ttl == null) return MIN_TTL_SECONDS
        return ttl.coerceIn(MIN_TTL_SECONDS.toLong(), MAX_TTL_SECONDS.toLong()).toInt()
    }

    private fun readName(packet: ByteArray, length: Int, startOffset: Int): ParsedName? {
        if (startOffset < 0 || startOffset >= length) return null
        val labels = StringBuilder()
        val visited = HashSet<Int>(4)
        visited.add(startOffset)

        var pos = startOffset
        var endOffset = -1
        var jumps = 0
        var totalLen = 0

        while (true) {
            if (pos >= length) return null
            val len = packet[pos].toInt() and 0xFF
            when {
                len == 0 -> {
                    if (endOffset == -1) {
                        endOffset = pos + 1
                    }
                    val name = if (labels.isEmpty()) "." else labels.toString()
                    return ParsedName(name, endOffset)
                }

                (len and 0xC0) == 0xC0 -> {
                    if (pos + 1 >= length) return null
                    if (++jumps > MAX_POINTER_JUMPS) return null
                    val ptr = ((len and 0x3F) shl 8) or (packet[pos + 1].toInt() and 0xFF)
                    if (ptr < HEADER_SIZE || ptr >= length) return null
                    if (!visited.add(ptr)) return null
                    if (endOffset == -1) {
                        endOffset = pos + 2
                    }
                    pos = ptr
                }

                (len and 0xC0) != 0 -> {
                    // Reserved/unsupported label type (0x40 or 0x80).
                    return null
                }

                else -> {
                    if (pos + 1 + len > length) return null
                    totalLen += len + 1
                    if (totalLen > MAX_NAME_LENGTH) return null
                    if (labels.isNotEmpty()) {
                        labels.append('.')
                    }
                    for (i in 0 until len) {
                        val ch = packet[pos + 1 + i].toInt() and 0xFF
                        val lower = if (ch in 'A'.code..'Z'.code) (ch + 32).toChar() else ch.toChar()
                        labels.append(lower)
                    }
                    pos += 1 + len
                }
            }
        }
    }

    private fun skipName(packet: ByteArray, length: Int, startOffset: Int): Int? {
        if (startOffset < 0 || startOffset >= length) return null
        var pos = startOffset
        var steps = 0
        while (pos < length) {
            if (++steps > 128) return null
            val len = packet[pos].toInt() and 0xFF
            when {
                len == 0 -> return pos + 1
                (len and 0xC0) == 0xC0 -> {
                    if (pos + 1 >= length) return null
                    return pos + 2
                }
                (len and 0xC0) != 0 -> return null
                else -> {
                    if (pos + 1 + len > length) return null
                    pos += 1 + len
                }
            }
        }
        return null
    }

    private fun readUInt16(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
    }

    private fun readUInt32(buf: ByteArray, offset: Int): Long {
        return ((buf[offset].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
            (buf[offset + 3].toLong() and 0xFFL)
    }
}

/**
 * Local UDP DNS stub server (`127.0.0.1:0`) that forwards RFC 1035 DNS queries via
 * RFC 8484 DNS-over-HTTPS (`POST application/dns-message`) over a local SOCKS5 proxy
 * using bootstrap IP addresses with explicit TLS SNI and hostname verification to
 * eliminate circular DNS resolution loops.
 */
class LocalDohServer(
    private val socksHost: String = "127.0.0.1",
    private val socksPort: Int = 1080,
    private val provider: DohProvider = DohProvider.CLOUDFLARE,
    private val customUrl: String? = null,
    private val customBootstrapIps: List<String> = emptyList(),
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val workerThreads: Int = DEFAULT_WORKER_THREADS,
    private val maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val useSocksProxy: Boolean = true,
    private val filterAaaa: Boolean = false,
    private val blockHttpsSvcb: Boolean = false,
    private val aiSplitEnabled: Boolean = false,
    private val customAiDns: String? = null,
) {
    companion object {
        private const val TAG = "LocalDohServer"
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 2_500
        private const val DEFAULT_READ_TIMEOUT_MS = 3_500
        private const val DEFAULT_WORKER_THREADS = 8
        private const val DEFAULT_MAX_CACHE_ENTRIES = 1_024
        private const val PRIMARY_FAILURE_THRESHOLD = 3
        private const val PRIMARY_BYPASS_NANOS = 60_000_000_000L
        private const val UDP_RECEIVE_BUFFER_SIZE = 4096
        private const val UDP_SOCKET_TIMEOUT_MS = 1_000
        private const val MAX_QUEUED_QUERIES = 256
        private const val MAX_IDLE_CONNECTIONS = 4
        private const val IDLE_CONNECTION_TTL_NANOS = 50_000_000_000L
        private const val STALE_CACHE_GRACE_NANOS = 300_000_000_000L
        private const val BOOTSTRAP_CACHE_TTL_NANOS = 600_000_000_000L
        private const val MAX_HTTP_HEADER_LINE_LEN = 8_192
        private const val MAX_HTTP_HEADERS = 128
        private const val MAX_DNS_RESPONSE_BYTES = 65_535
        private const val USER_AGENT = "ByeByeDPI-DoH/3.3"

        private const val AI_DOH_SNI = "dns.comss.one"
        private const val AI_DOH_PATH = "/dns-query"
        private val AI_DOH_BOOTSTRAP_IPS = listOf("212.109.221.20", "45.8.146.110", "91.107.124.176")

        private const val AI_MALW_DOT_SNI = "dns.malw.link"
        private const val AI_MALW_DOT_PORT = 853
        private val AI_MALW_DOT_BOOTSTRAP_IPS = listOf("164.5.224.81", "179.254.166.171", "172.64.33.141")

        // Comss.one free proxy IPs (8.6.112.0 / 8.47.69.0) are currently unreachable on
        // Rostelecom; dns.malw.link DoT actively resolves both Gemini/Claude and ChatGPT/OpenAI
        // from the same exit IP (with Comss DoH kept as secondary fallback).
        // Never matches YouTube / googlevideo / youtubei.
        private val AI_MALW_DOMAINS = setOf(
            "gemini.google.com",
            "bard.google.com",
            "aistudio.google.com",
            "makersuite.google.com",
            "deepmind.google",
            "labs.google",
            "notebooklm.google.com",
            "jules.google.com",
            "generativelanguage.googleapis.com",
            "alkalimakersuite-pa.clients6.google.com",
            "robinfrontend-pa.googleapis.com",
            "assistant-s3-pa.googleapis.com",
            "proactivebackend-pa.googleapis.com",
            "aisandbox-pa.googleapis.com",
            "geller-pa.googleapis.com",
            "waa-pa.googleapis.com",
            "chatgpt.com",
            "sora.com",
            "openai.com",
            "oaistatic.com",
            "oaiusercontent.com",
            "claude.ai",
            "anthropic.com",
            "copilot.microsoft.com",
            "sydney.bing.com",
            "grok.com",
            "x.ai",
            "perplexity.ai",
        )

        internal fun parseCustomAiEndpoint(rawSpec: String?): CustomAiEndpoint? {
            val spec = rawSpec?.trim().orEmpty()
            if (spec.isEmpty()) return null
            if (spec.any { it.isWhitespace() }) return null
            val lower = spec.lowercase(Locale.ROOT)
            return try {
                when {
                    lower.startsWith("https://") -> {
                        val uri = URI(spec)
                        val host = uri.host?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                        val port = if (uri.port in 1..65535) uri.port else 443
                        val rawPath = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/dns-query"
                        val pathAndQuery = if (!uri.rawQuery.isNullOrEmpty()) "$rawPath?${uri.rawQuery}" else rawPath
                        val hostHeader = if (port == 443) host else "$host:$port"
                        CustomAiEndpoint(
                            isDot = false,
                            sniHost = host,
                            port = port,
                            pathAndQuery = pathAndQuery,
                            hostHeader = hostHeader,
                        )
                    }
                    lower.startsWith("tls://") -> {
                        val uri = URI(spec)
                        val host = uri.host?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                        if (!uri.rawPath.isNullOrEmpty() && uri.rawPath != "/") return null
                        if (!uri.rawQuery.isNullOrEmpty()) return null
                        val port = if (uri.port in 1..65535) uri.port else 853
                        CustomAiEndpoint(
                            isDot = true,
                            sniHost = host,
                            port = port,
                            pathAndQuery = "",
                            hostHeader = host,
                        )
                    }
                    spec.contains("://") -> null
                    else -> {
                        val uri = URI("tls://$spec")
                        val host = uri.host?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                        if (!uri.rawPath.isNullOrEmpty() && uri.rawPath != "/") return null
                        if (!uri.rawQuery.isNullOrEmpty()) return null
                        if (!host.contains('.')) return null
                        val port = if (uri.port in 1..65535) uri.port else 853
                        CustomAiEndpoint(
                            isDot = true,
                            sniHost = host,
                            port = port,
                            pathAndQuery = "",
                            hostHeader = host,
                        )
                    }
                }
            } catch (_: Throwable) {
                null
            }
        }

        internal fun aiSplitRoute(qname: String, customAiDns: String? = null): AiRoute {
            val clean = qname.trim().trimEnd('.').lowercase(Locale.ROOT)
            if (clean.isEmpty()) return AiRoute.NONE
            var matched = clean in AI_MALW_DOMAINS
            if (!matched) {
                var dot = clean.indexOf('.')
                while (dot > 0 && dot + 1 < clean.length) {
                    val suffix = clean.substring(dot + 1)
                    if (suffix in AI_MALW_DOMAINS) {
                        matched = true
                        break
                    }
                    dot = clean.indexOf('.', dot + 1)
                }
            }
            if (!matched) return AiRoute.NONE
            return if (parseCustomAiEndpoint(customAiDns) != null) {
                AiRoute.CUSTOM_AI
            } else {
                AiRoute.MALW_DOT
            }
        }

        internal fun isAiSplitDomain(qname: String): Boolean =
            aiSplitRoute(qname) != AiRoute.NONE

        private fun shouldLogDnsTrace(qname: String): Boolean {
            val clean = qname.lowercase(Locale.ROOT)
            return clean.contains("youtube") ||
                clean.contains("googlevideo") ||
                clean.contains("ytimg") ||
                clean.contains("ggpht") ||
                clean.contains("gemini") ||
                clean.contains("robinfrontend") ||
                clean.contains("assistant-s3-pa") ||
                clean.contains("signaler-pa") ||
                clean.contains("jnn-pa") ||
                clean.contains("doubleclick")
        }
    }

    internal enum class AiRoute {
        NONE,
        COMSS_DOH,
        MALW_DOT,
        CUSTOM_AI,
    }

    internal data class CustomAiEndpoint(
        val isDot: Boolean,
        val sniHost: String,
        val port: Int,
        val pathAndQuery: String,
        val hostHeader: String,
    )

    private data class EndpointConfig(
        val sniHost: String,
        val port: Int,
        val pathAndQuery: String,
        val hostHeader: String,
        val targets: List<String>,
    )

    private data class CacheEntry(
        val response: ByteArray,
        val expiresAtNanos: Long,
        val staleUntilNanos: Long,
    )

    private sealed class CacheLookup {
        class Fresh(val response: ByteArray) : CacheLookup()
        class Stale(val response: ByteArray) : CacheLookup()
        object Miss : CacheLookup()
    }

    private class InFlightRequest {
        val latch = CountDownLatch(1)
        @Volatile var response: ByteArray? = null
    }

    private data class PooledConnection(
        val target: String,
        val socket: SSLSocket,
        val input: BufferedInputStream,
        val output: OutputStream,
        @Volatile var lastUsedNanos: Long,
    ) {
        fun closeQuietly() {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }

        fun isUsable(nowNanos: Long): Boolean {
            if (socket.isClosed || !socket.isConnected || socket.isInputShutdown || socket.isOutputShutdown) {
                return false
            }
            return (nowNanos - lastUsedNanos) < IDLE_CONNECTION_TTL_NANOS
        }
    }

    internal data class HttpResponse(
        val statusCode: Int,
        val body: ByteArray,
        val keepAlive: Boolean,
    )

    private val endpoint: EndpointConfig = resolveEndpoint()
    private val customAiEndpoint: CustomAiEndpoint? = parseCustomAiEndpoint(customAiDns)
    private val lifecycleLock = Any()
    private val cacheLock = Any()
    private val poolLock = Any()
    private val activeSocketsLock = Any()
    private val bootstrapLock = Any()
    private val customAiBootstrapLock = Any()
    private val inFlightLock = Any()
    private val inFlightQueries = HashMap<DnsQuestionKey, InFlightRequest>()

    @Volatile
    private var resolvedBootstrapTargets: List<String>? = null
    @Volatile
    private var resolvedBootstrapExpiresAtNanos: Long = 0L
    @Volatile
    private var resolvedCustomAiTargets: List<String>? = null
    @Volatile
    private var resolvedCustomAiExpiresAtNanos: Long = 0L

    private val running = AtomicBoolean(false)
    private val boundPortRef = AtomicInteger(0)
    private val totalQueriesCount = AtomicLong(0)
    private val cacheHitsCount = AtomicLong(0)
    private val dohFailuresCount = AtomicLong(0)
    private val fallbackHitsCount = AtomicLong(0)
    private val primaryConsecutiveFailures = AtomicInteger(0)
    @Volatile
    private var primaryBypassUntilNanos: Long = 0L
    @Volatile
    private var activeFallbackProvider: DohProvider? = null

    @Volatile
    private var udpSocket: DatagramSocket? = null

    @Volatile
    private var receiverThread: Thread? = null

    @Volatile
    private var workerPool: ExecutorService? = null

    private val idleConnections = ArrayDeque<PooledConnection>()
    private val fallbackIdleConnections = ArrayDeque<PooledConnection>()
    private val aiIdleConnections = ArrayDeque<PooledConnection>()
    private val aiMalwDotIdleConnections = ArrayDeque<PooledConnection>()
    private val aiCustomIdleConnections = ArrayDeque<PooledConnection>()
    private val activeSockets = HashSet<Socket>()

    private val cache = object : LinkedHashMap<DnsQuestionKey, CacheEntry>(
        minOf(maxCacheEntries, 64).coerceAtLeast(16),
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<DnsQuestionKey, CacheEntry>?): Boolean {
            return size > maxCacheEntries
        }
    }

    val boundPort: Int
        get() = boundPortRef.get()

    val isRunning: Boolean
        get() = running.get()

    val totalQueries: Long
        get() = totalQueriesCount.get()

    val cacheHits: Long
        get() = cacheHitsCount.get()

    val dohFailures: Long
        get() = dohFailuresCount.get()

    val fallbackHits: Long
        get() = fallbackHitsCount.get()

    /**
     * Резолвит A-запись через текущий DoH-провайдер (с fallback и кэшем) без
     * UDP-запроса. Идёт тем же raw HTTP/1.1 + SNI соединением через SOCKS,
     * что и DNS в VPN-режиме, поэтому его можно использовать для --host-map
     * в «Подборе», не теряя ответы из-за HTTP/2/OkHttp поверх SOCKS.
     */
    fun resolveIpv4(host: String): List<String> {
        val clean = host.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (clean.isEmpty() || !running.get()) return emptyList()
        val query = DnsPacketUtils.buildSimpleAQuery(clean) ?: return emptyList()
        val key = DnsPacketUtils.parseQuestionKey(query, query.size) ?: return emptyList()
        val dohQuery = DnsPacketUtils.rewriteTxId(query, 0, 0)
        val raw = resolveSingleflight(key, dohQuery) ?: return emptyList()
        return DnsPacketUtils.extractIpv4Answers(raw)
    }

    internal fun isPrimaryCircuitOpen(nowNanos: Long = System.nanoTime()): Boolean =
        nowNanos < primaryBypassUntilNanos

    internal fun recordPrimaryFailure(nowNanos: Long = System.nanoTime()) {
        val count = primaryConsecutiveFailures.incrementAndGet()
        if (count >= PRIMARY_FAILURE_THRESHOLD) {
            primaryBypassUntilNanos = nowNanos + PRIMARY_BYPASS_NANOS
            safeLogW("Primary DoH (${endpoint.sniHost}) failed $count times; bypassing to fallback for 60s")
        }
    }

    internal fun recordPrimarySuccess() {
        primaryConsecutiveFailures.set(0)
        primaryBypassUntilNanos = 0L
    }

    /**
     * Starts the local UDP DNS listener on `127.0.0.1:0` and returns the bound ephemeral port.
     * Safe to call multiple times (idempotent while already running).
     */
    @Throws(IOException::class)
    fun start(): Int {
        synchronized(lifecycleLock) {
            if (running.get()) {
                return boundPortRef.get()
            }

            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val socket = DatagramSocket(InetSocketAddress(loopback, 0))
            socket.soTimeout = UDP_SOCKET_TIMEOUT_MS

            val threadIndex = AtomicInteger(1)
            val threads = workerThreads.coerceIn(1, 32)
            val executor = ThreadPoolExecutor(
                threads,
                threads,
                30L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(MAX_QUEUED_QUERIES),
                ThreadFactory { runnable ->
                    Thread(runnable, "LocalDohServer-worker-${threadIndex.getAndIncrement()}").apply {
                        isDaemon = true
                    }
                },
            ).apply {
                allowCoreThreadTimeOut(true)
            }

            udpSocket = socket
            workerPool = executor
            boundPortRef.set(socket.localPort)
            running.set(true)

            val receiver = Thread({ receiveLoop(socket, executor) }, "LocalDohServer-udp").apply {
                isDaemon = true
            }
            receiverThread = receiver
            receiver.start()

            safeLogD("Started on 127.0.0.1:${socket.localPort} -> ${endpoint.sniHost}:${endpoint.port}${endpoint.pathAndQuery} (targets=${endpoint.targets}, socks=$useSocksProxy)")
            return socket.localPort
        }
    }

    /**
     * Stops the UDP listener, closes all pooled TLS connections, and shuts down worker threads.
     * Safe to call multiple times.
     */
    fun stop() {
        val threadToJoin: Thread?
        synchronized(lifecycleLock) {
            if (!running.getAndSet(false) && udpSocket == null && workerPool == null) {
                return
            }

            boundPortRef.set(0)

            try {
                udpSocket?.close()
            } catch (_: Throwable) {
            }
            udpSocket = null

            closeAllPooledConnections()
            closeAllActiveSockets()
            synchronized(inFlightLock) {
                for (req in inFlightQueries.values) {
                    req.latch.countDown()
                }
                inFlightQueries.clear()
            }

            workerPool?.shutdownNow()
            workerPool = null

            threadToJoin = receiverThread
            receiverThread = null
        }

        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            try {
                threadToJoin.join(1_500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        safeLogD("Stopped (queries=$totalQueries, cacheHits=$cacheHits, failures=$dohFailures)")
    }

    /**
     * Clears the in-memory DNS response cache.
     */
    fun clearCache() {
        synchronized(cacheLock) {
            cache.clear()
        }
    }

    /**
     * Pre-warms idle keep-alive TLS connections to the DoH upstream after the proxy is ready,
     * eliminating cold TLS handshake latency on the first app DNS lookup.
     */
    fun prewarm(count: Int = 1) {
        val executor = workerPool ?: return
        if (!running.get()) return
        val targetCount = count.coerceIn(1, MAX_IDLE_CONNECTIONS)
        repeat(targetCount) {
            try {
                executor.execute {
                    if (!running.get()) return@execute
                    synchronized(poolLock) {
                        if (idleConnections.size >= targetCount) return@execute
                    }
                    val target = resolveEffectiveTargets().firstOrNull() ?: return@execute
                    try {
                        val conn = openDohConnection(target)
                        returnPooledConnection(conn)
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: RejectedExecutionException) {
            }
        }
    }

    private fun receiveLoop(socket: DatagramSocket, executor: ExecutorService) {
        val recvBuffer = ByteArray(UDP_RECEIVE_BUFFER_SIZE)
        while (running.get() && !socket.isClosed) {
            val packet = DatagramPacket(recvBuffer, recvBuffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (e: IOException) {
                if (running.get()) {
                    safeLogW("UDP receive error: ${e.message}")
                }
                break
            }

            val queryLen = packet.length
            if (queryLen < DnsPacketUtils.HEADER_SIZE) {
                continue
            }

            val queryBytes = ByteArray(queryLen)
            System.arraycopy(packet.data, packet.offset, queryBytes, 0, queryLen)
            val clientAddress = packet.address
            val clientPort = packet.port

            try {
                executor.execute {
                    handleQuery(socket, queryBytes, clientAddress, clientPort)
                }
            } catch (_: RejectedExecutionException) {
                dohFailuresCount.incrementAndGet()
                sendServFail(socket, queryBytes, clientAddress, clientPort)
            }
        }
    }

    private fun handleQuery(
        socket: DatagramSocket,
        query: ByteArray,
        clientAddress: InetAddress,
        clientPort: Int,
    ) {
        totalQueriesCount.incrementAndGet()
        val txId0 = query[0]
        val txId1 = query[1]
        val questionKey = DnsPacketUtils.parseQuestionKey(query, query.size)

        if (questionKey != null && questionKey.qclass == 1) {
            val dropAaaa = filterAaaa && questionKey.qtype == 28
            // Suppress HTTPS (65) / SVCB (64) records when IPv6 or QUIC is disabled so
            // Cronet does not learn alpn=h3 or ipv6hint via DNS and goes straight to IPv4 TCP.
            val dropSvcb = blockHttpsSvcb && (questionKey.qtype == 65 || questionKey.qtype == 64)
            if (dropAaaa || dropSvcb) {
                val noData = DnsPacketUtils.buildNoData(query, query.size)
                if (noData != null) {
                    if (shouldLogDnsTrace(questionKey.qname)) {
                        safeLogD("DNS[q=${questionKey.qtype}] ${questionKey.qname} -> NODATA (filtered)")
                    }
                    sendUdpReply(socket, noData, clientAddress, clientPort)
                    return
                }
            }
        }

        if (questionKey != null) {
            when (val hit = lookupCache(questionKey)) {
                is CacheLookup.Fresh -> {
                    cacheHitsCount.incrementAndGet()
                    if (shouldLogDnsTrace(questionKey.qname)) {
                        val ips = DnsPacketUtils.extractIpv4Answers(hit.response)
                        safeLogD("DNS[q=${questionKey.qtype}] ${questionKey.qname} -> cache [${ips.joinToString(",")}]")
                    }
                    val reply = DnsPacketUtils.rewriteTxId(hit.response, txId0, txId1)
                    sendUdpReply(socket, reply, clientAddress, clientPort)
                    return
                }
                is CacheLookup.Stale -> {
                    cacheHitsCount.incrementAndGet()
                    if (shouldLogDnsTrace(questionKey.qname)) {
                        val ips = DnsPacketUtils.extractIpv4Answers(hit.response)
                        safeLogD("DNS[q=${questionKey.qtype}] ${questionKey.qname} -> stale-cache [${ips.joinToString(",")}]")
                    }
                    val reply = DnsPacketUtils.rewriteTxId(hit.response, txId0, txId1)
                    sendUdpReply(socket, reply, clientAddress, clientPort)
                    refreshStaleAsync(questionKey, query)
                    return
                }
                CacheLookup.Miss -> Unit
            }
        }

        // RFC 8484 Section 4.1 recommends setting ID=0 in DoH queries.
        val dohQuery = DnsPacketUtils.rewriteTxId(query, 0, 0)
        val rawResponse = if (questionKey != null) {
            resolveSingleflight(questionKey, dohQuery)
        } else {
            try {
                resolveOverDoh(dohQuery)
            } catch (e: IOException) {
                safeLogW("DoH resolution failed for <unknown>: ${e.message}")
                null
            }
        }

        if (rawResponse == null || rawResponse.size < DnsPacketUtils.HEADER_SIZE) {
            dohFailuresCount.incrementAndGet()
            sendServFail(socket, query, clientAddress, clientPort)
            return
        }

        val reply = DnsPacketUtils.rewriteTxId(rawResponse, txId0, txId1)
        sendUdpReply(socket, reply, clientAddress, clientPort)
    }

    private fun refreshStaleAsync(key: DnsQuestionKey, originalQuery: ByteArray) {
        val executor = workerPool ?: return
        if (!running.get()) return
        synchronized(inFlightLock) {
            if (inFlightQueries.containsKey(key)) return
        }
        val dohQuery = DnsPacketUtils.rewriteTxId(originalQuery, 0, 0)
        try {
            executor.execute {
                if (running.get()) {
                    resolveSingleflight(key, dohQuery)
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun resolveSingleflight(key: DnsQuestionKey, dohQuery: ByteArray): ByteArray? {
        var leader = false
        val req: InFlightRequest
        synchronized(inFlightLock) {
            val existing = inFlightQueries[key]
            if (existing != null) {
                req = existing
            } else {
                req = InFlightRequest()
                inFlightQueries[key] = req
                leader = true
            }
        }
        if (!leader) {
            return try {
                val waitMs = (connectTimeoutMs + readTimeoutMs).toLong().coerceAtLeast(1_000L)
                if (req.latch.await(waitMs, TimeUnit.MILLISECONDS)) req.response else null
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            }
        }
        var rawResponse: ByteArray? = null
        try {
            val aiRoute = if (aiSplitEnabled) aiSplitRoute(key.qname, customAiDns) else AiRoute.NONE
            rawResponse = when (aiRoute) {
                AiRoute.CUSTOM_AI -> {
                    val ep = customAiEndpoint
                    if (ep != null) {
                        try {
                            val aiResp = resolveOverCustomAi(ep, dohQuery)
                            val ips = DnsPacketUtils.extractIpv4Answers(aiResp)
                            val proto = if (ep.isDot) "DoT" else "DoH"
                            safeLogD("Split-DNS custom AI hit: ${key.qname} -> ${ep.sniHost} ($proto) [${ips.joinToString(",")}]")
                            aiResp
                        } catch (e: IOException) {
                            safeLogW("Split-DNS custom AI (${ep.sniHost}) failed for ${key.qname}, falling back to malw.link DoT: ${e.message}")
                            try {
                                val aiResp = resolveOverMalwDot(dohQuery)
                                val ips = DnsPacketUtils.extractIpv4Answers(aiResp)
                                safeLogD("Split-DNS AI fallback hit: ${key.qname} -> $AI_MALW_DOT_SNI (DoT) [${ips.joinToString(",")}]")
                                aiResp
                            } catch (e2: IOException) {
                                safeLogW("Split-DNS fallback failed for ${key.qname}, using primary: ${e2.message}")
                                try {
                                    resolveOverDoh(dohQuery)
                                } catch (e3: IOException) {
                                    safeLogW("DoH resolution failed for ${key.qname}: ${e3.message}")
                                    null
                                }
                            }
                        }
                    } else {
                        try {
                            resolveOverDoh(dohQuery)
                        } catch (e: IOException) {
                            safeLogW("DoH resolution failed for ${key.qname}: ${e.message}")
                            null
                        }
                    }
                }
                AiRoute.MALW_DOT -> {
                    try {
                        val aiResp = resolveOverMalwDot(dohQuery)
                        val ips = DnsPacketUtils.extractIpv4Answers(aiResp)
                        safeLogD("Split-DNS AI hit: ${key.qname} -> $AI_MALW_DOT_SNI (DoT) [${ips.joinToString(",")}]")
                        aiResp
                    } catch (e: IOException) {
                        safeLogW("Split-DNS malw.link DoT failed for ${key.qname}, trying Comss DoH: ${e.message}")
                        try {
                            val aiResp = resolveOverAiDoh(dohQuery)
                            val ips = DnsPacketUtils.extractIpv4Answers(aiResp)
                            safeLogD("Split-DNS AI fallback hit: ${key.qname} -> $AI_DOH_SNI [${ips.joinToString(",")}]")
                            aiResp
                        } catch (e2: IOException) {
                            safeLogW("Split-DNS fallback failed for ${key.qname}, using primary: ${e2.message}")
                            try {
                                resolveOverDoh(dohQuery)
                            } catch (e3: IOException) {
                                safeLogW("DoH resolution failed for ${key.qname}: ${e3.message}")
                                null
                            }
                        }
                    }
                }
                AiRoute.COMSS_DOH -> {
                    try {
                        val aiResp = resolveOverAiDoh(dohQuery)
                        val ips = DnsPacketUtils.extractIpv4Answers(aiResp)
                        safeLogD("Split-DNS AI hit: ${key.qname} -> $AI_DOH_SNI [${ips.joinToString(",")}]")
                        aiResp
                    } catch (e: IOException) {
                        safeLogW("Split-DNS Comss failed for ${key.qname}, trying malw.link DoT: ${e.message}")
                        try {
                            val aiResp = resolveOverMalwDot(dohQuery)
                            val ips = DnsPacketUtils.extractIpv4Answers(aiResp)
                            safeLogD("Split-DNS AI fallback hit: ${key.qname} -> $AI_MALW_DOT_SNI (DoT) [${ips.joinToString(",")}]")
                            aiResp
                        } catch (e2: IOException) {
                            safeLogW("Split-DNS fallback failed for ${key.qname}, using primary: ${e2.message}")
                            try {
                                resolveOverDoh(dohQuery)
                            } catch (e3: IOException) {
                                safeLogW("DoH resolution failed for ${key.qname}: ${e3.message}")
                                null
                            }
                        }
                    }
                }
                AiRoute.NONE -> {
                    val t0 = System.nanoTime()
                    try {
                        val resp = resolveOverDoh(dohQuery)
                        if (shouldLogDnsTrace(key.qname)) {
                            val ms = (System.nanoTime() - t0) / 1_000_000L
                            val ips = DnsPacketUtils.extractIpv4Answers(resp)
                            safeLogD("DNS[q=${key.qtype}] ${key.qname} -> [${ips.joinToString(",")}] (${ms}ms)")
                        }
                        resp
                    } catch (e: IOException) {
                        val ms = (System.nanoTime() - t0) / 1_000_000L
                        safeLogW("DoH resolution failed for ${key.qname} (${ms}ms): ${e.message}")
                        null
                    }
                }
            }
            if (rawResponse != null && rawResponse.size >= DnsPacketUtils.HEADER_SIZE
                && DnsPacketUtils.isCacheableResponse(rawResponse, rawResponse.size)
            ) {
                val ttlSec = DnsPacketUtils.extractMinTtlSeconds(rawResponse, rawResponse.size)
                val cacheable = DnsPacketUtils.rewriteTxId(rawResponse, 0, 0)
                putCache(key, cacheable, ttlSec)
            }
            req.response = rawResponse
            return rawResponse
        } finally {
            synchronized(inFlightLock) {
                if (inFlightQueries[key] === req) {
                    inFlightQueries.remove(key)
                }
            }
            req.latch.countDown()
        }
    }

    private fun lookupCache(key: DnsQuestionKey): CacheLookup {
        val now = System.nanoTime()
        synchronized(cacheLock) {
            val entry = cache[key] ?: return CacheLookup.Miss
            if (now < entry.expiresAtNanos) {
                return CacheLookup.Fresh(entry.response)
            }
            if (now < entry.staleUntilNanos) {
                return CacheLookup.Stale(entry.response)
            }
            cache.remove(key)
            return CacheLookup.Miss
        }
    }

    internal fun putCache(key: DnsQuestionKey, response: ByteArray, ttlSeconds: Int) {
        val now = System.nanoTime()
        val expiresAt = now + ttlSeconds.toLong() * 1_000_000_000L
        val staleUntil = expiresAt + STALE_CACHE_GRACE_NANOS
        synchronized(cacheLock) {
            cache[key] = CacheEntry(response, expiresAt, staleUntil)
        }
    }

    private fun sendServFail(
        socket: DatagramSocket,
        query: ByteArray,
        clientAddress: InetAddress,
        clientPort: Int,
    ) {
        val servFail = DnsPacketUtils.buildServFail(query, query.size) ?: return
        sendUdpReply(socket, servFail, clientAddress, clientPort)
    }

    private fun sendUdpReply(
        socket: DatagramSocket,
        payload: ByteArray,
        clientAddress: InetAddress,
        clientPort: Int,
    ) {
        if (socket.isClosed || !running.get()) return
        try {
            val replyPacket = DatagramPacket(payload, payload.size, clientAddress, clientPort)
            socket.send(replyPacket)
        } catch (e: IOException) {
            if (running.get()) {
                safeLogW("UDP send error: ${e.message}")
            }
        }
    }

    @Throws(IOException::class)
    private fun resolveOverDoh(dnsWireQuery: ByteArray): ByteArray {
        val now = System.nanoTime()
        if (isPrimaryCircuitOpen(now)) {
            return try {
                resolveOverFallbackDoh(dnsWireQuery)
            } catch (_: IOException) {
                // Fallback also failed — probe primary anyway to recover ASAP
                resolveOverPrimaryDoh(dnsWireQuery)
            }
        }

        return try {
            val body = resolveOverPrimaryDoh(dnsWireQuery)
            recordPrimarySuccess()
            body
        } catch (primaryErr: IOException) {
            recordPrimaryFailure()
            if (!running.get()) throw primaryErr
            try {
                resolveOverFallbackDoh(dnsWireQuery)
            } catch (_: IOException) {
                throw primaryErr
            }
        }
    }

    @Throws(IOException::class)
    private fun resolveOverPrimaryDoh(dnsWireQuery: ByteArray): ByteArray {
        val requestBytes = buildHttpPostRequest(dnsWireQuery)

        // First try reusing an idle keep-alive TLS connection if available.
        val pooled = borrowPooledConnection()
        if (pooled != null) {
            try {
                val resp = executeHttpRequest(pooled, requestBytes)
                if (resp.statusCode == 200) {
                    if (resp.keepAlive) {
                        returnPooledConnection(pooled)
                    } else {
                        pooled.closeQuietly()
                    }
                    return resp.body
                }
                pooled.closeQuietly()
            } catch (_: IOException) {
                pooled.closeQuietly()
                // Stale keep-alive socket; transparently fall through to a fresh connection.
            }
        }

        var lastError: IOException? = null
        val targets = resolveEffectiveTargets()
        for (target in targets) {
            if (!running.get()) {
                throw IOException("LocalDohServer stopped")
            }
            var conn: PooledConnection? = null
            try {
                conn = openDohConnection(target)
                val resp = executeHttpRequest(conn, requestBytes)
                if (resp.statusCode == 200) {
                    if (resp.keepAlive) {
                        returnPooledConnection(conn)
                    } else {
                        conn.closeQuietly()
                    }
                    return resp.body
                }
                conn.closeQuietly()
                lastError = IOException("DoH upstream $target returned HTTP ${resp.statusCode}")
            } catch (e: IOException) {
                conn?.closeQuietly()
                lastError = e
            }
        }

        throw lastError ?: IOException("No DoH targets available")
    }

    @Throws(IOException::class)
    private fun resolveOverFallbackDoh(dnsWireQuery: ByteArray): ByteArray {
        val candidates = DohProvider.fallbackProvidersFor(provider)
        if (candidates.isEmpty()) throw IOException("No fallback DoH providers")

        // Prefer keeping warm keep-alive connection to the last working fallback provider
        val sticky = activeFallbackProvider
        if (sticky != null) {
            val stickyReq = buildHttpPostRequestFor(dnsWireQuery, "/dns-query", sticky.sniHost)
            val pooled = borrowPooledConnectionFrom(fallbackIdleConnections)
            if (pooled != null) {
                try {
                    val resp = executeHttpRequest(pooled, stickyReq)
                    if (resp.statusCode == 200) {
                        if (resp.keepAlive) {
                            returnPooledConnectionTo(fallbackIdleConnections, pooled)
                        } else {
                            pooled.closeQuietly()
                        }
                        fallbackHitsCount.incrementAndGet()
                        return resp.body
                    }
                    pooled.closeQuietly()
                } catch (_: IOException) {
                    pooled.closeQuietly()
                }
            }
        }

        val ordered = if (sticky != null && sticky in candidates) {
            listOf(sticky) + candidates.filter { it != sticky }
        } else {
            candidates
        }

        var lastError: IOException? = null
        for (fb in ordered) {
            if (!running.get()) throw IOException("LocalDohServer stopped")
            val targetIp = fb.bootstrapIps.firstOrNull() ?: continue
            val reqBytes = buildHttpPostRequestFor(dnsWireQuery, "/dns-query", fb.sniHost)
            var conn: PooledConnection? = null
            try {
                conn = openDohConnectionFor(targetIp, 443, fb.sniHost)
                val resp = executeHttpRequest(conn, reqBytes)
                if (resp.statusCode == 200) {
                    if (activeFallbackProvider != fb) {
                        synchronized(poolLock) {
                            while (fallbackIdleConnections.isNotEmpty()) {
                                fallbackIdleConnections.removeFirst().closeQuietly()
                            }
                        }
                        activeFallbackProvider = fb
                        safeLogD("DoH fallback switched to ${fb.id} ($targetIp)")
                    }
                    if (resp.keepAlive) {
                        returnPooledConnectionTo(fallbackIdleConnections, conn)
                    } else {
                        conn.closeQuietly()
                    }
                    fallbackHitsCount.incrementAndGet()
                    return resp.body
                }
                conn.closeQuietly()
                lastError = IOException("Fallback DoH ${fb.id} returned HTTP ${resp.statusCode}")
            } catch (e: IOException) {
                conn?.closeQuietly()
                lastError = e
            }
        }
        throw lastError ?: IOException("All fallback DoH providers failed")
    }

    @Throws(IOException::class)
    private fun resolveOverAiDoh(dnsWireQuery: ByteArray): ByteArray {
        val header = StringBuilder(256)
            .append("POST ").append(AI_DOH_PATH).append(" HTTP/1.1\r\n")
            .append("Host: ").append(AI_DOH_SNI).append("\r\n")
            .append("Content-Type: application/dns-message\r\n")
            .append("Accept: application/dns-message\r\n")
            .append("Content-Length: ").append(dnsWireQuery.size).append("\r\n")
            .append("User-Agent: ").append(USER_AGENT).append("\r\n")
            .append("Connection: keep-alive\r\n")
            .append("\r\n")
            .toString()
            .toByteArray(StandardCharsets.US_ASCII)
        val requestBytes = ByteArray(header.size + dnsWireQuery.size)
        System.arraycopy(header, 0, requestBytes, 0, header.size)
        System.arraycopy(dnsWireQuery, 0, requestBytes, header.size, dnsWireQuery.size)

        val pooled = borrowPooledConnectionFrom(aiIdleConnections)
        if (pooled != null) {
            try {
                val resp = executeHttpRequest(pooled, requestBytes)
                if (resp.statusCode == 200) {
                    if (resp.keepAlive) {
                        returnPooledConnectionTo(aiIdleConnections, pooled)
                    } else {
                        pooled.closeQuietly()
                    }
                    return resp.body
                }
                pooled.closeQuietly()
            } catch (_: IOException) {
                pooled.closeQuietly()
            }
        }

        var lastError: IOException? = null
        for (target in AI_DOH_BOOTSTRAP_IPS) {
            if (!running.get()) {
                throw IOException("LocalDohServer stopped")
            }
            var conn: PooledConnection? = null
            try {
                conn = openDohConnectionFor(target, 443, AI_DOH_SNI)
                val resp = executeHttpRequest(conn, requestBytes)
                if (resp.statusCode == 200) {
                    if (resp.keepAlive) {
                        returnPooledConnectionTo(aiIdleConnections, conn)
                    } else {
                        conn.closeQuietly()
                    }
                    return resp.body
                }
                conn.closeQuietly()
                lastError = IOException("AI Smart-DoH upstream $target returned HTTP ${resp.statusCode}")
            } catch (e: IOException) {
                conn?.closeQuietly()
                lastError = e
            }
        }
        throw lastError ?: IOException("No AI Smart-DoH targets available")
    }

    /**
     * Resolves a DNS wire query over RFC 7858 DNS-over-TLS (port 853, 2-byte big-endian
     * length prefix) to dns.malw.link through the local SOCKS5 DPI-bypass proxy.
     */
    @Throws(IOException::class)
    private fun resolveOverMalwDot(dnsWireQuery: ByteArray): ByteArray {
        val pooled = borrowPooledConnectionFrom(aiMalwDotIdleConnections)
        if (pooled != null) {
            try {
                val resp = executeDotRequest(pooled, dnsWireQuery)
                returnPooledConnectionTo(aiMalwDotIdleConnections, pooled)
                return resp
            } catch (_: IOException) {
                pooled.closeQuietly()
            }
        }

        var lastError: IOException? = null
        for (target in AI_MALW_DOT_BOOTSTRAP_IPS) {
            if (!running.get()) {
                throw IOException("LocalDohServer stopped")
            }
            var conn: PooledConnection? = null
            try {
                conn = openDohConnectionFor(target, AI_MALW_DOT_PORT, AI_MALW_DOT_SNI)
                val resp = executeDotRequest(conn, dnsWireQuery)
                returnPooledConnectionTo(aiMalwDotIdleConnections, conn)
                return resp
            } catch (e: IOException) {
                conn?.closeQuietly()
                lastError = e
            }
        }
        throw lastError ?: IOException("No AI Smart-DoT targets available")
    }

    @Throws(IOException::class)
    private fun resolveOverCustomAi(ep: CustomAiEndpoint, dnsWireQuery: ByteArray): ByteArray {
        val targets = resolveCustomAiTargets(ep.sniHost)
        if (ep.isDot) {
            val pooled = borrowPooledConnectionFrom(aiCustomIdleConnections)
            if (pooled != null) {
                try {
                    val resp = executeDotRequest(pooled, dnsWireQuery)
                    returnPooledConnectionTo(aiCustomIdleConnections, pooled)
                    return resp
                } catch (_: IOException) {
                    pooled.closeQuietly()
                }
            }
            var lastError: IOException? = null
            for (target in targets) {
                if (!running.get()) throw IOException("LocalDohServer stopped")
                var conn: PooledConnection? = null
                try {
                    conn = openDohConnectionFor(target, ep.port, ep.sniHost)
                    val resp = executeDotRequest(conn, dnsWireQuery)
                    returnPooledConnectionTo(aiCustomIdleConnections, conn)
                    return resp
                } catch (e: IOException) {
                    conn?.closeQuietly()
                    lastError = e
                }
            }
            throw lastError ?: IOException("No custom AI DoT targets available for ${ep.sniHost}")
        } else {
            val header = StringBuilder(256)
                .append("POST ").append(ep.pathAndQuery).append(" HTTP/1.1\r\n")
                .append("Host: ").append(ep.hostHeader).append("\r\n")
                .append("Content-Type: application/dns-message\r\n")
                .append("Accept: application/dns-message\r\n")
                .append("Content-Length: ").append(dnsWireQuery.size).append("\r\n")
                .append("User-Agent: ").append(USER_AGENT).append("\r\n")
                .append("Connection: keep-alive\r\n")
                .append("\r\n")
                .toString()
                .toByteArray(StandardCharsets.US_ASCII)
            val requestBytes = ByteArray(header.size + dnsWireQuery.size)
            System.arraycopy(header, 0, requestBytes, 0, header.size)
            System.arraycopy(dnsWireQuery, 0, requestBytes, header.size, dnsWireQuery.size)

            val pooled = borrowPooledConnectionFrom(aiCustomIdleConnections)
            if (pooled != null) {
                try {
                    val resp = executeHttpRequest(pooled, requestBytes)
                    if (resp.statusCode == 200) {
                        if (resp.keepAlive) {
                            returnPooledConnectionTo(aiCustomIdleConnections, pooled)
                        } else {
                            pooled.closeQuietly()
                        }
                        return resp.body
                    }
                    pooled.closeQuietly()
                } catch (_: IOException) {
                    pooled.closeQuietly()
                }
            }
            var lastError: IOException? = null
            for (target in targets) {
                if (!running.get()) throw IOException("LocalDohServer stopped")
                var conn: PooledConnection? = null
                try {
                    conn = openDohConnectionFor(target, ep.port, ep.sniHost)
                    val resp = executeHttpRequest(conn, requestBytes)
                    if (resp.statusCode == 200) {
                        if (resp.keepAlive) {
                            returnPooledConnectionTo(aiCustomIdleConnections, conn)
                        } else {
                            conn.closeQuietly()
                        }
                        return resp.body
                    }
                    conn.closeQuietly()
                    lastError = IOException("Custom AI DoH ${ep.sniHost} returned HTTP ${resp.statusCode}")
                } catch (e: IOException) {
                    conn?.closeQuietly()
                    lastError = e
                }
            }
            throw lastError ?: IOException("No custom AI DoH targets available for ${ep.sniHost}")
        }
    }

    private fun resolveCustomAiTargets(host: String): List<String> {
        if (!useSocksProxy || parseNumericAddress(host) != null) {
            return listOf(host)
        }
        val now = System.nanoTime()
        val cached = resolvedCustomAiTargets
        if (cached != null && cached.isNotEmpty() && now < resolvedCustomAiExpiresAtNanos) {
            return cached
        }
        synchronized(customAiBootstrapLock) {
            val rechecked = resolvedCustomAiTargets
            if (rechecked != null && rechecked.isNotEmpty() && System.nanoTime() < resolvedCustomAiExpiresAtNanos) {
                return rechecked
            }
            val query = DnsPacketUtils.buildSimpleAQuery(host) ?: return listOf(host)
            val bootstrapProviders = listOf(DohProvider.CLOUDFLARE, DohProvider.GOOGLE)
            for (bp in bootstrapProviders) {
                val reqBytes = buildHttpPostRequestFor(query, "/dns-query", bp.sniHost)
                for (ip in bp.bootstrapIps) {
                    if (!running.get()) return listOf(host)
                    var conn: PooledConnection? = null
                    try {
                        conn = openDohConnectionFor(ip, 443, bp.sniHost)
                        val resp = executeHttpRequest(conn, reqBytes)
                        conn.closeQuietly()
                        if (resp.statusCode == 200) {
                            val ips = DnsPacketUtils.extractIpv4Answers(resp.body)
                            if (ips.isNotEmpty()) {
                                resolvedCustomAiTargets = ips
                                resolvedCustomAiExpiresAtNanos = System.nanoTime() + BOOTSTRAP_CACHE_TTL_NANOS
                                return ips
                            }
                        }
                    } catch (_: Throwable) {
                        conn?.closeQuietly()
                    }
                }
            }
            return listOf(host)
        }
    }

    @Throws(IOException::class)
    private fun executeDotRequest(conn: PooledConnection, dnsWireQuery: ByteArray): ByteArray {
        if (dnsWireQuery.size !in DnsPacketUtils.HEADER_SIZE..0xFFFF) {
            throw IOException("Invalid DoT query length: ${dnsWireQuery.size}")
        }
        val frame = ByteArray(2 + dnsWireQuery.size)
        frame[0] = ((dnsWireQuery.size ushr 8) and 0xFF).toByte()
        frame[1] = (dnsWireQuery.size and 0xFF).toByte()
        System.arraycopy(dnsWireQuery, 0, frame, 2, dnsWireQuery.size)
        conn.output.write(frame)
        conn.output.flush()

        val lenBuf = readExactBytes(conn.input, 2)
        val respLen = ((lenBuf[0].toInt() and 0xFF) shl 8) or (lenBuf[1].toInt() and 0xFF)
        if (respLen < DnsPacketUtils.HEADER_SIZE || respLen > MAX_DNS_RESPONSE_BYTES) {
            throw IOException("Invalid DoT response length: $respLen")
        }
        val resp = readExactBytes(conn.input, respLen)
        conn.lastUsedNanos = System.nanoTime()
        return resp
    }

    /**
     * Resolves domain-based custom DoH endpoints to IPv4 literals via built-in loop-free
     * Cloudflare/Google DoH bootstrap over SOCKS5 so `-N` (`--no-domain`), plaintext-DNS-free
     * operation, and Android API 21-23 Harmony SOCKS work reliably.
     */
    private fun resolveEffectiveTargets(): List<String> {
        if (!useSocksProxy || endpoint.targets.any { parseNumericAddress(it) != null }) {
            return endpoint.targets
        }
        val now = System.nanoTime()
        val cached = resolvedBootstrapTargets
        if (cached != null && cached.isNotEmpty() && now < resolvedBootstrapExpiresAtNanos) {
            return cached
        }
        synchronized(bootstrapLock) {
            val rechecked = resolvedBootstrapTargets
            if (rechecked != null && rechecked.isNotEmpty() && System.nanoTime() < resolvedBootstrapExpiresAtNanos) {
                return rechecked
            }
            val query = DnsPacketUtils.buildSimpleAQuery(endpoint.sniHost) ?: return endpoint.targets
            val bootstrapProviders = listOf(DohProvider.CLOUDFLARE, DohProvider.GOOGLE)
            for (bp in bootstrapProviders) {
                val reqBytes = buildHttpPostRequestFor(query, "/dns-query", bp.sniHost)
                for (ip in bp.bootstrapIps) {
                    if (!running.get()) return endpoint.targets
                    var conn: PooledConnection? = null
                    try {
                        conn = openDohConnectionFor(ip, 443, bp.sniHost)
                        val resp = executeHttpRequest(conn, reqBytes)
                        conn.closeQuietly()
                        if (resp.statusCode == 200) {
                            val ips = DnsPacketUtils.extractIpv4Answers(resp.body)
                            if (ips.isNotEmpty()) {
                                resolvedBootstrapTargets = ips
                                resolvedBootstrapExpiresAtNanos = System.nanoTime() + BOOTSTRAP_CACHE_TTL_NANOS
                                return ips
                            }
                        }
                    } catch (_: Throwable) {
                        conn?.closeQuietly()
                    }
                }
            }
            return endpoint.targets
        }
    }

    private fun buildHttpPostRequestFor(dnsWireQuery: ByteArray, pathAndQuery: String, hostHeader: String): ByteArray {
        val header = StringBuilder(256)
            .append("POST ").append(pathAndQuery).append(" HTTP/1.1\r\n")
            .append("Host: ").append(hostHeader).append("\r\n")
            .append("Content-Type: application/dns-message\r\n")
            .append("Accept: application/dns-message\r\n")
            .append("Content-Length: ").append(dnsWireQuery.size).append("\r\n")
            .append("User-Agent: ").append(USER_AGENT).append("\r\n")
            .append("Connection: close\r\n")
            .append("\r\n")
            .toString()
            .toByteArray(StandardCharsets.US_ASCII)
        val combined = ByteArray(header.size + dnsWireQuery.size)
        System.arraycopy(header, 0, combined, 0, header.size)
        System.arraycopy(dnsWireQuery, 0, combined, header.size, dnsWireQuery.size)
        return combined
    }

    @Throws(IOException::class)
    private fun openDohConnectionFor(targetHost: String, targetPort: Int, sniHost: String): PooledConnection {
        val rawSocket = if (useSocksProxy) {
            val proxyAddr = parseNumericAddress(socksHost)?.let { InetSocketAddress(it, socksPort) }
                ?: InetSocketAddress(socksHost, socksPort)
            Socket(Proxy(Proxy.Type.SOCKS, proxyAddr))
        } else {
            Socket()
        }
        registerActiveSocket(rawSocket)
        var sslSocket: SSLSocket? = null
        try {
            rawSocket.tcpNoDelay = true
            rawSocket.soTimeout = readTimeoutMs
            val targetAddress = buildTargetAddress(targetHost, targetPort, useSocksProxy)
            rawSocket.connect(targetAddress, connectTimeoutMs)
            val verifyHost = sniHost.removePrefix("[").removeSuffix("]")
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            sslSocket = factory.createSocket(rawSocket, verifyHost, targetPort, true) as SSLSocket
            registerActiveSocket(sslSocket)
            sslSocket.soTimeout = readTimeoutMs
            sslSocket.tcpNoDelay = true
            if (!isIpLiteral(verifyHost)) {
                applySniHostName(sslSocket, verifyHost)
            }
            sslSocket.startHandshake()
            val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
            if (!verifier.verify(verifyHost, sslSocket.session)) {
                throw SSLPeerUnverifiedException("Hostname verification failed for $verifyHost")
            }
            return PooledConnection(
                target = targetHost,
                socket = sslSocket,
                input = BufferedInputStream(sslSocket.inputStream, 8192),
                output = sslSocket.outputStream,
                lastUsedNanos = System.nanoTime(),
            )
        } catch (e: Throwable) {
            try {
                sslSocket?.close()
            } catch (_: Throwable) {
            }
            try {
                rawSocket.close()
            } catch (_: Throwable) {
            }
            if (e is IOException) throw e
            throw IOException("Failed to establish DoH TLS connection to $targetHost", e)
        } finally {
            unregisterActiveSocket(rawSocket)
            sslSocket?.let { unregisterActiveSocket(it) }
        }
    }

    private fun buildHttpPostRequest(dnsWireQuery: ByteArray): ByteArray {
        val header = StringBuilder(256)
            .append("POST ").append(endpoint.pathAndQuery).append(" HTTP/1.1\r\n")
            .append("Host: ").append(endpoint.hostHeader).append("\r\n")
            .append("Content-Type: application/dns-message\r\n")
            .append("Accept: application/dns-message\r\n")
            .append("Content-Length: ").append(dnsWireQuery.size).append("\r\n")
            .append("User-Agent: ").append(USER_AGENT).append("\r\n")
            .append("Connection: keep-alive\r\n")
            .append("\r\n")
            .toString()
            .toByteArray(StandardCharsets.US_ASCII)

        val combined = ByteArray(header.size + dnsWireQuery.size)
        System.arraycopy(header, 0, combined, 0, header.size)
        System.arraycopy(dnsWireQuery, 0, combined, header.size, dnsWireQuery.size)
        return combined
    }

    @Throws(IOException::class)
    private fun openDohConnection(targetHost: String): PooledConnection =
        openDohConnectionFor(targetHost, endpoint.port, endpoint.sniHost)

    @Throws(IOException::class)
    private fun executeHttpRequest(conn: PooledConnection, requestBytes: ByteArray): HttpResponse {
        registerActiveSocket(conn.socket)
        try {
            conn.socket.soTimeout = readTimeoutMs
            conn.output.write(requestBytes)
            conn.output.flush()
            val response = parseHttpResponse(conn.input)
            conn.lastUsedNanos = System.nanoTime()
            return response
        } finally {
            unregisterActiveSocket(conn.socket)
        }
    }

    @Throws(IOException::class)
    internal fun parseHttpResponse(input: InputStream): HttpResponse {
        val statusLine = readAsciiLine(input)
            ?: throw EOFException("Unexpected EOF reading HTTP status line")

        if (!statusLine.startsWith("HTTP/1.")) {
            throw IOException("Invalid HTTP status line: $statusLine")
        }
        val firstSpace = statusLine.indexOf(' ')
        if (firstSpace < 0 || firstSpace + 4 > statusLine.length) {
            throw IOException("Malformed HTTP status line: $statusLine")
        }
        val statusCode = statusLine.substring(firstSpace + 1, firstSpace + 4).toIntOrNull()
            ?: throw IOException("Non-numeric HTTP status code: $statusLine")

        var contentLength: Int? = null
        var isChunked = false
        var connectionClose = statusLine.startsWith("HTTP/1.0")
        var headerCount = 0

        while (true) {
            val line = readAsciiLine(input)
                ?: throw EOFException("Unexpected EOF reading HTTP headers")
            if (line.isEmpty()) break
            if (++headerCount > MAX_HTTP_HEADERS) {
                throw IOException("Too many HTTP response headers")
            }
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
            val value = line.substring(colon + 1).trim()
            when (name) {
                "content-length" -> {
                    val parsed = value.toIntOrNull()
                        ?: throw IOException("Invalid Content-Length: $value")
                    if (parsed < 0 || parsed > MAX_DNS_RESPONSE_BYTES) {
                        throw IOException("Content-Length out of bounds: $parsed")
                    }
                    contentLength = parsed
                }
                "transfer-encoding" -> {
                    if (value.lowercase(Locale.ROOT).contains("chunked")) {
                        isChunked = true
                    }
                }
                "connection" -> {
                    if (value.lowercase(Locale.ROOT).contains("close")) {
                        connectionClose = true
                    }
                }
            }
        }

        val body: ByteArray
        val canKeepAlive: Boolean
        when {
            isChunked -> {
                body = readChunkedBody(input)
                canKeepAlive = !connectionClose
            }
            contentLength != null -> {
                body = readExactBytes(input, contentLength)
                canKeepAlive = !connectionClose
            }
            else -> {
                body = readUntilEof(input)
                canKeepAlive = false
            }
        }

        return HttpResponse(statusCode, body, canKeepAlive)
    }

    @Throws(IOException::class)
    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder(64)
        var prevWasCr = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (sb.isEmpty() && !prevWasCr) null else sb.toString()
            }
            if (b == '\n'.code) {
                return sb.toString()
            }
            if (prevWasCr) {
                sb.append('\r')
                prevWasCr = false
            }
            if (b == '\r'.code) {
                prevWasCr = true
            } else {
                if (sb.length >= MAX_HTTP_HEADER_LINE_LEN) {
                    throw IOException("HTTP header line exceeds $MAX_HTTP_HEADER_LINE_LEN bytes")
                }
                sb.append(b.toChar())
            }
        }
    }

    @Throws(IOException::class)
    private fun readExactBytes(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(out, offset, count - offset)
            if (read < 0) throw EOFException("Unexpected EOF after $offset/$count bytes")
            offset += read
        }
        return out
    }

    @Throws(IOException::class)
    private fun readChunkedBody(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream(512)
        while (true) {
            val sizeLine = readAsciiLine(input)
                ?: throw EOFException("Unexpected EOF reading chunk size")
            val semicolon = sizeLine.indexOf(';')
            val hexPart = (if (semicolon >= 0) sizeLine.substring(0, semicolon) else sizeLine).trim()
            val chunkSize = hexPart.toIntOrNull(16)
                ?: throw IOException("Invalid chunk size: $sizeLine")
            if (chunkSize < 0) {
                throw IOException("Negative chunk size: $chunkSize")
            }
            if (chunkSize == 0) {
                // Consume optional trailer headers until terminating empty line.
                var trailers = 0
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                    if (++trailers > MAX_HTTP_HEADERS) {
                        throw IOException("Too many chunk trailers")
                    }
                }
                return out.toByteArray()
            }
            if (out.size() + chunkSize > MAX_DNS_RESPONSE_BYTES) {
                throw IOException("Chunked DoH response exceeds $MAX_DNS_RESPONSE_BYTES bytes")
            }
            val chunk = readExactBytes(input, chunkSize)
            out.write(chunk)
            // Consume CRLF terminating the chunk payload.
            val crlf = readAsciiLine(input)
                ?: throw EOFException("Unexpected EOF after chunk data")
            if (crlf.isNotEmpty()) {
                throw IOException("Expected empty CRLF after chunk payload")
            }
        }
    }

    @Throws(IOException::class)
    private fun readUntilEof(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream(512)
        val buf = ByteArray(2048)
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            if (out.size() + read > MAX_DNS_RESPONSE_BYTES) {
                throw IOException("DoH response exceeds $MAX_DNS_RESPONSE_BYTES bytes")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun borrowPooledConnection(): PooledConnection? =
        borrowPooledConnectionFrom(idleConnections)

    private fun borrowPooledConnectionFrom(deque: ArrayDeque<PooledConnection>): PooledConnection? {
        val now = System.nanoTime()
        synchronized(poolLock) {
            while (deque.isNotEmpty()) {
                val conn = deque.removeFirst()
                if (conn.isUsable(now)) {
                    return conn
                }
                conn.closeQuietly()
            }
            return null
        }
    }

    private fun returnPooledConnection(conn: PooledConnection) {
        returnPooledConnectionTo(idleConnections, conn)
    }

    private fun returnPooledConnectionTo(deque: ArrayDeque<PooledConnection>, conn: PooledConnection) {
        if (!running.get()) {
            conn.closeQuietly()
            return
        }
        synchronized(poolLock) {
            if (!running.get() || deque.size >= MAX_IDLE_CONNECTIONS) {
                conn.closeQuietly()
                return
            }
            deque.addFirst(conn)
        }
    }

    private fun closeAllPooledConnections() {
        val toClose = mutableListOf<PooledConnection>()
        synchronized(poolLock) {
            while (idleConnections.isNotEmpty()) {
                toClose.add(idleConnections.removeFirst())
            }
            while (fallbackIdleConnections.isNotEmpty()) {
                toClose.add(fallbackIdleConnections.removeFirst())
            }
            while (aiIdleConnections.isNotEmpty()) {
                toClose.add(aiIdleConnections.removeFirst())
            }
            while (aiMalwDotIdleConnections.isNotEmpty()) {
                toClose.add(aiMalwDotIdleConnections.removeFirst())
            }
            while (aiCustomIdleConnections.isNotEmpty()) {
                toClose.add(aiCustomIdleConnections.removeFirst())
            }
        }
        for (conn in toClose) {
            conn.closeQuietly()
        }
    }

    private fun registerActiveSocket(socket: Socket) {
        synchronized(activeSocketsLock) {
            if (!running.get()) {
                try {
                    socket.close()
                } catch (_: Throwable) {
                }
                return
            }
            activeSockets.add(socket)
        }
    }

    private fun unregisterActiveSocket(socket: Socket) {
        synchronized(activeSocketsLock) {
            activeSockets.remove(socket)
        }
    }

    private fun closeAllActiveSockets() {
        val toClose = synchronized(activeSocketsLock) {
            val copy = activeSockets.toList()
            activeSockets.clear()
            copy
        }
        for (sock in toClose) {
            try {
                sock.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun resolveEndpoint(): EndpointConfig {
        val rawUrl = when {
            provider == DohProvider.CUSTOM -> customUrl?.trim().orEmpty()
            !customUrl.isNullOrBlank() -> customUrl.trim()
            else -> provider.url
        }
        require(rawUrl.isNotEmpty()) { "DoH URL must not be empty for provider $provider" }

        val uri = URI(rawUrl)
        require(uri.scheme.equals("https", ignoreCase = true)) {
            "DoH URL must use https scheme: $rawUrl"
        }
        val host = uri.host?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("DoH URL missing host: $rawUrl")
        val port = if (uri.port in 1..65535) uri.port else 443
        val rawPath = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/dns-query"
        val pathAndQuery = if (!uri.rawQuery.isNullOrEmpty()) "$rawPath?${uri.rawQuery}" else rawPath
        val hostHeader = if (port == 443) host else "$host:$port"

        val explicitIps = customBootstrapIps.map { it.trim() }.filter { it.isNotEmpty() }
        val targets = when {
            explicitIps.isNotEmpty() -> explicitIps
            provider != DohProvider.CUSTOM && provider.bootstrapIps.isNotEmpty() -> provider.bootstrapIps
            else -> listOf(host)
        }

        val sniHost = when {
            provider != DohProvider.CUSTOM && customUrl.isNullOrBlank() && provider.sniHost.isNotEmpty() -> provider.sniHost
            else -> host
        }

        return EndpointConfig(
            sniHost = sniHost,
            port = port,
            pathAndQuery = pathAndQuery,
            hostHeader = hostHeader,
            targets = targets,
        )
    }

    private fun buildTargetAddress(host: String, port: Int, viaSocks: Boolean): InetSocketAddress {
        val numeric = parseNumericAddress(host)
        if (numeric != null) {
            // Constructed from raw IP bytes: zero DNS lookup in JVM and ATYP=IPv4/IPv6 over SOCKS5.
            return InetSocketAddress(numeric, port)
        }
        return if (viaSocks) {
            // Unresolved: delegates hostname to SOCKS5 proxy (ATYP=DOMAINNAME) without local DNS.
            InetSocketAddress.createUnresolved(host, port)
        } else {
            InetSocketAddress(host, port)
        }
    }

    private fun parseNumericAddress(host: String): InetAddress? {
        val clean = host.trim().removePrefix("[").removeSuffix("]")
        parseIpv4Bytes(clean)?.let { return InetAddress.getByAddress(it) }
        if (isIpv6Literal(clean)) {
            return try {
                InetAddress.getByName(clean)
            } catch (_: Throwable) {
                null
            }
        }
        return null
    }

    private fun parseIpv4Bytes(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) return null
            val v = part.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        return bytes
    }

    private fun isIpv6Literal(host: String): Boolean {
        if (!host.contains(':')) return false
        return host.all { ch ->
            ch == ':' || ch == '.' || ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
        }
    }

    private fun isIpLiteral(host: String): Boolean {
        val clean = host.trim().removePrefix("[").removeSuffix("]")
        return parseIpv4Bytes(clean) != null || isIpv6Literal(clean)
    }

    private fun applySniHostName(sslSocket: SSLSocket, sniHost: String) {
        val sdkInt = try {
            Build.VERSION.SDK_INT
        } catch (_: Throwable) {
            0
        }
        // sdkInt == 0 indicates local JVM unit tests; Android API >= 24 provides SNIHostName.
        if (sdkInt == 0 || sdkInt >= Build.VERSION_CODES.N) {
            Api24SniHelper.apply(sslSocket, sniHost)
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private object Api24SniHelper {
        fun apply(sslSocket: SSLSocket, sniHost: String) {
            try {
                val params = sslSocket.sslParameters
                params.serverNames = listOf(SNIHostName(sniHost))
                params.endpointIdentificationAlgorithm = "HTTPS"
                sslSocket.sslParameters = params
            } catch (_: Throwable) {
                // Conscrypt already receives sniHost from SSLSocketFactory.createSocket(s, host, port, true).
            }
        }
    }

    private fun safeLogD(msg: String) {
        try {
            Log.d(TAG, msg)
        } catch (_: Throwable) {
        }
    }

    private fun safeLogW(msg: String) {
        try {
            Log.w(TAG, msg)
        } catch (_: Throwable) {
        }
    }
}
