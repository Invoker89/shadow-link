package com.shadow.linknet

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Локальный TCP-only SOCKS5-фасад перед `nova-proxy` / Xray.
 *
 * Зачем: `tun2proxy` умеет UDP только через SOCKS5 UDP ASSOCIATE, а на
 * практике выход через Nova/UDP не работает — QUIC-потоки висят до 10-секундного
 * таймаута, и YouTube не успевает перейти на TCP. Фасад пропускает CONNECT
 * без изменений, а UDP ASSOCIATE (и другие команды) отклоняет сразу ответом
 * `0x07 Command not supported`: приложение быстро получает отказ QUIC и идёт
 * по TCP, который через тот же прокси работает.
 *
 * DNS не страдает: `tun2proxy` в режиме Virtual DNS сам отвечает приложению,
 * а запрос к DNS-серверу наверх шлёт как TCP CONNECT через этот же фасад.
 */
class Socks5TcpOnlyFacade(private val upstreamPort: Int) : AutoCloseable {

    private val running = AtomicBoolean(false)
    private val sockets = CopyOnWriteArrayList<Socket>()
    @Volatile
    private var server: ServerSocket? = null

    val port: Int get() = server?.localPort ?: 0

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        return try {
            val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            server = socket
            thread(start = true, isDaemon = true, name = "SocksTcpFacadeAccept") {
                while (running.get()) {
                    val client = try {
                        socket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    sockets.add(client)
                    thread(start = true, isDaemon = true, name = "SocksTcpFacadeClient") {
                        handle(client)
                    }
                }
            }
            true
        } catch (_: Exception) {
            running.set(false)
            server = null
            false
        }
    }

    private fun handle(client: Socket) {
        var upstream: Socket? = null
        try {
            client.tcpNoDelay = true
            val cin = BufferedInputStream(client.getInputStream())
            val cout = client.getOutputStream()

            // Приветствие SOCKS5 от tun2proxy: версия, число методов, методы.
            if (cin.read() != 5) return
            val methodCount = cin.read()
            if (methodCount < 0) return
            val methods = ByteArray(methodCount)
            if (!readFully(cin, methods)) return
            cout.write(byteArrayOf(5, 0))
            cout.flush()

            val request = readAddressMessage(cin) ?: return
            val command = request[1].toInt() and 0xff
            if (command != 1) {
                // 0x07 Command not supported — в том числе для UDP ASSOCIATE.
                cout.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0))
                cout.flush()
                return
            }

            val up = Socket("127.0.0.1", upstreamPort)
            upstream = up
            sockets.add(up)
            up.tcpNoDelay = true
            val uin = BufferedInputStream(up.getInputStream())
            val uout = up.getOutputStream()

            // Рукопожатие с nova-proxy/Xray без пароля.
            uout.write(byteArrayOf(5, 1, 0))
            uout.flush()
            val uv = uin.read()
            val um = uin.read()
            if (uv != 5 || um != 0) {
                cout.write(byteArrayOf(5, 1, 0, 1, 0, 0, 0, 0, 0, 0))
                cout.flush()
                return
            }

            uout.write(request)
            uout.flush()
            val reply = readAddressMessage(uin) ?: return
            cout.write(reply)
            cout.flush()
            if ((reply[1].toInt() and 0xff) != 0) return

            val back = thread(start = true, isDaemon = true, name = "SocksTcpFacadeUp") {
                pipe(cin, uout)
                runCatching { up.shutdownOutput() }
            }
            pipe(uin, cout)
            runCatching { client.shutdownOutput() }
            runCatching { back.join(2_000L) }
        } catch (_: Exception) {
        } finally {
            runCatching { upstream?.close() }
            runCatching { client.close() }
            sockets.remove(client)
            upstream?.let { sockets.remove(it) }
        }
    }

    private fun pipe(input: InputStream, output: OutputStream) {
        try {
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                output.write(buffer, 0, read)
                output.flush()
            }
        } catch (_: Exception) {
        }
    }

    /** Читает VER, CMD/REP, RSV, ATYP и адрес с портом целиком. */
    private fun readAddressMessage(input: InputStream): ByteArray? {
        val header = ByteArray(4)
        if (!readFully(input, header)) return null
        if (header[0].toInt() != 5) return null
        val tailLength = when (header[3].toInt() and 0xff) {
            1 -> 4 + 2
            4 -> 16 + 2
            3 -> {
                val length = input.read()
                if (length < 0) return null
                val out = ByteArray(4 + 1 + length + 2)
                System.arraycopy(header, 0, out, 0, 4)
                out[4] = length.toByte()
                if (!readFully(input, out, 5, length + 2)) return null
                return out
            }
            else -> return null
        }
        val out = ByteArray(4 + tailLength)
        System.arraycopy(header, 0, out, 0, 4)
        if (!readFully(input, out, 4, tailLength)) return null
        return out
    }

    private fun readFully(input: InputStream, target: ByteArray): Boolean =
        readFully(input, target, 0, target.size)

    private fun readFully(input: InputStream, target: ByteArray, offset: Int, length: Int): Boolean {
        var done = 0
        while (done < length) {
            val read = input.read(target, offset + done, length - done)
            if (read < 0) return false
            done += read
        }
        return true
    }

    override fun close() {
        running.set(false)
        runCatching { server?.close() }
        server = null
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
    }
}
