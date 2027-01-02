package com.example.vpn

import android.os.Process
import com.example.model.DpiEvasionMode
import com.example.model.LogLevel
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

/**
 * Local loopback HTTP CONNECT Anti-DPI Evasion Proxy running inside `:vpn`.
 *
 * When enabled (and no external user Upstream Proxy is configured), Psiphon Core connects
 * through `http://127.0.0.1:<port>` and every outbound TLS/HTTP/OSSH handshake socket is:
 *  1) Protected via `VpnService.protect()` so it always bypasses the Android TUN.
 *  2) FRAGMENT: Surgical SNI TCP segmentation (zero-jitter fast path).
 *  3) STEALTH: RFC-valid TLS Record-Layer Splitting across the ClientHello SNI boundary.
 *  4) ANF (Adaptive Nested Fragmentation): Measures real per-connection TCP RTT
 *     (<50ms→1B, <150ms→2B, <300ms→4B, ≥300ms→8B) and performs nested TLS Record-Layer
 *     splitting + adaptive TCP micro-fragmentation + controlled 1–5ms random jitter.
 *  5) TSFI (Traffic Morphing via Synthetic Flow Injection): Launches 2 lightweight
 *     carrier-protected HTTPS Noise Flows to permitted web hosts, shapes outbound TCP
 *     segments along a real web packet-size distribution (byte-safe without corrupting
 *     TLS/SSH streams), and applies natural browser burst-idle timing morphing.
 *  6) ANF_TSFI Hybrid: Combines ANF nested RTT-adaptive handshake evasion with TSFI
 *     statistical traffic morphing & live HTTPS Noise Flows.
 *  7) In Auto Mode (`multiProfileRace = true`), each outbound Psiphon dial worker rotates
 *     across all 6 live evasion profiles simultaneously to win fastest on any ISP.
 */
