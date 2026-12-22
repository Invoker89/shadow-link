package io.github.romanvht.byedpi.utility

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Замер задержки DNS-сервера: шлёт обычный UDP DNS-запрос (A) на 53-й порт
 * и возвращает лучший (минимальный) RTT в миллисекундах, либо null при отсутствии ответа.
 */
object DnsPingTester {
    private const val DEFAULT_HOST = "www.google.com"

    fun measure(
        ip: String,
        host: String = DEFAULT_HOST,
        timeoutMs: Int = 1500,
        attempts: Int = 2,
    ): Long? {
        val server = try {
            InetAddress.getByName(ip.trim())
        } catch (_: Exception) {
            return null
        }
        var best: Long? = null
        repeat(attempts.coerceAtLeast(1)) {
            val rtt = singleQuery(server, host, timeoutMs)
            if (rtt != null && (best == null || rtt < best!!)) best = rtt
        }
        return best
    }

    private fun singleQuery(server: InetAddress, host: String, timeoutMs: Int): Long? {
        val id = (System.nanoTime() and 0xFFFF).toInt()
        val query = buildQuery(id, host)
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket()
            socket.soTimeout = timeoutMs
            val request = DatagramPacket(query, query.size, server, 53)
            val start = System.nanoTime()
            socket.send(request)
            val buffer = ByteArray(512)
            val response = DatagramPacket(buffer, buffer.size)
            socket.receive(response)
            val elapsedMs = (System.nanoTime() - start) / 1_000_000L
            if (response.length >= 12) {
                val respId = ((buffer[0].toInt() and 0xFF) shl 8) or (buffer[1].toInt() and 0xFF)
                if (respId == id) elapsedMs else null
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun buildQuery(id: Int, host: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((id shr 8) and 0xFF)
        out.write(id and 0xFF)
        out.write(0x01) // RD
        out.write(0x00)
        out.write(0x00); out.write(0x01) // QDCOUNT = 1
        out.write(0x00); out.write(0x00) // ANCOUNT
        out.write(0x00); out.write(0x00) // NSCOUNT
        out.write(0x00); out.write(0x00) // ARCOUNT
        for (label in host.split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00)
        out.write(0x00); out.write(0x01) // QTYPE = A
        out.write(0x00); out.write(0x01) // QCLASS = IN
        return out.toByteArray()
    }
}
