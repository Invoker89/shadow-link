package io.github.romanvht.byedpi.utility

import android.content.Context
import android.net.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Проверка QUIC (UDP/443) через локальный SOCKS5-прокси ciadpi или напрямую.
 *
 * Отправляет реальный QUIC Initial из blob-ассета и ждёт ответ сервера.
 * Синтетический Version Negotiation (version = 0, который ciadpi шлёт при
 * `--drop-quic` для отката клиента на TCP) успехом НЕ считается: для
 * «QUIC обходится» нужен настоящий ответ QUIC-сервера.
 */
object QuicProbe {
    data class Result(
        val ok: Boolean,
        val versionNegotiation: Boolean,
        val latencyMs: Long,
        val detail: String? = null,
    )

    private const val DEFAULT_TARGET_HOST = "www.google.com"
    private const val DEFAULT_TARGET_PORT = 443
    private const val DEFAULT_BLOB_ASSET = "blobs/quic_initial_www_google_com_2.bin"
    private const val SOCKS5_VERSION = 0x05
    private const val SOCKS5_CMD_UDP_ASSOCIATE = 0x03
    private const val SOCKS5_ATYP_IPV4 = 0x01
    private const val SOCKS5_ATYP_DOMAIN = 0x03
    private const val SOCKS5_ATYP_IPV6 = 0x04

    suspend fun probeViaSocks(
        context: Context,
        proxyHost: String,
        proxyPort: Int,
        timeoutMs: Int = 1800,
    ): Result = withContext(Dispatchers.IO) {
        val blob = loadDefaultBlob(context)
            ?: return@withContext Result(false, false, 0L, "blob_missing")
        val startedAt = System.nanoTime()
        try {
            Socket().use { tcp ->
                tcp.tcpNoDelay = true
                tcp.connect(InetSocketAddress(proxyHost, proxyPort), timeoutMs)
                tcp.soTimeout = timeoutMs
                val input = tcp.getInputStream()
                val output = tcp.getOutputStream()

                // Приветствие SOCKS5: только метод «без аутентификации».
                output.write(byteArrayOf(SOCKS5_VERSION.toByte(), 0x01, 0x00))
                output.flush()
                val greeting = readFully(input, 2)
                if ((greeting[0].toInt() and 0xff) != SOCKS5_VERSION || greeting[1].toInt() != 0) {
                    return@withContext Result(false, false, elapsedMs(startedAt), "greeting")
                }

                // UDP ASSOCIATE на 0.0.0.0:0 — прокси вернёт свой UDP-relay.
                output.write(
                    byteArrayOf(
                        SOCKS5_VERSION.toByte(),
                        SOCKS5_CMD_UDP_ASSOCIATE.toByte(),
                        0x00,
                        SOCKS5_ATYP_IPV4.toByte(),
                        0x00, 0x00, 0x00, 0x00,
                        0x00, 0x00,
                    )
                )
                output.flush()
                val head = readFully(input, 4)
                if ((head[0].toInt() and 0xff) != SOCKS5_VERSION || head[1].toInt() != 0) {
                    return@withContext Result(false, false, elapsedMs(startedAt), "udp_associate")
                }
                val atyp = head[3].toInt() and 0xff
                val relayBytes = when (atyp) {
                    SOCKS5_ATYP_IPV4 -> readFully(input, 4)
                    SOCKS5_ATYP_IPV6 -> readFully(input, 16)
                    SOCKS5_ATYP_DOMAIN -> {
                        val len = input.read()
                        if (len <= 0) return@withContext Result(false, false, elapsedMs(startedAt), "relay_domain")
                        readFully(input, len)
                    }
                    else -> return@withContext Result(false, false, elapsedMs(startedAt), "relay_atyp")
                }
                val portBytes = readFully(input, 2)
                val relayPort = ((portBytes[0].toInt() and 0xff) shl 8) or (portBytes[1].toInt() and 0xff)
                if (relayPort !in 1..65535) {
                    return@withContext Result(false, false, elapsedMs(startedAt), "relay_port")
                }
                val relayHost = if (atyp == SOCKS5_ATYP_DOMAIN) {
                    // Доменное имя relay-адреса на практике не встречается; шлём на сам прокси.
                    proxyHost
                } else {
                    val raw = InetAddress.getByAddress(relayBytes)
                    if (raw.isAnyLocalAddress) proxyHost else raw.hostAddress ?: proxyHost
                }

                val payload = buildSocksUdpRequest(DEFAULT_TARGET_HOST, DEFAULT_TARGET_PORT, blob)
                DatagramSocket().use { udp ->
                    udp.soTimeout = timeoutMs
                    udp.connect(InetSocketAddress(relayHost, relayPort))
                    udp.send(DatagramPacket(payload, payload.size))
                    val buffer = ByteArray(4096)
                    val response = DatagramPacket(buffer, buffer.size)
                    udp.receive(response)
                    val datagram = buffer.copyOfRange(0, response.length)
                    val quicPayload = parseSocksUdpReply(datagram)
                        ?: return@withContext Result(false, false, elapsedMs(startedAt), "udp_reply_parse")
                    classify(quicPayload, elapsedMs(startedAt))
                }
            }
        } catch (e: Exception) {
            Result(false, false, elapsedMs(startedAt), e.javaClass.simpleName)
        }
    }

