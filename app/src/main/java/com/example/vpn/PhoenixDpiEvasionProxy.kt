package com.example.vpn

import com.example.model.DpiEvasionMode
import com.example.model.LogLevel
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Local loopback HTTP CONNECT Anti-DPI Evasion Proxy running inside `:vpn`.
 *
 * When enabled (and no external user Upstream Proxy is configured), Psiphon Core connects
 * through `http://127.0.0.1:<port>` and every outbound TLS/HTTP handshake socket is:
 *  1) Protected via `VpnService.protect()` so it always bypasses the Android TUN.
 *  2) In FRAGMENT mode: splits the initial TLS ClientHello / HTTP header into tiny TCP
 *     segments (`fragmentSize` bytes, TCP_NODELAY) with randomized micro-jitter (`jitterMs`)
 *     so DPI inspection engines fail to reassemble the SNI or Host header.
 *  3) In STEALTH mode: performs RFC-valid **TLS Record-Layer Splitting** right across the
 *     ClientHello SNI region (splitting 1 TLS Handshake record into 2 valid TLS Handshake
 *     records) PLUS TCP-level fragmentation and micro-jitter.
 *  4) After the first handshake chunk is dispatched, relays at full wire speed (32 KB buffer).
 */
class PhoenixDpiEvasionProxy(
    private val mode: DpiEvasionMode,
    private val fragmentSize: Int,
    private val jitterMs: Int,
    private val protectSocket: (Socket) -> Boolean,
    private val onLog: (LogLevel, String) -> Unit,
) {
    companion object {
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val RELAY_BUFFER_SIZE = 32 * 1024

        fun writeFirstPacketWithEvasion(
            out: OutputStream,
            data: ByteArray,
            length: Int,
            mode: DpiEvasionMode,
            fragmentSize: Int,
            jitterMs: Int,
        ) {
            if (mode == DpiEvasionMode.OFF) {
                out.write(data, 0, length)
                out.flush()
                return
            }

            val frag = fragmentSize.coerceIn(4, 64)
            val maxJitter = jitterMs.coerceIn(0, 15)

            // Check if this is a TLS Handshake ClientHello record:
            // Byte 0 = 0x16 (Handshake), Byte 1 = 0x03 (TLS 1.x), Byte 5 = 0x01 (ClientHello)
            val isTlsClientHello = length >= 48 &&
                data[0] == 0x16.toByte() &&
                data[1] == 0x03.toByte() &&
                data[5] == 0x01.toByte()

            if (mode == DpiEvasionMode.STEALTH && isTlsClientHello) {
                val recordLen = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
                if (recordLen in 40..(length - 5)) {
                    // RFC-valid TLS Record-Layer Split right across the SNI/extensions boundary
                    val splitPoint = findTlsSniSplitOffset(data, 5, recordLen).coerceIn(16, recordLen - 16)
                    val part2Len = recordLen - splitPoint

                    val rec1 = ByteArray(5 + splitPoint)
                    rec1[0] = data[0]
                    rec1[1] = data[1]
                    rec1[2] = data[2]
                    rec1[3] = ((splitPoint ushr 8) and 0xFF).toByte()
                    rec1[4] = (splitPoint and 0xFF).toByte()
                    System.arraycopy(data, 5, rec1, 5, splitPoint)

                    val rec2 = ByteArray(5 + part2Len)
                    rec2[0] = data[0]
                    rec2[1] = data[1]
                    rec2[2] = data[2]
                    rec2[3] = ((part2Len ushr 8) and 0xFF).toByte()
                    rec2[4] = (part2Len and 0xFF).toByte()
                    System.arraycopy(data, 5 + splitPoint, rec2, 5, part2Len)

                    // Fragment both TLS records at the TCP layer with micro-jitter
                    writeTcpFragmented(out, rec1, rec1.size, frag, maxJitter, maxFragments = 12)
                    if (maxJitter > 0) sleepMicroJitter(maxJitter)
                    writeTcpFragmented(out, rec2, rec2.size, frag, maxJitter, maxFragments = 12)

                    // Any trailing bytes after the ClientHello record
                    val consumed = 5 + recordLen
                    if (length > consumed) {
                        out.write(data, consumed, length - consumed)
                        out.flush()
                    }
                    return
                }
            }

            // Standard FRAGMENT mode (or HTTP/non-TLS handshake): fragment initial header bytes
            writeTcpFragmented(out, data, length, frag, maxJitter, maxFragments = 16)
        }

        private fun findTlsSniSplitOffset(data: ByteArray, bodyStart: Int, bodyLen: Int): Int {
            val fallback = (bodyLen / 2).coerceIn(24, (bodyLen - 16).coerceAtLeast(24))
            return runCatching {
                val end = bodyStart + bodyLen
                var pos = bodyStart + 4 + 2 + 32 // HandshakeHdr(4) + Version(2) + Random(32)
                if (pos >= end) return fallback
                val sessionIdLen = data[pos].toInt() and 0xFF
                pos += 1 + sessionIdLen
                if (pos + 2 > end) return fallback
                val cipherSuitesLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
                pos += 2 + cipherSuitesLen
                if (pos + 1 > end) return fallback
                val compLen = data[pos].toInt() and 0xFF
                pos += 1 + compLen
                if (pos + 2 > end) return fallback
                val extTotalLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
                pos += 2
                val extEnd = (pos + extTotalLen).coerceAtMost(end)
                while (pos + 4 <= extEnd) {
                    val extType = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
                    val extLen = ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
                    if (extType == 0x0000 && extLen > 6 && pos + 4 + extLen <= extEnd) {
                        val sniMid = (pos + 4 + extLen / 2) - bodyStart
                        if (sniMid in 16..(bodyLen - 16)) return sniMid
                    }
                    pos += 4 + extLen
                }
                fallback
            }.getOrDefault(fallback)
        }

        private fun writeTcpFragmented(
            out: OutputStream,
            data: ByteArray,
            length: Int,
            fragSize: Int,
            maxJitterMs: Int,
            maxFragments: Int,
        ) {
            var offset = 0
            var count = 0
            while (offset < length && count < maxFragments) {
                val step = if (count == 0) {
                    (fragSize / 2).coerceIn(3, 12).coerceAtMost(length - offset)
                } else {
                    val jitteredSize = (fragSize + Random.nextInt(-2, 4)).coerceAtLeast(4)
                    jitteredSize.coerceAtMost(length - offset)
                }
                out.write(data, offset, step)
                out.flush()
                offset += step
                count++
                if (offset < length && maxJitterMs > 0) {
                    sleepMicroJitter(maxJitterMs)
                }
            }
            if (offset < length) {
                out.write(data, offset, length - offset)
                out.flush()
            }
        }

        private fun sleepMicroJitter(maxJitterMs: Int) {
            val delay = Random.nextInt(1, maxJitterMs.coerceAtLeast(1) + 1).toLong()
            try {
                Thread.sleep(delay)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private val running = AtomicBoolean(false)
    private val connectionsHandled = AtomicLong(0L)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var pool: ExecutorService? = null

    fun start(): Int {
        if (mode == DpiEvasionMode.OFF) return 0
        if (!running.compareAndSet(false, true)) {
            return serverSocket?.localPort ?: 0
        }

        val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 128)
        }
        serverSocket = server

        val exec = Executors.newCachedThreadPool { r ->
            Thread(r, "phoenix-dpi-proxy").apply { isDaemon = true }
        }
        pool = exec
        exec.execute { acceptLoop(server) }

        onLog(
            LogLevel.INFO,
            "[Anti-DPI] Engine active on 127.0.0.1:${server.localPort} (mode=${mode.name}, frag=${fragmentSize}B, jitter=${jitterMs}ms)",
        )
        return server.localPort
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { pool?.shutdownNow() }
        pool = null
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running.get() && !server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: Exception) {
                break
            }
            val exec = pool
            if (!running.get() || exec == null || exec.isShutdown) {
                runCatching { client.close() }
                break
            }
            exec.execute { handleConnectClient(client) }
        }
    }

    private fun handleConnectClient(client: Socket) {
        var remote: Socket? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = 12_000
            val cin = BufferedInputStream(client.getInputStream(), 8192)
            val cout = client.getOutputStream()

            val requestLine = readAsciiLine(cin) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2 || !parts[0].equals("CONNECT", ignoreCase = true)) {
                cout.write("HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                cout.flush()
                return
            }

            // Drain HTTP headers
            while (true) {
                val line = readAsciiLine(cin) ?: break
                if (line.isEmpty()) break
            }

            val (host, port) = splitHostPort(parts[1], 443)
            if (host.isBlank() || port !in 1..65535) return

            remote = Socket()
            protectSocket(remote)
            remote.tcpNoDelay = true
            remote.keepAlive = true
            remote.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)

            cout.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
            cout.flush()

            connectionsHandled.incrementAndGet()
            client.soTimeout = 0
            remote.soTimeout = 0

            relayWithDpiEvasion(client, cin, cout, remote)
        } catch (_: Exception) {
            runCatching {
                client.getOutputStream().write(
                    "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII),
                )
                client.getOutputStream().flush()
            }
        } finally {
            runCatching { remote?.close() }
            runCatching { client.close() }
        }
    }

    private fun relayWithDpiEvasion(
        client: Socket,
        cin: InputStream,
        cout: OutputStream,
        remote: Socket,
    ) {
        val exec = pool ?: return
        val rout = remote.getOutputStream()
        val rin = remote.getInputStream()

        val downFuture = exec.submit {
            val buf = ByteArray(RELAY_BUFFER_SIZE)
            try {
                while (running.get()) {
                    val n = rin.read(buf)
                    if (n <= 0) break
                    cout.write(buf, 0, n)
                    cout.flush()
                }
            } catch (_: Exception) {
                // Closed
            } finally {
                runCatching { client.shutdownOutput() }
            }
        }

        try {
            val firstBuf = ByteArray(RELAY_BUFFER_SIZE)
            val firstLen = cin.read(firstBuf)
            if (firstLen > 0) {
                writeFirstPacketWithEvasion(rout, firstBuf, firstLen)
            }

            if (firstLen > 0) {
                val buf = ByteArray(RELAY_BUFFER_SIZE)
                while (running.get()) {
                    val n = cin.read(buf)
                    if (n <= 0) break
                    rout.write(buf, 0, n)
                    rout.flush()
                }
            }
        } catch (_: Exception) {
            // Closed
        } finally {
            runCatching { remote.shutdownOutput() }
            runCatching { downFuture.get(1_500L, java.util.concurrent.TimeUnit.MILLISECONDS) }
            downFuture.cancel(true)
        }
    }

    private fun writeFirstPacketWithEvasion(out: OutputStream, data: ByteArray, length: Int) {
        Companion.writeFirstPacketWithEvasion(
            out = out,
            data = data,
            length = length,
            mode = mode,
            fragmentSize = fragmentSize,
            jitterMs = jitterMs,
        )
    }

    private fun splitHostPort(authority: String, defaultPort: Int): Pair<String, Int> {
        val trimmed = authority.trim()
        if (trimmed.startsWith("[")) {
            val end = trimmed.indexOf(']')
            if (end > 1) {
                val host = trimmed.substring(1, end)
                val port = trimmed.substring(end + 1).removePrefix(":").toIntOrNull() ?: defaultPort
                return host to port
            }
        }
        val colon = trimmed.lastIndexOf(':')
        return if (colon > 0) {
            trimmed.substring(0, colon) to (trimmed.substring(colon + 1).toIntOrNull() ?: defaultPort)
        } else {
            trimmed to defaultPort
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder(128)
        var got = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (got) sb.toString() else null
            got = true
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 4096) break
        }
        return sb.toString()
    }
}