class PhoenixDpiEvasionProxy(
    private val mode: DpiEvasionMode,
    private val fragmentSize: Int,
    private val jitterMs: Int,
    private val multiProfileRace: Boolean = false,
    private val customDnsResolvers: List<String> = emptyList(),
    private val protectDatagram: ((java.net.DatagramSocket) -> Boolean)? = null,
    private val protectSocket: (Socket) -> Boolean,
    private val onLog: (LogLevel, String) -> Unit,
) {
    companion object {
        private const val CONNECT_TIMEOUT_MS = 6_500
        private const val NOISE_CONNECT_TIMEOUT_MS = 3_500
        private const val RELAY_BUFFER_SIZE = 32 * 1024
        private const val IPTOS_LOWDELAY = 0x10
        private const val TSFI_MORPH_FRAME_WINDOW = 16
        private const val ANF_MAX_NESTED_SLICES = 10

        private val ANF_DSCP_CLASSES = intArrayOf(0x10, 0x00, 0x18, 0x28)

        // High-potency 4-profile race tuned for Iranian mobile/fixed DPI + Anti-Sanction SNI proxies:
        // Includes both tight cellular-paced splits (STEALTH/FRAGMENT/ANF) and a clean 16B 2-split.
        private val RACE_PROFILES = listOf(
            Triple(DpiEvasionMode.STEALTH, 4, 3),
            Triple(DpiEvasionMode.FRAGMENT, 4, 3),
            Triple(DpiEvasionMode.ANF, 2, 2),
            Triple(DpiEvasionMode.FRAGMENT, 16, 2),
        )

        // Realistic browser web packet-size distribution (weights: 5/10/15/20/30/20%)
        private val WEB_SIZE_DIST: IntArray = buildList {
            repeat(5) { add(64) }
            repeat(10) { add(128) }
            repeat(15) { add(256) }
            repeat(20) { add(512) }
            repeat(30) { add(1024) }
            repeat(20) { add(1400) }
        }.toIntArray()

        // High-availability permitted domestic web hosts for TSFI concurrent statistical cover traffic
        private val TSFI_NOISE_TARGETS = listOf(
            "www.aparat.com",
            "www.digikala.com",
            "www.varzesh3.com",
            "www.namnak.com",
            "www.shaparak.ir",
        )

        private val TSFI_USER_AGENTS = listOf(
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
            "Mozilla/5.0 (Linux; Android 13; SM-S918B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Mobile Safari/537.36",
            "Mozilla/5.0 (Android 14; Mobile; rv:127.0) Gecko/127.0 Firefox/127.0",
        )

        fun computeAnfChunkSize(rttMs: Long): Int = when {
            rttMs < 50L -> 1
            rttMs < 150L -> 2
            rttMs < 300L -> 4
            else -> 8
        }

        fun writeFirstPacketWithEvasion(
            out: OutputStream,
            data: ByteArray,
            length: Int,
            mode: DpiEvasionMode,
            fragmentSize: Int,
            jitterMs: Int,
            connectRttMs: Long = 100L,
        ) {
            if (mode == DpiEvasionMode.OFF) {
                out.write(data, 0, length)
                out.flush()
                return
            }

            if (mode == DpiEvasionMode.ANF || mode == DpiEvasionMode.ANF_TSFI) {
                writeAnfFirstPacket(
                    out = out,
                    data = data,
                    length = length,
                    connectRttMs = connectRttMs,
                    maxJitterMs = jitterMs.coerceIn(1, 5),
                )
                return
            }

            if (mode == DpiEvasionMode.TSFI) {
                writeTsfiFirstPacket(out = out, data = data, length = length)
                return
            }

            val frag = fragmentSize.coerceIn(2, 32)
            // Enforce cellular-safe minimum pacing (2ms) so LTE/5G baseband modems do not coalesce
            // back-to-back TCP segments into a single IP frame visible to stateful DPI.
            val pacingMs = jitterMs.coerceIn(2, 12)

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
                        // Aggressive RFC-valid TLS Record-Layer Split (3-4 separate TLS records + paced flushes):
                        // Record 1 carries only the first 2-4 bytes of ClientHello (defeats first-record JA3/SNI DPI),
                        // followed by 1-2 cuts directly inside the SNI hostname, then the tail record.
                        val sniStart = (sniRange?.first ?: (splitPoint - 6).coerceAtLeast(10)).coerceIn(8, recordLen - 8)
                        val sniEnd = (sniRange?.last ?: (splitPoint + 6).coerceAtMost(recordLen - 4)).coerceIn(sniStart + 2, recordLen - 1)
                        val cuts = mutableListOf<Int>()
                        val firstCut = Random.nextInt(2, 6).coerceIn(2, (sniStart - 2).coerceAtLeast(2))
                        cuts.add(firstCut)
                        val sniCut1 = (sniStart + 2).coerceIn(firstCut + 2, recordLen - 4)
                        cuts.add(sniCut1)
                        val sniCut2 = (sniCut1 + frag.coerceIn(3, 8)).coerceAtMost(sniEnd)
                        if (sniCut2 > sniCut1 + 1 && sniCut2 < recordLen - 2) {
                            cuts.add(sniCut2)
                        }
                        var cursor = 0
                        for (cut in cuts) {
                            val chunkLen = cut - cursor
                            if (chunkLen > 0) {
                                val rec = buildTlsHandshakeRecord(data, 5 + cursor, chunkLen)
                                out.write(rec, 0, rec.size)
                                out.flush()
                                sleepPaced(pacingMs)
                                cursor = cut
                            }
                        }
                        val tailLen = recordLen - cursor
                        if (tailLen > 0) {
                            val tailRec = buildTlsHandshakeRecord(data, 5 + cursor, tailLen)
                            out.write(tailRec, 0, tailRec.size)
                        }
                        val consumed = 5 + recordLen
                        if (length > consumed) {
                            out.write(data, consumed, length - consumed)
                        }
                        out.flush()
                        return
                    }

                    // Surgical FRAGMENT mode:
                    // 1) Tiny 2-3B cut inside the 5-byte TLS record header (breaks TLS magic-byte DPI classifiers)
                    // 2) Prefix up to inside the SNI hostname
                    // 3) Tight paced micro-slices across the SNI hostname
                    val headerCut = Random.nextInt(2, 4).coerceAtMost(length - 4)
                    val absSniStart = (5 + (sniRange?.first ?: (splitPoint - 4).coerceAtLeast(8))).coerceIn(headerCut + 4, length - 4)
                    val absSniEnd = (5 + (sniRange?.last ?: (splitPoint + 6).coerceAtMost(recordLen - 2))).coerceIn(absSniStart + 2, length - 1)
                    out.write(data, 0, headerCut)
                    out.flush()
                    sleepPaced(pacingMs)

                    val midFirstSni = (absSniStart + 2).coerceAtMost(absSniEnd)
                    out.write(data, headerCut, midFirstSni - headerCut)
                    out.flush()
                    sleepPaced(pacingMs)

                    var pos = midFirstSni
                    var sniPieces = 0
                    val sniStep = frag.coerceIn(2, 8)
                    while (pos < absSniEnd && sniPieces < 4) {
                        val step = minOf(sniStep, absSniEnd - pos).coerceAtLeast(1)
                        out.write(data, pos, step)
                        out.flush()
                        sleepPaced(pacingMs)
                        pos += step
                        sniPieces++
                    }
                    if (pos < length) {
                        out.write(data, pos, length - pos)
                        out.flush()
                    }
                    return
                }
            }

            // Plaintext HTTP (FRONTED-MEEK-HTTP-OSSH / UNFRONTED-MEEK-OSSH): slice directly across the Host: header
            val httpHostRange = findHttpHostValueRange(data, length)
            if (httpHostRange != null) {
                val cut1 = (httpHostRange.first + 2).coerceIn(4, length - 2)
                out.write(data, 0, cut1)
                out.flush()
                sleepPaced(pacingMs)
                var pos = cut1
                var hostPieces = 0
                val stepSize = frag.coerceIn(2, 6)
                while (pos < httpHostRange.last && hostPieces < 4) {
                    val step = minOf(stepSize, httpHostRange.last - pos).coerceAtLeast(1)
                    out.write(data, pos, step)
                    out.flush()
                    sleepPaced(pacingMs)
                    pos += step
                    hostPieces++
                }
                if (pos < length) {
                    out.write(data, pos, length - pos)
                    out.flush()
                }
                return
            }

            // Binary OSSH / SSH opening handshake: tiny 3-6B opening segment + paced small slices
            // to break OSSH first-packet entropy and length classifiers.
            writeTcpFragmented(out, data, length, frag.coerceIn(4, 12), pacingMs, maxFragments = 5)
        }

        /**
         * ANF (Adaptive Nested Fragmentation):
         * 1) Adapts slice size to live measured per-connection RTT (<50ms→1B, <150ms→2B, <300ms→4B, ≥300ms→8B).
         * 2) For TLS ClientHello: outer RFC-valid TLS Record-Layer Split across the SNI hostname,
         *    nested with adaptive TCP micro-slices around the SNI boundary + 1–5ms random timing jitter.
         * 3) For OSSH/HTTP: adaptive micro-fragmentation across the opening handshake header + jitter.
         */
        private fun writeAnfFirstPacket(
            out: OutputStream,
            data: ByteArray,
            length: Int,
            connectRttMs: Long,
            maxJitterMs: Int,
        ) {
            val anfChunk = computeAnfChunkSize(connectRttMs)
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
                    val part2Len = recordLen - splitPoint
                    val rec1 = buildTlsHandshakeRecord(data, 5, splitPoint)
                    val rec2 = buildTlsHandshakeRecord(data, 5 + splitPoint, part2Len)

                    // Outer TLS Record 1: send pre-SNI prefix fast, then nested adaptive micro-slices across SNI head
                    val sniTailStart = (rec1.size - (anfChunk * 4).coerceAtLeast(8)).coerceIn(5, rec1.size - 1)
                    out.write(rec1, 0, sniTailStart)
                    out.flush()
                    sleepMicroJitter(maxJitterMs)
                    writeAdaptiveSlices(
                        out = out,
                        data = rec1,
                        startOffset = sniTailStart,
                        endOffset = rec1.size,
                        chunkSize = anfChunk,
                        maxJitterMs = maxJitterMs,
                        maxSlices = ANF_MAX_NESTED_SLICES / 2,
                    )

                    // Outer TLS Record 2: nested adaptive micro-slices across Record2 header + SNI tail, then full flush
                    val rec2AdaptiveEnd = (5 + (anfChunk * 4).coerceAtLeast(8)).coerceAtMost(rec2.size)
                    writeAdaptiveSlices(
                        out = out,
                        data = rec2,
                        startOffset = 0,
                        endOffset = rec2AdaptiveEnd,
                        chunkSize = anfChunk,
                        maxJitterMs = maxJitterMs,
                        maxSlices = ANF_MAX_NESTED_SLICES / 2,
                    )
                    if (rec2AdaptiveEnd < rec2.size) {
                        out.write(rec2, rec2AdaptiveEnd, rec2.size - rec2AdaptiveEnd)
                    }
                    val consumed = 5 + recordLen
                    if (length > consumed) {
                        out.write(data, consumed, length - consumed)
                    }
                    out.flush()
                    return
                }
            }

            // Non-TLS (OSSH / HTTP): nested RTT-adaptive micro-slices on the opening handshake window
            writeAdaptiveSlices(
                out = out,
                data = data,
                startOffset = 0,
                endOffset = length,
                chunkSize = anfChunk,
                maxJitterMs = maxJitterMs,
                maxSlices = ANF_MAX_NESTED_SLICES,
            )
        }

        private fun writeAdaptiveSlices(
            out: OutputStream,
            data: ByteArray,
            startOffset: Int,
            endOffset: Int,
            chunkSize: Int,
            maxJitterMs: Int,
            maxSlices: Int,
        ) {
            var pos = startOffset
            var slices = 0
            while (pos < endOffset && slices < maxSlices) {
                val step = chunkSize.coerceAtLeast(1).coerceAtMost(endOffset - pos)
                out.write(data, pos, step)
                out.flush()
                pos += step
                slices++
                if (pos < endOffset && maxJitterMs > 0) {
                    sleepMicroJitter(maxJitterMs)
                }
            }
            if (pos < endOffset) {
                out.write(data, pos, endOffset - pos)
                out.flush()
            }
        }

        /**
         * TSFI first packet: performs a clean SNI-safe split combined with browser web-distribution
         * segment sizing so neither content-DPI nor statistical flow-DPI matches a raw tunnel signature.
         */
        private fun writeTsfiFirstPacket(
            out: OutputStream,
            data: ByteArray,
            length: Int,
        ) {
            val isTlsClientHello = length >= 48 &&
                data[0] == 0x16.toByte() &&
                data[1] == 0x03.toByte() &&
                data[5] == 0x01.toByte()
            if (isTlsClientHello) {
                val recordLen = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
                if (recordLen in 40..(length - 5)) {
                    val sniRange = findTlsSniRange(data, 5, recordLen)
                    if (sniRange != null) {
                        val absMid = (5 + ((sniRange.first + sniRange.last) / 2)).coerceIn(16, length - 8)
                        out.write(data, 0, absMid)
                        out.flush()
                        sleepMicroJitter(3)
                        writeTsfiMorphedFrame(out, data, absMid, length)
                        return
                    }
                }
            }
            writeTsfiMorphedFrame(out, data, 0, length)
        }

        /**
         * Protocol-safe TSFI Traffic Morphing:
         * Shapes outbound TCP write segments along the empirical web packet-size distribution
         * (`WEB_SIZE_DIST`) and injects natural browser burst-idle micro-pauses WITHOUT altering
         * or appending garbage bytes to Psiphon's encrypted stream.
         */
        fun writeTsfiMorphedFrame(
            out: OutputStream,
            data: ByteArray,
            startOffset: Int,
            endOffset: Int,
        ) {
            var pos = startOffset
            while (pos < endOffset) {
                val targetSeg = WEB_SIZE_DIST[Random.nextInt(WEB_SIZE_DIST.size)]
                val step = targetSeg.coerceAtMost(endOffset - pos)
                out.write(data, pos, step)
                out.flush()
                pos += step
                if (pos < endOffset && Random.nextFloat() < 0.25f) {
                    val pauseMs = Random.nextLong(4L, 17L)
                    try {
                        Thread.sleep(pauseMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
            }
        }

        private fun buildTlsHandshakeRecord(
            source: ByteArray,
            payloadOffset: Int,
            payloadLen: Int,
        ): ByteArray {
            val rec = ByteArray(5 + payloadLen)
            rec[0] = source[0]
            rec[1] = source[1]
            rec[2] = source[2]
            rec[3] = ((payloadLen ushr 8) and 0xFF).toByte()
            rec[4] = (payloadLen and 0xFF).toByte()
            System.arraycopy(source, payloadOffset, rec, 5, payloadLen)
            return rec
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
                        val hostStart = (pos + 9 - bodyStart).coerceIn(16, bodyLen - 16)
                        val hostEnd = (pos + 4 + extLen - bodyStart).coerceIn(hostStart + 1, bodyLen - 8)
                        return hostStart..hostEnd
                    }
                    pos += 4 + extLen
                }
                null
            }.getOrNull()
        }

        private fun findHttpHostValueRange(data: ByteArray, length: Int): IntRange? {
            if (length < 24) return null
            // Quick ASCII check for common HTTP request verbs
            val b0 = data[0].toInt() and 0xFF
            if (b0 != 'G'.code && b0 != 'P'.code && b0 != 'H'.code && b0 != 'O'.code) return null
            val limit = length.coerceAtMost(1024)
            val text = String(data, 0, limit, Charsets.ISO_8859_1)
            val idx = text.indexOf("\r\nHost:", ignoreCase = true)
            if (idx < 0) return null
            val valStart = idx + 7
            val lineEnd = text.indexOf("\r\n", valStart)
            if (lineEnd <= valStart + 2) return null
            var trimmedStart = valStart
            while (trimmedStart < lineEnd && text[trimmedStart] == ' ') trimmedStart++
            if (lineEnd - trimmedStart < 3) return null
            return trimmedStart..lineEnd
        }

        private fun writeTcpFragmented(
            out: OutputStream,
            data: ByteArray,
            length: Int,
            fragSize: Int,
            pacingMs: Int,
            maxFragments: Int,
        ) {
            var offset = 0
            var count = 0
            while (offset < length && count < maxFragments) {
                val step = if (count == 0) {
                    Random.nextInt(3, 7).coerceAtMost(length - offset)
                } else {
                    val jitteredSize = (fragSize + Random.nextInt(-2, 4)).coerceAtLeast(3)
                    jitteredSize.coerceAtMost(length - offset)
                }
                out.write(data, offset, step)
                out.flush()
                offset += step
                count++
                if (offset < length && pacingMs > 0) {
                    sleepPaced(pacingMs)
                }
            }
            if (offset < length) {
                out.write(data, offset, length - offset)
                out.flush()
            }
        }

        private fun sleepPaced(targetMs: Int) {
            val minMs = (targetMs - 1).coerceAtLeast(1)
            val maxMs = (targetMs + 1).coerceAtLeast(minMs)
            val delay = Random.nextInt(minMs, maxMs + 1).toLong()
            try {
                Thread.sleep(delay)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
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
    private val startedAtMs = AtomicLong(0L)
    private val activeNoiseSockets = ConcurrentHashMap.newKeySet<Socket>()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var pool: ExecutorService? = null

    fun start(): Int {
        if (mode == DpiEvasionMode.OFF && !multiProfileRace && customDnsResolvers.isEmpty()) return 0
        if (!running.compareAndSet(false, true)) {
            return serverSocket?.localPort ?: 0
        }
        startedAtMs.set(System.currentTimeMillis())

        val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 256)
        }
        serverSocket = server

        val threadSeq = AtomicInteger(0)
        val exec = ThreadPoolExecutor(
            16,
            192,
            30L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            { r ->
                Thread(
                    {
                        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) }
                        r.run()
                    },
                    "phoenix-dpi-proxy-${threadSeq.incrementAndGet()}",
                ).apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY
                }
            },
            ThreadPoolExecutor.AbortPolicy(),
        ).apply {
            allowCoreThreadTimeOut(true)
        }
        pool = exec
        exec.execute { acceptLoop(server) }

        // Keep NoiseFlow OFF during Auto Mode to avoid extra background HTTPS connections that trigger
        // carrier rate-limiters; run NoiseFlow only when the user explicitly selects TSFI or ANF_TSFI.
        val enableNoiseFlow = !multiProfileRace && (mode == DpiEvasionMode.TSFI || mode == DpiEvasionMode.ANF_TSFI)
        if (enableNoiseFlow) {
            startTsfiNoiseFlows(exec)
        }

        val dnsSuffix = if (customDnsResolvers.isNotEmpty()) {
            ", DNS=${customDnsResolvers.take(3).joinToString(",")}"
        } else {
            ""
        }
        val profileDesc = if (multiProfileRace) {
            "mode=DPI-RACE4x(${mode.name} ${fragmentSize}B/${jitterMs.coerceAtLeast(2)}ms + STEALTH/FRAG/ANF$dnsSuffix)"
        } else {
            when (mode) {
                DpiEvasionMode.OFF -> "mode=DNS-BRIDGE-DIRECT$dnsSuffix"
                DpiEvasionMode.ANF -> "mode=ANF(RTT-Adaptive Nested, jitter=${jitterMs.coerceIn(1, 5)}ms$dnsSuffix)"
                DpiEvasionMode.TSFI -> "mode=TSFI(WebMorph + 2x HTTPS NoiseFlow$dnsSuffix)"
                DpiEvasionMode.ANF_TSFI -> "mode=ANF+TSFI Hybrid(RTT-Adaptive Nested + WebMorph + NoiseFlow$dnsSuffix)"
                else -> "mode=${mode.name}, frag=${fragmentSize}B, pace=${jitterMs.coerceAtLeast(2)}ms$dnsSuffix"
            }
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
        activeNoiseSockets.forEach { sock -> runCatching { sock.close() } }
        activeNoiseSockets.clear()
        runCatching { pool?.shutdownNow() }
        pool = null
    }

    /**
     * TSFI Layer 1: Spawns 2 lightweight background HTTPS Noise Flow workers bound directly to
     * the carrier link (`protectSocket`), exchanging realistic small HTTPS cover requests with
     * permitted domestic & global websites to mask Psiphon's statistical flow signature.
     * Adapts duty cycle automatically: active during handshake burst (first 18s), then low-data
     * periodic cover cadence so mobile data overhead stays minimal.
     */
    private fun startTsfiNoiseFlows(exec: ExecutorService) {
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        repeat(2) { workerId ->
            exec.execute {
                // Stagger worker startup slightly so the two flows interleave naturally
                if (workerId > 0) {
                    runCatching { Thread.sleep(Random.nextLong(200L, 650L)) }
                }
                val readBuf = ByteArray(1024)
                while (running.get() && !Thread.currentThread().isInterrupted) {
                    val host = TSFI_NOISE_TARGETS[Random.nextInt(TSFI_NOISE_TARGETS.size)]
                    var rawSock: Socket? = null
                    var sslSock: SSLSocket? = null
                    try {
                        rawSock = Socket()
                        protectSocket(rawSock)
                        rawSock.tcpNoDelay = true
                        activeNoiseSockets.add(rawSock)
                        rawSock.connect(InetSocketAddress(host, 443), NOISE_CONNECT_TIMEOUT_MS)
                        rawSock.soTimeout = NOISE_CONNECT_TIMEOUT_MS

                        sslSock = sslFactory.createSocket(rawSock, host, 443, true) as SSLSocket
                        activeNoiseSockets.add(sslSock)
                        sslSock.soTimeout = NOISE_CONNECT_TIMEOUT_MS
                        val params = sslSock.sslParameters
                        params.serverNames = listOf(SNIHostName(host))
                        sslSock.sslParameters = params
                        sslSock.startHandshake()

                        val ua = TSFI_USER_AGENTS[Random.nextInt(TSFI_USER_AGENTS.size)]
                        val padLen = Random.nextInt(48, 320)
                        val padChars = "a".repeat(padLen)
                        val req = buildString {
                            append("HEAD / HTTP/1.1\r\n")
                            append("Host: ").append(host).append("\r\n")
                            append("User-Agent: ").append(ua).append("\r\n")
                            append("Accept: text/html,application/xhtml+xml,*/*;q=0.8\r\n")
                            append("X-Client-Pad: ").append(padChars).append("\r\n")
                            append("Connection: close\r\n\r\n")
                        }.toByteArray(Charsets.US_ASCII)

                        val out = sslSock.outputStream
                        writeTsfiMorphedFrame(out, req, 0, req.size)

                        // Read a small realistic response slice (max 2 KB) so downlink pattern looks like normal HTTPS
                        val inp = sslSock.inputStream
                        var totalRead = 0
                        while (running.get() && totalRead < 2048) {
                            val n = inp.read(readBuf)
                            if (n <= 0) break
                            totalRead += n
                        }
                    } catch (_: Exception) {
                        // Ignore transient noise target failures silently
                    } finally {
                        sslSock?.let {
                            activeNoiseSockets.remove(it)
                            runCatching { it.close() }
                        }
                        rawSock?.let {
                            activeNoiseSockets.remove(it)
                            runCatching { it.close() }
                        }
                    }

                    if (!running.get()) break
                    val ageMs = System.currentTimeMillis() - startedAtMs.get()
                    val sleepMs = if (ageMs < 18_000L) {
                        Random.nextLong(550L, 1_350L)
                    } else {
                        Random.nextLong(3_200L, 6_800L)
                    }
                    try {
                        Thread.sleep(sleepMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }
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
            try {
                exec.execute { handleConnectClient(client) }
            } catch (_: Exception) {
                runCatching { client.close() }
            }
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

            val connSeq = connectionsHandled.getAndIncrement()
            val (effMode, effFrag, effJitter) = resolveEffectiveProfile(connSeq)

            val initialRemote = Socket()
            remote = initialRemote
            protectSocket(initialRemote)
            initialRemote.tcpNoDelay = true
            initialRemote.keepAlive = true
            runCatching {
                initialRemote.trafficClass = if (effMode == DpiEvasionMode.ANF || effMode == DpiEvasionMode.ANF_TSFI) {
                    ANF_DSCP_CLASSES[(connSeq % ANF_DSCP_CLASSES.size).toInt()]
                } else {
                    IPTOS_LOWDELAY
                }
                initialRemote.sendBufferSize = 65_536
                initialRemote.receiveBufferSize = 131_072
            }

            val connectStartNs = System.nanoTime()
            val isNumericIp = host.contains(':') || com.example.data.DnsHunterEngine.isValidIpv4Literal(host)
            val resolvedAddrs = if (!isNumericIp && customDnsResolvers.isNotEmpty()) {
                com.example.data.DnsHunterEngine.resolveAllHostIpsViaResolvers(
                    host = host,
                    resolvers = customDnsResolvers,
                    protectDatagram = protectDatagram,
                    protectSocket = protectSocket,
                    preferIpv6 = false,
                    timeoutMs = 1_100,
                )
            } else {
                emptyList()
            }
            var connectedRemote: Socket = initialRemote
            if (resolvedAddrs.isNotEmpty()) {
                // Rotate across ALL clean IPs returned by the winning DNS resolvers (trying up to 3)
                val maxTries = resolvedAddrs.size.coerceAtMost(3)
                val startIdx = (connSeq % resolvedAddrs.size).toInt()
                var connected = false
                var lastErr: Exception? = null
                for (attempt in 0 until maxTries) {
                    val candidateAddr = resolvedAddrs[(startIdx + attempt) % resolvedAddrs.size]
                    val attemptSock = if (attempt == 0) {
                        initialRemote
                    } else {
                        Socket().also { s ->
                            protectSocket(s)
                            s.tcpNoDelay = true
                            s.keepAlive = true
                            runCatching {
                                s.trafficClass = if (effMode == DpiEvasionMode.ANF || effMode == DpiEvasionMode.ANF_TSFI) {
                                    ANF_DSCP_CLASSES[(connSeq % ANF_DSCP_CLASSES.size).toInt()]
                                } else {
                                    IPTOS_LOWDELAY
                                }
                                s.sendBufferSize = 65_536
                                s.receiveBufferSize = 131_072
                            }
                            remote = s
                        }
                    }
                    try {
                        attemptSock.connect(InetSocketAddress(candidateAddr, port), 3_400)
                        connectedRemote = attemptSock
                        connected = true
                        break
                    } catch (e: Exception) {
                        lastErr = e
                        runCatching { attemptSock.close() }
                    }
                }
                if (!connected) {
                    // Final fallback to system resolver if custom DNS IPs all timed out
                    val fallbackSock = Socket().also { s ->
                        protectSocket(s)
                        s.tcpNoDelay = true
                        s.keepAlive = true
                        remote = s
                    }
                    try {
                        fallbackSock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                        connectedRemote = fallbackSock
                    } catch (e: Exception) {
                        runCatching { fallbackSock.close() }
                        throw lastErr ?: e
                    }
                }
            } else {
                initialRemote.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                connectedRemote = initialRemote
            }
            val connectRttMs = ((System.nanoTime() - connectStartNs) / 1_000_000L).coerceAtLeast(1L)

            cout.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
            cout.flush()
            tunnelEstablished = true

            client.soTimeout = 0
            connectedRemote.soTimeout = 0

            relayWithDpiEvasion(
                client = client,
                cin = cin,
                cout = cout,
                remote = connectedRemote,
                effMode = effMode,
                effFrag = effFrag,
                effJitter = effJitter,
                connectRttMs = connectRttMs,
            )
        } catch (_: Exception) {
            if (!tunnelEstablished) {
                runCatching { client.close() }
            }
        } finally {
            runCatching { remote?.close() }
            runCatching { client.close() }
        }
    }

    private val effectiveRaceProfiles: List<Triple<DpiEvasionMode, Int, Int>> by lazy {
        val primary = Triple(mode, fragmentSize.coerceIn(2, 32), jitterMs.coerceIn(2, 10))
        (listOf(primary) + RACE_PROFILES).distinct().take(4)
    }

    private fun resolveEffectiveProfile(connSeq: Long): Triple<DpiEvasionMode, Int, Int> {
        return if (multiProfileRace) {
            effectiveRaceProfiles[(connSeq % effectiveRaceProfiles.size).toInt()]
        } else {
            Triple(mode, fragmentSize, jitterMs)
        }
    }

    private fun relayWithDpiEvasion(
        client: Socket,
        cin: InputStream,
        cout: OutputStream,
        remote: Socket,
        effMode: DpiEvasionMode,
        effFrag: Int,
        effJitter: Int,
        connectRttMs: Long,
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

        val useTsfiMorph = effMode == DpiEvasionMode.TSFI || effMode == DpiEvasionMode.ANF_TSFI
        try {
            val firstBuf = ByteArray(RELAY_BUFFER_SIZE)
            val firstLen = cin.read(firstBuf)
            if (firstLen > 0) {
                Companion.writeFirstPacketWithEvasion(
                    out = rout,
                    data = firstBuf,
                    length = firstLen,
                    mode = effMode,
                    fragmentSize = effFrag,
                    jitterMs = effJitter,
                    connectRttMs = connectRttMs,
                )
            }

            if (firstLen > 0) {
                val buf = ByteArray(RELAY_BUFFER_SIZE)
                var frameCount = 0
                while (running.get()) {
                    val n = cin.read(buf)
                    if (n <= 0) break
                    if (useTsfiMorph && frameCount < TSFI_MORPH_FRAME_WINDOW) {
                        writeTsfiMorphedFrame(rout, buf, 0, n)
                        frameCount++
                    } else {
                        rout.write(buf, 0, n)
                        rout.flush()
                    }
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
