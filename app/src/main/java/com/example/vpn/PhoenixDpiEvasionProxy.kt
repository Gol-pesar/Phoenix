package com.example.vpn

import android.os.Process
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
    private val multiProfileRace: Boolean = false,
    private val protectSocket: (Socket) -> Boolean,
    private val onLog: (LogLevel, String) -> Unit,
) {
    companion object {
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val RELAY_BUFFER_SIZE = 32 * 1024
        private const val IPTOS_LOWDELAY = 0x10

        private val RACE_PROFILES = listOf(
            Triple(DpiEvasionMode.FRAGMENT, 16, 0),
            Triple(DpiEvasionMode.STEALTH, 16, 0),
            Triple(DpiEvasionMode.FRAGMENT, 32, 0),
            Triple(DpiEvasionMode.STEALTH, 8, 1),
        )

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

            if (isTlsClientHello) {
                val recordLen = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
                if (recordLen in 40..(length - 5)) {
                    val sniRange = findTlsSniRange(data, 5, recordLen)
                    val splitPoint = if (sniRange != null) {
                        ((sniRange.first + sniRange.last) / 2).coerceIn(16, recordLen - 16)
                    } else {
                        (recordLen / 2).coerceIn(16, recordLen - 16)
                    }

                    if (mode == DpiEvasionMode.STEALTH) {
                        // RFC-valid TLS Record-Layer Split right across the SNI hostname:
                        // Dispatches in just 2 surgical packets (0ms added delay when jitterMs == 0)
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

                        // Send Record 1 immediately; optionally cut once near the end of SNI prefix
                        out.write(rec1, 0, rec1.size)
                        out.flush()
                        if (maxJitter > 0) sleepMicroJitter(maxJitter.coerceAtMost(2))
                        // Send Record 2 + any trailing bytes immediately at wire speed
                        out.write(rec2, 0, rec2.size)
                        val consumed = 5 + recordLen
                        if (length > consumed) {
                            out.write(data, consumed, length - consumed)
                        }
                        out.flush()
                        return
                    }

                    // Surgical FRAGMENT mode: slice ONLY across the SNI hostname (2-3 TCP segments total, 0ms sleep when jitter==0)
                    val absSniStart = (5 + (sniRange?.first ?: (splitPoint - 4).coerceAtLeast(8))).coerceIn(8, length - 4)
                    val absSniMid = (5 + splitPoint).coerceIn(absSniStart + 1, length - 1)
                    out.write(data, 0, absSniStart)
                    out.flush()
                    out.write(data, absSniStart, absSniMid - absSniStart)
                    out.flush()
                    if (maxJitter > 0) sleepMicroJitter(maxJitter.coerceAtMost(1))
                    out.write(data, absSniMid, length - absSniMid)
                    out.flush()
                    return
                }
            }

            // Non-TLS (HTTP Host header / OSSH): fast 4-cut header split with minimal delay
            writeTcpFragmented(out, data, length, frag, maxJitter.coerceAtMost(1), maxFragments = 4)
        }

        private fun findTlsSniRange(data: ByteArray, bodyStart: Int, bodyLen: Int): IntRange? {
            return runCatching {
                val end = bodyStart + bodyLen
                var pos = bodyStart + 4 + 2 + 32 // HandshakeHdr(4) + Version(2) + Random(32)
                if (pos >= end) return null
                val sessionIdLen = data[pos].toInt() and 0xFF
                pos += 1 + sessionIdLen
                if (pos + 2 > end) return null
                val cipherSuitesLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
                pos += 2 + cipherSuitesLen
                if (pos + 1 > end) return null
                val compLen = data[pos].toInt() and 0xFF
                pos += 1 + compLen
                if (pos + 2 > end) return null
                val extTotalLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
                pos += 2
                val extEnd = (pos + extTotalLen).coerceAtMost(end)
                while (pos + 4 <= extEnd) {
                    val extType = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
                    val extLen = ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
                    if (extType == 0x0000 && extLen > 6 && pos + 4 + extLen <= extEnd) {
                        // SNI hostname starts after extHdr(4) + listLen(2) + nameType(1) + nameLen(2) = 9 bytes
                        val hostStart = (pos + 9 - bodyStart).coerceIn(16, bodyLen - 16)
                        val hostEnd = (pos + 4 + extLen - bodyStart).coerceIn(hostStart + 1, bodyLen - 8)
                        return hostStart..hostEnd
                    }
                    pos += 4 + extLen
                }
                null
            }.getOrNull()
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
                    (fragSize / 2).coerceIn(4, 16).coerceAtMost(length - offset)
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
            Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
                    r.run()
                },
                "phoenix-dpi-proxy",
            ).apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY + 1
            }
        }
        pool = exec
        exec.execute { acceptLoop(server) }

        val profileDesc = if (multiProfileRace) {
            "mode=MULTI-RACE(FRAG16/STEALTH16/FRAG32/STEALTH8)"
        } else {
            "mode=${mode.name}, frag=${fragmentSize}B, jitter=${jitterMs}ms"
        }
        onLog(
            LogLevel.INFO,
            "[Anti-DPI] Engine active on 127.0.0.1:${server.localPort} ($profileDesc)",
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
        var tunnelEstablished = false
        try {
            client.tcpNoDelay = true
            runCatching { client.trafficClass = IPTOS_LOWDELAY }
            client.soTimeout = 8_000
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
            runCatching {
                remote.trafficClass = IPTOS_LOWDELAY
                remote.sendBufferSize = 65_536
                remote.receiveBufferSize = 131_072
            }
            remote.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)

            cout.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
            cout.flush()
            tunnelEstablished = true

            val connSeq = connectionsHandled.getAndIncrement()
            client.soTimeout = 0
            remote.soTimeout = 0

            relayWithDpiEvasion(client, cin, cout, remote, connSeq)
        } catch (_: Exception) {
            // Close client socket silently when a remote server IP is blocked/unreachable instead of
            // returning HTTP 502 Bad Gateway, which Psiphon misinterprets as an upstream proxy failure.
            if (!tunnelEstablished) {
                runCatching { client.close() }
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
        connSeq: Long,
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
                writeFirstPacketWithEvasion(rout, firstBuf, firstLen, connSeq)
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

    private fun writeFirstPacketWithEvasion(out: OutputStream, data: ByteArray, length: Int, connSeq: Long) {
        val (effMode, effFrag, effJitter) = if (multiProfileRace) {
            RACE_PROFILES[(connSeq % RACE_PROFILES.size).toInt()]
        } else {
            Triple(mode, fragmentSize, jitterMs)
        }
        Companion.writeFirstPacketWithEvasion(
            out = out,
            data = data,
            length = length,
            mode = effMode,
            fragmentSize = effFrag,
            jitterMs = effJitter,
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