    suspend fun probeDirect(
        context: Context,
        targetHost: String,
        targetIp: String,
        timeoutMs: Int = 2000,
    ): Result = withContext(Dispatchers.IO) {
        probeDatagram(context, targetIp, timeoutMs, network = null)
    }

    /**
     * QUIC-проба, привязанная к конкретной сети Android (например, к VPN-сети
     * Link NET). Нужна диагностике, чтобы не гадать, куда ушёл UDP-датаграм:
     * в туннель или в обход него.
     */
    suspend fun probeViaNetwork(
        context: Context,
        network: Network,
        targetHost: String,
        targetIp: String,
        timeoutMs: Int = 2500,
    ): Result = withContext(Dispatchers.IO) {
        probeDatagram(context, targetIp, timeoutMs, network)
    }

    private fun probeDatagram(
        context: Context,
        targetIp: String,
        timeoutMs: Int,
        network: Network?,
    ): Result {
        val blob = loadDefaultBlob(context)
            ?: return Result(false, false, 0L, "blob_missing")
        val startedAt = System.nanoTime()
        return try {
            DatagramSocket().use { udp ->
                if (network != null) network.bindSocket(udp)
                udp.soTimeout = timeoutMs
                udp.connect(InetSocketAddress(targetIp, DEFAULT_TARGET_PORT))
                udp.send(DatagramPacket(blob, blob.size))
                val buffer = ByteArray(4096)
                val response = DatagramPacket(buffer, buffer.size)
                udp.receive(response)
                classify(buffer.copyOfRange(0, response.length), elapsedMs(startedAt))
            }
        } catch (e: Exception) {
            Result(false, false, elapsedMs(startedAt), e.javaClass.simpleName)
        }
    }

    private fun loadDefaultBlob(context: Context): ByteArray? = runCatching {
        context.assets.open(DEFAULT_BLOB_ASSET).use { it.readBytes() }
    }.getOrNull()

    private fun classify(payload: ByteArray, latencyMs: Long): Result {
        if (payload.size < 5) return Result(false, false, latencyMs, "short_reply")
        val first = payload[0].toInt() and 0xff
        val version = ((payload[1].toInt() and 0xff) shl 24) or
            ((payload[2].toInt() and 0xff) shl 16) or
            ((payload[3].toInt() and 0xff) shl 8) or
            (payload[4].toInt() and 0xff)
        if ((first and 0x80) != 0 && version == 0) {
            // Version Negotiation: либо наш --drop-quic, либо сервер не принял версию.
            return Result(false, true, latencyMs, "version_negotiation")
        }
        return Result(true, false, latencyMs, null)
    }

    private fun buildSocksUdpRequest(host: String, port: Int, payload: ByteArray): ByteArray {
        val hostBytes = host.toByteArray(Charsets.US_ASCII)
        val out = ByteArray(7 + hostBytes.size + payload.size)
        out[0] = 0x00
        out[1] = 0x00
        out[2] = 0x00
        out[3] = SOCKS5_ATYP_DOMAIN.toByte()
        out[4] = hostBytes.size.toByte()
        System.arraycopy(hostBytes, 0, out, 5, hostBytes.size)
        val portOffset = 5 + hostBytes.size
        out[portOffset] = ((port shr 8) and 0xff).toByte()
        out[portOffset + 1] = (port and 0xff).toByte()
        System.arraycopy(payload, 0, out, portOffset + 2, payload.size)
        return out
    }

    private fun parseSocksUdpReply(data: ByteArray): ByteArray? {
        if (data.size < 5) return null
        val atyp = data[3].toInt() and 0xff
        val offset = when (atyp) {
            SOCKS5_ATYP_IPV4 -> 4 + 4 + 2
            SOCKS5_ATYP_IPV6 -> 4 + 16 + 2
            SOCKS5_ATYP_DOMAIN -> {
                val len = data[4].toInt() and 0xff
                4 + 1 + len + 2
            }
            else -> return null
        }
        if (offset > data.size) return null
        return data.copyOfRange(offset, data.size)
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(out, offset, count - offset)
            if (read < 0) throw IOException("Unexpected end of stream")
            offset += read
        }
        return out
    }

    private fun elapsedMs(startedAt: Long): Long =
        (System.nanoTime() - startedAt) / 1_000_000L
}
