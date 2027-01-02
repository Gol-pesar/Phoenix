package com.example.vpn

import android.os.ParcelFileDescriptor
import android.os.Process
import com.example.model.LogLevel
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.TreeMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Pure-Kotlin, zero-native-bloat IPv4 TUN-to-SOCKS5 router ("Tun2Socks") with built-in MUX
 * (Multiplexing) engine bridging Android's full-device VpnService TUN (0.0.0.0/0) into Psiphon Core.
 *
 * - Transparently tunnels ALL raw TCP traffic (Telegram MTProto, WhatsApp, Instagram, YouTube,
 *   browsers, games) with zero manual proxy configuration inside apps.
 * - MUX Engine: keeps a pre-warmed ring of pre-greeted SOCKS5 lanes (`muxConcurrency`) for 0ms
 *   local handshake setup AND a persistent multiplexed DNS-over-TCP channel pool so repeated DNS
 *   queries reuse live encrypted Psiphon channels instead of dialing a new connection every time.
 * - Replies ICMP Port Unreachable to non-DNS UDP (e.g. QUIC UDP:443) so apps fall back to TCP
 *   instantly instead of stalling on UDP timeouts.
 */
class PhoenixTun2Socks(
    private val vpnInterface: ParcelFileDescriptor,
    private val socksHost: String = "127.0.0.1",
    private val socksPort: Int,
    private val muxEnabled: Boolean = true,
    private val muxConcurrency: Int = 8,
    private val customDnsServers: List<String> = emptyList(),
    private val mtprotoHost: String = "",
    private val mtprotoPort: Int = 0,
    private val protectSocket: ((Socket) -> Boolean)? = null,
    private val onLog: (LogLevel, String) -> Unit,
) {
    companion object {
        private const val IP_PROTO_ICMP = 1
        private const val IP_PROTO_TCP = 6
        private const val IP_PROTO_UDP = 17

        private const val TCP_FIN = 0x01
        private const val TCP_SYN = 0x02
        private const val TCP_RST = 0x04
        private const val TCP_PSH = 0x08
        private const val TCP_ACK = 0x10

        private const val MSS = 1360 // Matches TUN MTU 1400 to avoid double-fragmentation inside tunnel
        private const val LOCAL_WINDOW = 65_535
        private const val LOCAL_WINDOW_SCALE = 4 // 65,535 << 4 = ~1 MB receive window
        private const val MAX_OUTBOUND_QUEUE_BYTES = 1_572_864 // 1.5 MB per flow before backpressure
        private const val SOCKS_CONNECT_TIMEOUT_MS = 15_000
        private const val DNS_TIMEOUT_MS = 3_500
        private const val DNS_CACHE_FRESH_TTL_MS = 180_000L // 3 min fresh hit (<1ms)
        private const val DNS_CACHE_STALE_TTL_MS = 900_000L // 15 min stale-while-revalidate (<1ms)
        private const val SESSION_IDLE_TIMEOUT_MS = 300_000L // 5 min keeps Telegram MTProto push sockets alive
        private const val BASE_MAX_TCP_SESSIONS = 384
        private const val MUX_MAX_TCP_SESSIONS = 512
        private const val MUX_SOCKET_TTL_MS = 12_000L
        private const val MUX_DNS_IDLE_TTL_MS = 55_000L
        private const val IPTOS_LOWDELAY = 0x10

        private val DNS_UPSTREAMS = listOf(
            byteArrayOf(1, 1, 1, 1),
            byteArrayOf(8, 8, 8, 8),
            byteArrayOf(9, 9, 9, 9),
        )
    }

    private data class WarmSocksLane(
        val socket: Socket,
        val createdAtMs: Long,
    )

    private data class PersistentDnsChannel(
        val socket: Socket,
        val out: OutputStream,
        val din: DataInputStream,
        var lastUsedMs: Long,
    )

    private data class TcpSessionKey(
        val srcIp: Int,
        val srcPort: Int,
        val dstIp: Int,
        val dstPort: Int,
    )

    private enum class TcpState {
        CONNECTING_SOCKS,
        ESTABLISHED,
        FIN_WAIT,
        CLOSED,
    }

    private class TcpSession(
        val key: TcpSessionKey,
        val clientIpBytes: ByteArray,
        val remoteIpBytes: ByteArray,
        initialClientNextSeq: Long,
        initialServerSeq: Long,
        initialClientWindow: Int,
        val clientWindowShift: Int,
        val wscaleEnabled: Boolean,
    ) {
        @Volatile
        var state: TcpState = TcpState.CONNECTING_SOCKS

        @Volatile
        var clientNextSeq: Long = initialClientNextSeq and 0xFFFFFFFFL

        @Volatile
        var serverSeq: Long = initialServerSeq and 0xFFFFFFFFL

        @Volatile
        var clientAckedSeq: Long = initialServerSeq and 0xFFFFFFFFL

        @Volatile
        var clientWindow: Int = initialClientWindow.coerceAtLeast(4096)

        @Volatile
        var socket: Socket? = null

        @Volatile
        var socketOut: OutputStream? = null

        @Volatile
        var serverFinSent: Boolean = false

        @Volatile
        var clientFinReceived: Boolean = false

        @Volatile
        var lastActivityMs: Long = System.currentTimeMillis()

        val stateLock = Any()
        val windowLock = Object()
        val outOfOrder = TreeMap<Long, ByteArray>()

        // Async outbound queue so a slow SOCKS5 flow NEVER blocks the single phoenix-tun-reader thread
        val outboundQueue = ConcurrentLinkedQueue<ByteArray>()
        val outboundQueuedBytes = AtomicInteger(0)
        val outboundDrainActive = AtomicBoolean(false)
        val outboundShutdownPending = AtomicBoolean(false)

        fun advertisedLocalWindow(): Int {
            val scale = if (wscaleEnabled) LOCAL_WINDOW_SCALE else 0
            val maxBytes = LOCAL_WINDOW shl scale
            val remaining = (maxBytes - outboundQueuedBytes.get()).coerceIn(0, maxBytes)
            return (remaining ushr scale).coerceIn(0, LOCAL_WINDOW)
        }
    }

    private data class CachedDnsEntry(
        val replyPayload: ByteArray,
        val freshUntilMs: Long,
        val staleUntilMs: Long,
        val refreshing: AtomicBoolean = AtomicBoolean(false),
    )

    private val effectiveMuxLanes = if (muxEnabled) muxConcurrency.coerceIn(2, 32) else 0
    private val effectiveMaxDnsChannels = if (muxEnabled) (muxConcurrency / 2).coerceIn(2, 8) else 0
    private val effectiveDnsUpstreams: List<ByteArray> = buildList {
        for (rawIp in customDnsServers) {
            val parts = rawIp.trim().split('.')
            if (parts.size == 4) {
                val bytes = ByteArray(4)
                var ok = true
                for (i in 0..3) {
                    val v = parts[i].toIntOrNull()
                    if (v == null || v !in 0..255) {
                        ok = false
                        break
                    }
                    bytes[i] = v.toByte()
                }
                if (ok && none { it.contentEquals(bytes) }) {
                    add(bytes)
                }
            }
        }
        for (fallback in DNS_UPSTREAMS) {
            if (none { it.contentEquals(fallback) }) {
                add(fallback)
            }
        }
    }

    private val resolvedMtprotoIpv4: ByteArray? by lazy {
        if (mtprotoHost.isBlank() || mtprotoPort !in 1..65535) return@lazy null
        runCatching {
            val addr = java.net.InetAddress.getByName(mtprotoHost.trim())
            val raw = addr.address
            if (raw != null && raw.size == 4) raw else null
        }.getOrNull()
    }

    private val maxTcpSessions = if (muxEnabled) MUX_MAX_TCP_SESSIONS else BASE_MAX_TCP_SESSIONS

    private val running = AtomicBoolean(false)
    private val tunWriteLock = Any()
    private val ipIdCounter = AtomicInteger(Random.nextInt(1, 60_000))
    private val activeDnsCounter = AtomicInteger(0)
    private val sessions = ConcurrentHashMap<TcpSessionKey, TcpSession>()
    private val dnsCache = ConcurrentHashMap<String, CachedDnsEntry>()
    private val muxSocksPool = ConcurrentLinkedQueue<WarmSocksLane>()
    private val muxDnsPool = ConcurrentLinkedQueue<PersistentDnsChannel>()
    private val muxRefillInFlight = AtomicInteger(0)
    private val dnsPrewarmInFlight = AtomicInteger(0)
    private val tunReadPackets = AtomicLong(0L)

    private val sessionSeq = AtomicInteger(0)
    // Dedicated SynchronousQueue executor for long-lived blocking TCP reader threads:
    // NEVER queues behind core threads (fixes 8-socket deadlock that blocked Telegram MTProto!).
    private val sessionPool = java.util.concurrent.ThreadPoolExecutor(
        0,
        MUX_MAX_TCP_SESSIONS + 32,
        30L,
        TimeUnit.SECONDS,
        java.util.concurrent.SynchronousQueue(),
        { r ->
            Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) }
                    r.run()
                },
                "phoenix-tun-sess-${sessionSeq.incrementAndGet()}",
            ).apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        },
        java.util.concurrent.ThreadPoolExecutor.DiscardPolicy(),
    )

    private val ioSeq = AtomicInteger(0)
    // Dedicated SynchronousQueue executor for short I/O tasks (outbound drains, DNS queries, MUX refills)
    // so persistent TCP sockets can NEVER starve DNS or outbound packet writes!
    private val ioPool = java.util.concurrent.ThreadPoolExecutor(
        4,
        128,
        30L,
        TimeUnit.SECONDS,
        java.util.concurrent.SynchronousQueue(),
        { r ->
            Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) }
                    r.run()
                },
                "phoenix-tun-io-${ioSeq.incrementAndGet()}",
            ).apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        },
        java.util.concurrent.ThreadPoolExecutor.DiscardPolicy(),
    ).apply {
        allowCoreThreadTimeOut(true)
    }
    private val reaper: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "phoenix-tun-reaper").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
    }

    @Volatile
    private var tunOut: FileOutputStream? = null

    @Volatile
    private var readerThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val fd = vpnInterface.fileDescriptor
        val input = FileInputStream(fd)
        val output = FileOutputStream(fd)
        tunOut = output

        reaper.scheduleAtFixedRate(
            { cleanupIdleSessions() },
            15L,
            15L,
            TimeUnit.SECONDS,
        )

        if (muxEnabled && effectiveMuxLanes > 0) {
            scheduleMuxPoolRefill()
            scheduleDnsPoolPrewarm()
        }

        readerThread = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            val buf = ByteArray(32_768)
            try {
                while (running.get()) {
                    val len = input.read(buf)
                    if (len < 0) break
                    if (len < 20) continue
                    tunReadPackets.incrementAndGet()
                    handleIpPacket(buf, len)
                }
            } catch (_: Exception) {
                // Expected when VPN interface is closed during disconnect / Ghost Mode pause
            } finally {
                stop()
            }
        }, "phoenix-tun-reader").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }

        val muxSummary = if (muxEnabled) {
            " | MUX ON (${effectiveMuxLanes}x warm lanes + ${effectiveMaxDnsChannels}x persistent DNS mux)"
        } else {
            " | MUX OFF"
        }
        onLog(
            LogLevel.TUNNEL,
            "Full-device Tun2Socks active -> $socksHost:$socksPort$muxSummary",
        )
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { reaper.shutdownNow() }
        sessions.values.forEach { closeSession(it, sendRst = false) }
        sessions.clear()
        dnsCache.clear()
        drainMuxPools()
        runCatching { sessionPool.shutdownNow() }
        runCatching { ioPool.shutdownNow() }
        tunOut = null
    }

    private fun drainMuxPools() {
        while (true) {
            val lane = muxSocksPool.poll() ?: break
            runCatching { lane.socket.close() }
        }
        while (true) {
            val ch = muxDnsPool.poll() ?: break
            runCatching { ch.socket.close() }
        }
    }

    private fun scheduleDnsPoolPrewarm() {
        if (!muxEnabled || !running.get() || effectiveMaxDnsChannels <= 0) return
        val target = 2.coerceAtMost(effectiveMaxDnsChannels)
        val needed = target - muxDnsPool.size - dnsPrewarmInFlight.get()
        if (needed <= 0) return
        repeat(needed) { idx ->
            dnsPrewarmInFlight.incrementAndGet()
            val upstream = effectiveDnsUpstreams[idx % effectiveDnsUpstreams.size]
            runCatching {
                ioPool.execute {
                    try {
                        if (!running.get()) return@execute
                        val sock = openSocks5TcpTunnel(
                            targetIp = upstream,
                            targetPort = 53,
                            connectTimeoutMs = DNS_TIMEOUT_MS,
                        )
                        val ch = PersistentDnsChannel(
                            socket = sock,
                            out = sock.getOutputStream(),
                            din = DataInputStream(sock.getInputStream()),
                            lastUsedMs = System.currentTimeMillis(),
                        )
                        if (running.get() && muxDnsPool.size < effectiveMaxDnsChannels) {
                            muxDnsPool.offer(ch)
                        } else {
                            runCatching { sock.close() }
                        }
                    } catch (_: Exception) {
                        // Ignore transient prewarm errors
                    } finally {
                        dnsPrewarmInFlight.decrementAndGet()
                    }
                }
            }.onFailure {
                dnsPrewarmInFlight.decrementAndGet()
            }
        }
    }

    private fun scheduleMuxPoolRefill() {
        if (!muxEnabled || !running.get() || effectiveMuxLanes <= 0) return
        val needed = effectiveMuxLanes - muxSocksPool.size - muxRefillInFlight.get()
        if (needed <= 0) return
        val toCreate = needed.coerceAtMost(6)
        repeat(toCreate) {
            muxRefillInFlight.incrementAndGet()
            runCatching {
                ioPool.execute {
                    try {
                        if (!running.get()) return@execute
                        val sock = openGreetedSocks5Socket(SOCKS_CONNECT_TIMEOUT_MS)
                        if (running.get() && muxSocksPool.size < effectiveMuxLanes) {
                            muxSocksPool.offer(WarmSocksLane(sock, System.currentTimeMillis()))
                        } else {
                            runCatching { sock.close() }
                        }
                    } catch (_: Exception) {
                        // Ignore transient refill failures
                    } finally {
                        muxRefillInFlight.decrementAndGet()
                    }
                }
            }.onFailure {
                muxRefillInFlight.decrementAndGet()
            }
        }
    }

    private fun acquireGreetedSocks5Socket(connectTimeoutMs: Int): Socket {
        if (muxEnabled) {
            val now = System.currentTimeMillis()
            while (true) {
                val lane = muxSocksPool.poll() ?: break
                val fresh = (now - lane.createdAtMs) <= MUX_SOCKET_TTL_MS &&
                    !lane.socket.isClosed &&
                    lane.socket.isConnected
                if (fresh) {
                    scheduleMuxPoolRefill()
                    lane.socket.soTimeout = connectTimeoutMs
                    return lane.socket
                } else {
                    runCatching { lane.socket.close() }
                }
            }
            scheduleMuxPoolRefill()
        }
        return openGreetedSocks5Socket(connectTimeoutMs)
    }

    private fun openGreetedSocks5Socket(connectTimeoutMs: Int): Socket {
        val sock = Socket()
        try {
            sock.tcpNoDelay = true
            sock.keepAlive = true
            runCatching { sock.trafficClass = IPTOS_LOWDELAY }
            sock.connect(InetSocketAddress(socksHost, socksPort), connectTimeoutMs)
            sock.soTimeout = connectTimeoutMs
            val out = sock.getOutputStream()
            val inp = sock.getInputStream()
            // Greeting: VER=5, NMETHODS=1, METHOD=0 (No Auth)
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val greetResp = ByteArray(2)
            readExact(inp, greetResp, 2)
            if (greetResp[0] != 0x05.toByte() || greetResp[1] != 0x00.toByte()) {
                throw IllegalStateException("SOCKS5 greeting rejected")
            }
            return sock
        } catch (e: Exception) {
            runCatching { sock.close() }
            throw e
        }
    }

    private fun handleIpPacket(pkt: ByteArray, len: Int) {
        val version = (pkt[0].toInt() ushr 4) and 0x0F
        if (version == 6) {
            handleIpv6Packet(pkt, len)
            return
        }
        if (version != 4) return
        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (ihl < 20 || len < ihl) return

        val totalLen = readU16(pkt, 2).coerceAtMost(len)
        if (totalLen < ihl) return

        val protocol = pkt[9].toInt() and 0xFF
        when (protocol) {
            IP_PROTO_TCP -> handleTcpPacket(pkt, ihl, totalLen)
            IP_PROTO_UDP -> handleUdpPacket(pkt, ihl, totalLen)
            else -> Unit
        }
    }

    /**
     * Immediately rejects captured IPv6 packets so dual-stack Android apps (especially Telegram MTProto)
     * switch from IPv6 (2001:b28:...) to tunneled IPv4 (149.154.x.x) in < 1 ms instead of stalling:
     * - For IPv6 TCP packets (e.g. SYN), sends an immediate IPv6 TCP RST+ACK (instant ECONNREFUSED).
     * - For IPv6 UDP/other packets, sends ICMPv6 Destination Unreachable (Type 1, Code 1).
     */
    private fun handleIpv6Packet(pkt: ByteArray, len: Int) {
        if (len < 40) return
        val nextHeader = pkt[6].toInt() and 0xFF
        // Do not reply to ICMPv6 (58) to prevent loops
        if (nextHeader == 58) return

        // Instant IPv6 TCP RST+ACK so Android's kernel aborts IPv6 SYN immediately with ECONNREFUSED
        if (nextHeader == IP_PROTO_TCP && len >= 60) {
            val tcpFlags = pkt[40 + 13].toInt() and 0xFF
            if ((tcpFlags and TCP_RST) != 0) return
            val srcPort = readU16(pkt, 40)
            val dstPort = readU16(pkt, 42)
            val seq = readU32(pkt, 44)
            val ack = readU32(pkt, 48)
            val isSyn = (tcpFlags and TCP_SYN) != 0
            val isFin = (tcpFlags and TCP_FIN) != 0
            val isAck = (tcpFlags and TCP_ACK) != 0
            val tcpHeaderLen = ((pkt[40 + 12].toInt() ushr 4) and 0x0F) * 4
            val payloadLen = (len - 40 - tcpHeaderLen).coerceAtLeast(0)

            val reply = ByteArray(60)
            // IPv6 Header (40B): Version=6, PayloadLength=20, NextHeader=6 (TCP), HopLimit=64
            reply[0] = 0x60.toByte()
            reply[4] = 0
            reply[5] = 20.toByte()
            reply[6] = IP_PROTO_TCP.toByte()
            reply[7] = 64.toByte()
            // Swap Src (8..23) and Dst (24..39)
            System.arraycopy(pkt, 24, reply, 8, 16)
            System.arraycopy(pkt, 8, reply, 24, 16)

            // TCP Header (20B) at offset 40
            writeU16(reply, 40, dstPort)
            writeU16(reply, 42, srcPort)
            writeU32(reply, 44, if (isAck) ack else 0L)
            val ackNum = (seq + payloadLen + (if (isSyn) 1 else 0) + (if (isFin) 1 else 0)) and 0xFFFFFFFFL
            writeU32(reply, 48, ackNum)
            reply[52] = 0x50.toByte() // Data offset = 5 (20 bytes)
            reply[53] = (if (isAck) TCP_RST else (TCP_RST or TCP_ACK)).toByte()
            writeU16(reply, 54, 0)

            // Compute IPv6 TCP checksum (pseudo-header + 20-byte TCP header)
            var sum = 0L
            for (i in 8 until 40 step 2) {
                sum += ((reply[i].toInt() and 0xFF) shl 8) or (reply[i + 1].toInt() and 0xFF)
            }
            sum += 20L
            sum += IP_PROTO_TCP.toLong()
            for (i in 40 until 60 step 2) {
                sum += ((reply[i].toInt() and 0xFF) shl 8) or (reply[i + 1].toInt() and 0xFF)
            }
            while ((sum ushr 16) != 0L) {
                sum = (sum and 0xFFFFL) + (sum ushr 16)
            }
            val checksum = (sum.inv() and 0xFFFFL).toInt()
            writeU16(reply, 56, checksum)
            writeTunPacket(reply)
            return
        }

        val quotedLen = len.coerceAtMost(128)
        val icmpLen = 8 + quotedLen
        val replyLen = 40 + icmpLen
        val reply = ByteArray(replyLen)

        // IPv6 Header: Version=6, PayloadLength=icmpLen, NextHeader=58 (ICMPv6), HopLimit=64
        reply[0] = 0x60.toByte()
        reply[4] = ((icmpLen ushr 8) and 0xFF).toByte()
        reply[5] = (icmpLen and 0xFF).toByte()
        reply[6] = 58.toByte()
        reply[7] = 64.toByte()

        // Swap Src (bytes 8..23) and Dst (bytes 24..39)
        System.arraycopy(pkt, 24, reply, 8, 16)
        System.arraycopy(pkt, 8, reply, 24, 16)

        // ICMPv6 Header: Type=1 (Dest Unreachable), Code=1 (Admin Prohibited), Checksum=0, Unused=0
        reply[40] = 1.toByte()
        reply[41] = 1.toByte()
        System.arraycopy(pkt, 0, reply, 48, quotedLen)

        // Compute ICMPv6 checksum over IPv6 pseudo-header + ICMPv6 payload
        var sum = 0L
        for (i in 8 until 40 step 2) {
            sum += ((reply[i].toInt() and 0xFF) shl 8) or (reply[i + 1].toInt() and 0xFF)
        }
        sum += icmpLen.toLong()
        sum += 58L
        var idx = 40
        while (idx + 1 < replyLen) {
            sum += ((reply[idx].toInt() and 0xFF) shl 8) or (reply[idx + 1].toInt() and 0xFF)
            idx += 2
        }
        if (idx < replyLen) {
            sum += (reply[idx].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        val checksum = (sum.inv() and 0xFFFFL).toInt()
        reply[42] = ((checksum ushr 8) and 0xFF).toByte()
        reply[43] = (checksum and 0xFF).toByte()

        writeTunPacket(reply)
    }

    // ---- TCP Handling (Full Raw TCP -> Psiphon SOCKS5) ----

    private fun handleTcpPacket(pkt: ByteArray, ihl: Int, totalLen: Int) {
        if (totalLen < ihl + 20) return
        val dataOffset = ((pkt[ihl + 12].toInt() ushr 4) and 0x0F) * 4
        if (dataOffset < 20 || totalLen < ihl + dataOffset) return

        val srcIp = readI32(pkt, 12)
        val dstIp = readI32(pkt, 16)
        val srcPort = readU16(pkt, ihl)
        val dstPort = readU16(pkt, ihl + 2)
        val seq = readU32(pkt, ihl + 4)
        val ack = readU32(pkt, ihl + 8)
        val flags = pkt[ihl + 13].toInt() and 0xFF
        val window = readU16(pkt, ihl + 14)

        val payloadOffset = ihl + dataOffset
        val payloadLen = totalLen - payloadOffset

        val key = TcpSessionKey(srcIp, srcPort, dstIp, dstPort)
        val isSyn = (flags and TCP_SYN) != 0
        val isAck = (flags and TCP_ACK) != 0
        val isFin = (flags and TCP_FIN) != 0
        val isRst = (flags and TCP_RST) != 0

        if (isRst) {
            sessions.remove(key)?.let { closeSession(it, sendRst = false) }
            return
        }

        if (isSyn && !isAck) {
            val existing = sessions[key]
            if (existing != null) {
                // Retransmitted SYN while SOCKS5 connect is still in flight
                if (existing.state == TcpState.CONNECTING_SOCKS) return
                closeSession(existing, sendRst = false)
                sessions.remove(key)
            }
            if (sessions.size >= maxTcpSessions) {
                evictOldestSession()
            }

            val clientIpBytes = pkt.copyOfRange(12, 16)
            val remoteIpBytes = pkt.copyOfRange(16, 20)
            val parsedWScale = parseTcpWindowScaleOption(pkt, ihl, dataOffset)
            val serverIsn = Random.nextInt(100_000, Int.MAX_VALUE).toLong() and 0xFFFFFFFFL
            val session = TcpSession(
                key = key,
                clientIpBytes = clientIpBytes,
                remoteIpBytes = remoteIpBytes,
                initialClientNextSeq = (seq + 1L) and 0xFFFFFFFFL,
                initialServerSeq = serverIsn,
                initialClientWindow = window,
                clientWindowShift = if (parsedWScale >= 0) parsedWScale else 0,
                wscaleEnabled = parsedWScale >= 0,
            )
            sessions[key] = session

            sessionPool.execute { connectTcpThroughSocks(session) }
            return
        }

        val session = sessions[key]
        if (session == null) {
            // Unknown TCP flow -> immediately reset so app reconnects cleanly
            val clientIpBytes = pkt.copyOfRange(12, 16)
            val remoteIpBytes = pkt.copyOfRange(16, 20)
            sendTcpPacket(
                srcIp = remoteIpBytes,
                srcPort = dstPort,
                dstIp = clientIpBytes,
                dstPort = srcPort,
                seq = if (isAck) ack else 0L,
                ack = (seq + payloadLen + if (isFin) 1 else 0) and 0xFFFFFFFFL,
                flags = TCP_RST or TCP_ACK,
                window = 0,
            )
            return
        }

        session.lastActivityMs = System.currentTimeMillis()

        if (isAck) {
            val ackDiff = (ack - session.clientAckedSeq).toInt()
            if (ackDiff > 0) {
                session.clientAckedSeq = ack
            }
            session.clientWindow = window
            synchronized(session.windowLock) {
                session.windowLock.notifyAll()
            }
        }

        if (session.state == TcpState.CONNECTING_SOCKS) {
            return
        }

        if (payloadLen > 0) {
            val payloadCopy = pkt.copyOfRange(payloadOffset, payloadOffset + payloadLen)
            handleClientTcpData(session, seq, payloadCopy)
        }

        if (isFin) {
            val shouldCloseNow: Boolean
            synchronized(session.stateLock) {
                if (!session.clientFinReceived) {
                    session.clientFinReceived = true
                    val expectedFinSeq = (seq + payloadLen) and 0xFFFFFFFFL
                    if ((expectedFinSeq - session.clientNextSeq).toInt() >= 0) {
                        session.clientNextSeq = (expectedFinSeq + 1L) and 0xFFFFFFFFL
                    } else {
                        session.clientNextSeq = (session.clientNextSeq + 1L) and 0xFFFFFFFFL
                    }
                    sendTcpControl(session, TCP_ACK)
                    session.outboundShutdownPending.set(true)
                    scheduleOutboundDrain(session)
                }
                shouldCloseNow = session.serverFinSent
            }
            if (shouldCloseNow) {
                sessions.remove(key)
                closeSession(session, sendRst = false)
            }
        } else if (session.serverFinSent && isAck && session.clientAckedSeq == session.serverSeq && session.clientFinReceived) {
            sessions.remove(key)
            closeSession(session, sendRst = false)
        }
    }

    private fun parseTcpWindowScaleOption(pkt: ByteArray, ihl: Int, dataOffset: Int): Int {
        var optIdx = ihl + 20
        val optEnd = ihl + dataOffset
        while (optIdx < optEnd) {
            val kind = pkt[optIdx].toInt() and 0xFF
            when (kind) {
                0 -> return -1 // End of Option List
                1 -> optIdx++ // NOP
                else -> {
                    if (optIdx + 1 >= optEnd) return -1
                    val optLen = pkt[optIdx + 1].toInt() and 0xFF
                    if (optLen < 2 || optIdx + optLen > optEnd) return -1
                    if (kind == 3 && optLen == 3) {
                        return (pkt[optIdx + 2].toInt() and 0xFF).coerceIn(0, 14)
                    }
                    optIdx += optLen
                }
            }
        }
        return -1
    }

    private fun handleClientTcpData(session: TcpSession, packetSeq: Long, payload: ByteArray) {
        val toForward = mutableListOf<ByteArray>()
        synchronized(session.stateLock) {
            if (session.state == TcpState.CLOSED) return
            val diff = (packetSeq - session.clientNextSeq).toInt()
            when {
                diff == 0 -> {
                    toForward.add(payload)
                    session.clientNextSeq = (session.clientNextSeq + payload.size) and 0xFFFFFFFFL
                    // Drain any buffered out-of-order segments that are now contiguous
                    while (session.outOfOrder.isNotEmpty()) {
                        val nextKey = session.outOfOrder.firstKey()
                        val gap = (nextKey - session.clientNextSeq).toInt()
                        if (gap == 0) {
                            val seg = session.outOfOrder.remove(nextKey)!!
                            toForward.add(seg)
                            session.clientNextSeq = (session.clientNextSeq + seg.size) and 0xFFFFFFFFL
                        } else if (gap < 0) {
                            val seg = session.outOfOrder.remove(nextKey)!!
                            val overlap = -gap
                            if (overlap < seg.size) {
                                val slice = seg.copyOfRange(overlap, seg.size)
                                toForward.add(slice)
                                session.clientNextSeq = (session.clientNextSeq + slice.size) and 0xFFFFFFFFL
                            }
                        } else {
                            break
                        }
                    }
                }
                diff < 0 -> {
                    // Duplicate or partially overlapping segment
                    val overlap = -diff
                    if (overlap < payload.size) {
                        val slice = payload.copyOfRange(overlap, payload.size)
                        toForward.add(slice)
                        session.clientNextSeq = (session.clientNextSeq + slice.size) and 0xFFFFFFFFL
                    }
                }
                else -> {
                    // Out-of-order future segment
                    if (session.outOfOrder.size < 48) {
                        session.outOfOrder[packetSeq] = payload
                    }
                }
            }
            if (toForward.isNotEmpty()) {
                for (chunk in toForward) {
                    session.outboundQueue.offer(chunk)
                    session.outboundQueuedBytes.addAndGet(chunk.size)
                }
            }
            sendTcpControl(session, TCP_ACK)
        }

        if (toForward.isNotEmpty()) {
            scheduleOutboundDrain(session)
        }
    }

    private fun scheduleOutboundDrain(session: TcpSession) {
        if (!running.get() || session.state == TcpState.CLOSED) return
        if (!session.outboundDrainActive.compareAndSet(false, true)) return
        runCatching {
            ioPool.execute { drainSessionOutbound(session) }
        }.onFailure {
            session.outboundDrainActive.set(false)
        }
    }

    private fun drainSessionOutbound(session: TcpSession) {
        try {
            while (running.get() && session.state != TcpState.CLOSED) {
                val out = session.socketOut ?: break
                var wroteAny = false
                var drainedBytes = 0
                while (running.get() && session.state != TcpState.CLOSED) {
                    val chunk = session.outboundQueue.poll() ?: break
                    out.write(chunk)
                    val remaining = session.outboundQueuedBytes.addAndGet(-chunk.size)
                    drainedBytes += chunk.size
                    wroteAny = true
                    // If the flow was previously throttled near zero window, send a window update ACK once space frees
                    if (drainedBytes >= 32_768 && remaining < MAX_OUTBOUND_QUEUE_BYTES / 2) {
                        drainedBytes = 0
                        synchronized(session.stateLock) {
                            if (session.state != TcpState.CLOSED) {
                                sendTcpControl(session, TCP_ACK)
                            }
                        }
                    }
                }
                if (wroteAny) {
                    out.flush()
                    session.lastActivityMs = System.currentTimeMillis()
                }
                if (session.outboundShutdownPending.get() && session.outboundQueue.isEmpty()) {
                    if (session.outboundShutdownPending.compareAndSet(true, false)) {
                        runCatching { session.socket?.shutdownOutput() }
                    }
                }
                session.outboundDrainActive.set(false)
                // Re-check race: if new packets arrived right before clearing outboundDrainActive, re-acquire
                val hasMore = session.outboundQueue.isNotEmpty() || session.outboundShutdownPending.get()
                if (!hasMore || !session.outboundDrainActive.compareAndSet(false, true)) {
                    break
                }
            }
        } catch (_: Exception) {
            session.outboundDrainActive.set(false)
            sessions.remove(session.key)
            closeSession(session, sendRst = true)
        }
    }

    private fun connectTcpThroughSocks(session: TcpSession) {
        var sock: Socket? = null
        try {
            // If Android/apps send DNS-over-TCP (53) or DoT (853) to our virtual TUN DNS gateway (10.10.0.1),
            // transparently rewrite the upstream SOCKS5 target to 1.1.1.1 so TCP DNS never fails!
            val isVirtualDnsGateway = session.remoteIpBytes[0] == 10.toByte() &&
                session.remoteIpBytes[1] == 10.toByte() &&
                session.remoteIpBytes[2] == 0.toByte() &&
                session.remoteIpBytes[3] == 1.toByte() &&
                (session.key.dstPort == 53 || session.key.dstPort == 853)
            val dialIp = if (isVirtualDnsGateway) effectiveDnsUpstreams.first() else session.remoteIpBytes
            val mtpIp = resolvedMtprotoIpv4
            val protectFn = protectSocket
            val isDirectMtprotoServer = mtpIp != null &&
                protectFn != null &&
                session.key.dstPort == mtprotoPort &&
                session.remoteIpBytes.contentEquals(mtpIp)
            sock = if (isDirectMtprotoServer) {
                runCatching {
                    Socket().apply {
                        protectFn?.invoke(this)
                        tcpNoDelay = true
                        connect(
                            InetSocketAddress(java.net.InetAddress.getByAddress(mtpIp!!), mtprotoPort),
                            SOCKS_CONNECT_TIMEOUT_MS,
                        )
                    }
                }.getOrNull() ?: openSocks5TcpTunnel(
                    targetIp = dialIp,
                    targetPort = session.key.dstPort,
                    connectTimeoutMs = SOCKS_CONNECT_TIMEOUT_MS,
                )
            } else {
                openSocks5TcpTunnel(
                    targetIp = dialIp,
                    targetPort = session.key.dstPort,
                    connectTimeoutMs = SOCKS_CONNECT_TIMEOUT_MS,
                )
            }
            if (!running.get() || session.state == TcpState.CLOSED) {
                runCatching { sock.close() }
                return
            }
            runCatching {
                sock.tcpNoDelay = true
                sock.trafficClass = IPTOS_LOWDELAY
                // Shallow send buffer prevents bufferbloat under load while keeping high throughput
                sock.sendBufferSize = 65_536
                sock.receiveBufferSize = 131_072
                sock.keepAlive = true
            }
            session.socket = sock
            session.socketOut = sock.getOutputStream()

            synchronized(session.stateLock) {
                if (session.state == TcpState.CLOSED) {
                    runCatching { sock.close() }
                    return
                }
                session.state = TcpState.ESTABLISHED
                sendTcpPacket(
                    srcIp = session.remoteIpBytes,
                    srcPort = session.key.dstPort,
                    dstIp = session.clientIpBytes,
                    dstPort = session.key.srcPort,
                    seq = session.serverSeq,
                    ack = session.clientNextSeq,
                    flags = TCP_SYN or TCP_ACK,
                    window = LOCAL_WINDOW,
                    includeMssOption = true,
                    wscaleShift = if (session.wscaleEnabled) LOCAL_WINDOW_SCALE else -1,
                )
                session.serverSeq = (session.serverSeq + 1L) and 0xFFFFFFFFL
            }

            // Stream data from remote server (via Psiphon SOCKS5) back to the Android kernel TUN
            // Read large bursts (up to 16 * MSS) and segment smoothly to maximize sustained throughput.
            val input = BufferedInputStream(sock.getInputStream(), 65_536)
            val burstBuf = ByteArray(MSS * 16)
            while (running.get() && session.state != TcpState.CLOSED) {
                val n = input.read(burstBuf)
                if (n < 0) break
                if (n == 0) continue

                session.lastActivityMs = System.currentTimeMillis()
                var offset = 0
                while (offset < n && running.get() && session.state != TcpState.CLOSED) {
                    val segLen = (n - offset).coerceAtMost(MSS)
                    waitForClientWindow(session, segLen)
                    if (!running.get() || session.state == TcpState.CLOSED) break
                    val isLastSeg = (offset + segLen) >= n
                    val segFlags = if (isLastSeg) (TCP_PSH or TCP_ACK) else TCP_ACK

                    synchronized(session.stateLock) {
                        if (session.state == TcpState.CLOSED) break
                        sendTcpPacket(
                            srcIp = session.remoteIpBytes,
                            srcPort = session.key.dstPort,
                            dstIp = session.clientIpBytes,
                            dstPort = session.key.srcPort,
                            seq = session.serverSeq,
                            ack = session.clientNextSeq,
                            flags = segFlags,
                            window = session.advertisedLocalWindow(),
                            payload = burstBuf,
                            payloadOffset = offset,
                            payloadLen = segLen,
                        )
                        session.serverSeq = (session.serverSeq + segLen.toLong()) and 0xFFFFFFFFL
                    }
                    offset += segLen
                }
            }

            // Remote closed gracefully -> send FIN+ACK to app
            synchronized(session.stateLock) {
                if (session.state != TcpState.CLOSED && !session.serverFinSent) {
                    session.serverFinSent = true
                    session.state = TcpState.FIN_WAIT
                    sendTcpPacket(
                        srcIp = session.remoteIpBytes,
                        srcPort = session.key.dstPort,
                        dstIp = session.clientIpBytes,
                        dstPort = session.key.srcPort,
                        seq = session.serverSeq,
                        ack = session.clientNextSeq,
                        flags = TCP_FIN or TCP_ACK,
                        window = session.advertisedLocalWindow(),
                    )
                    session.serverSeq = (session.serverSeq + 1L) and 0xFFFFFFFFL
                }
            }
        } catch (_: Exception) {
            sessions.remove(session.key)
            closeSession(session, sendRst = true)
        }
    }

    private fun waitForClientWindow(session: TcpSession, neededBytes: Int) {
        val startMs = System.currentTimeMillis()
        val deadline = startMs + 2_500L
        var probedZeroWindow = false
        while (running.get() && session.state != TcpState.CLOSED) {
            val inFlight = (session.serverSeq - session.clientAckedSeq).toInt().coerceAtLeast(0)
            val rawWin = session.clientWindow.coerceAtLeast(0)
            val scaledWin = if (rawWin == 0) {
                0L
            } else {
                (rawWin.toLong() shl session.clientWindowShift).coerceAtLeast(65_535L)
            }
            if (inFlight.toLong() + neededBytes.toLong() <= scaledWin) {
                return
            }
            val now = System.currentTimeMillis()
            if (now >= deadline) return
            if (rawWin == 0 && !probedZeroWindow && now - startMs >= 350L) {
                probedZeroWindow = true
                synchronized(session.stateLock) {
                    if (session.state != TcpState.CLOSED) {
                        sendTcpControl(session, TCP_ACK)
                    }
                }
            }
            synchronized(session.windowLock) {
                runCatching { session.windowLock.wait(5L) }
            }
        }
    }

    private fun closeSession(session: TcpSession, sendRst: Boolean) {
        synchronized(session.stateLock) {
            if (session.state == TcpState.CLOSED) return
            session.state = TcpState.CLOSED
            if (sendRst) {
                sendTcpPacket(
                    srcIp = session.remoteIpBytes,
                    srcPort = session.key.dstPort,
                    dstIp = session.clientIpBytes,
                    dstPort = session.key.srcPort,
                    seq = session.serverSeq,
                    ack = session.clientNextSeq,
                    flags = TCP_RST or TCP_ACK,
                    window = 0,
                )
            }
            session.outOfOrder.clear()
        }
        session.outboundQueue.clear()
        session.outboundQueuedBytes.set(0)
        session.outboundShutdownPending.set(false)
        synchronized(session.windowLock) {
            session.windowLock.notifyAll()
        }
        runCatching { session.socket?.close() }
        session.socket = null
        session.socketOut = null
    }

    private fun cleanupIdleSessions() {
        val now = System.currentTimeMillis()
        sessions.entries.forEach { (key, s) ->
            val expired = (now - s.lastActivityMs) > SESSION_IDLE_TIMEOUT_MS ||
                (s.state == TcpState.FIN_WAIT && (now - s.lastActivityMs) > 6_000L)
            if (expired) {
                if (sessions.remove(key, s)) {
                    closeSession(s, sendRst = false)
                }
            }
        }
        dnsCache.entries.removeIf { it.value.staleUntilMs < now }
        if (muxEnabled) {
            val staleSocks = mutableListOf<WarmSocksLane>()
            muxSocksPool.removeIf { lane ->
                val expired = (now - lane.createdAtMs) > MUX_SOCKET_TTL_MS || lane.socket.isClosed
                if (expired) staleSocks.add(lane)
                expired
            }
            staleSocks.forEach { runCatching { it.socket.close() } }

            val staleDns = mutableListOf<PersistentDnsChannel>()
            muxDnsPool.removeIf { ch ->
                val expired = (now - ch.lastUsedMs) > MUX_DNS_IDLE_TTL_MS || ch.socket.isClosed
                if (expired) staleDns.add(ch)
                expired
            }
            staleDns.forEach { runCatching { it.socket.close() } }

            scheduleMuxPoolRefill()
            scheduleDnsPoolPrewarm()
        }
    }

    private fun evictOldestSession() {
        val oldest = sessions.entries.minByOrNull { it.value.lastActivityMs } ?: return
        if (sessions.remove(oldest.key, oldest.value)) {
            closeSession(oldest.value, sendRst = true)
        }
    }

    // ---- UDP Handling (DNS-over-TCP via SOCKS5 + Instant QUIC->TCP Fallback) ----

    private fun handleUdpPacket(pkt: ByteArray, ihl: Int, totalLen: Int) {
        if (totalLen < ihl + 8) return
        val srcPort = readU16(pkt, ihl)
        val dstPort = readU16(pkt, ihl + 2)
        val udpLen = readU16(pkt, ihl + 4).coerceAtMost(totalLen - ihl)
        if (udpLen < 8) return

        val clientIpBytes = pkt.copyOfRange(12, 16)
        val remoteIpBytes = pkt.copyOfRange(16, 20)

        if (dstPort == 53) {
            val dnsPayload = pkt.copyOfRange(ihl + 8, ihl + udpLen)
            if (dnsPayload.size < 12) return

            // Stale-While-Revalidate DNS cache: instant <1ms reply for fresh AND stale entries!
            val cacheKey = buildDnsCacheKey(dnsPayload)
            val now = System.currentTimeMillis()
            val cached = if (cacheKey != null) dnsCache[cacheKey] else null
            if (cached != null && cached.staleUntilMs > now && cached.replyPayload.size >= 12) {
                val reply = cached.replyPayload.copyOf()
                reply[0] = dnsPayload[0]
                reply[1] = dnsPayload[1]
                sendUdpPacket(
                    srcIp = remoteIpBytes,
                    srcPort = 53,
                    dstIp = clientIpBytes,
                    dstPort = srcPort,
                    payload = reply,
                )
                // If past fresh TTL, refresh silently in background without adding any latency
                if (cacheKey != null && now >= cached.freshUntilMs && cached.refreshing.compareAndSet(false, true)) {
                    if (activeDnsCounter.get() < 48) {
                        activeDnsCounter.incrementAndGet()
                        runCatching {
                            ioPool.execute {
                                try {
                                    val fresh = resolveDnsViaSocksTcp(dnsPayload)
                                    if (fresh != null && running.get()) {
                                        val ts = System.currentTimeMillis()
                                        dnsCache[cacheKey] = CachedDnsEntry(
                                            replyPayload = fresh.copyOf(),
                                            freshUntilMs = ts + DNS_CACHE_FRESH_TTL_MS,
                                            staleUntilMs = ts + DNS_CACHE_STALE_TTL_MS,
                                        )
                                    }
                                } finally {
                                    cached.refreshing.set(false)
                                    activeDnsCounter.decrementAndGet()
                                }
                            }
                        }.onFailure {
                            cached.refreshing.set(false)
                            activeDnsCounter.decrementAndGet()
                        }
                    } else {
                        cached.refreshing.set(false)
                    }
                }
                return
            }

            if (activeDnsCounter.get() >= 48) return
            activeDnsCounter.incrementAndGet()
            ioPool.execute {
                try {
                    val reply = resolveDnsViaSocksTcp(dnsPayload)
                    if (reply != null && running.get()) {
                        if (cacheKey != null && dnsCache.size < 1024) {
                            val ts = System.currentTimeMillis()
                            dnsCache[cacheKey] = CachedDnsEntry(
                                replyPayload = reply.copyOf(),
                                freshUntilMs = ts + DNS_CACHE_FRESH_TTL_MS,
                                staleUntilMs = ts + DNS_CACHE_STALE_TTL_MS,
                            )
                        }
                        sendUdpPacket(
                            srcIp = remoteIpBytes,
                            srcPort = 53,
                            dstIp = clientIpBytes,
                            dstPort = srcPort,
                            payload = reply,
                        )
                    }
                } finally {
                    activeDnsCounter.decrementAndGet()
                }
            }
        } else {
            // Reply ICMP Port Unreachable so QUIC/UDP:443 apps (Chrome, YouTube, Instagram, Telegram)
            // fall back immediately to TCP through our SOCKS5 tunnel instead of stalling on UDP timeout.
            sendIcmpPortUnreachable(
                origPkt = pkt,
                ihl = ihl,
                totalLen = totalLen,
                srcIp = remoteIpBytes,
                dstIp = clientIpBytes,
            )
        }
    }

    private fun resolveDnsViaSocksTcp(query: ByteArray): ByteArray? {
        val framed = ByteArray(query.size + 2)
        framed[0] = ((query.size ushr 8) and 0xFF).toByte()
        framed[1] = (query.size and 0xFF).toByte()
        System.arraycopy(query, 0, framed, 2, query.size)

        // MUX fast path: reuse a live persistent DNS-over-TCP channel (0ms TCP+SOCKS5 handshake!)
        if (muxEnabled && effectiveMaxDnsChannels > 0) {
            val now = System.currentTimeMillis()
            while (true) {
                val pooled = muxDnsPool.poll() ?: break
                if (pooled.socket.isClosed || (now - pooled.lastUsedMs) > MUX_DNS_IDLE_TTL_MS) {
                    runCatching { pooled.socket.close() }
                    continue
                }
                try {
                    pooled.socket.soTimeout = DNS_TIMEOUT_MS
                    pooled.out.write(framed)
                    pooled.out.flush()
                    val replyLen = pooled.din.readUnsignedShort()
                    if (replyLen in 12..4096) {
                        val reply = ByteArray(replyLen)
                        pooled.din.readFully(reply)
                        pooled.lastUsedMs = System.currentTimeMillis()
                        if (running.get() && muxDnsPool.size < effectiveMaxDnsChannels) {
                            muxDnsPool.offer(pooled)
                        } else {
                            runCatching { pooled.socket.close() }
                        }
                        return reply
                    }
                    runCatching { pooled.socket.close() }
                } catch (_: Exception) {
                    runCatching { pooled.socket.close() }
                }
            }
        }

        // Cold DNS fast path: race top 2 configured/default DNS upstreams concurrently and return the first valid response!
        val primaryUpstreams = effectiveDnsUpstreams.take(2)
        val winner = CompletableFuture<ByteArray?>()
        val remaining = AtomicInteger(primaryUpstreams.size)
        for (upstreamIp in primaryUpstreams) {
            runCatching {
                ioPool.execute {
                    var sock: Socket? = null
                    try {
                        if (winner.isDone || !running.get()) return@execute
                        sock = openSocks5TcpTunnel(
                            targetIp = upstreamIp,
                            targetPort = 53,
                            connectTimeoutMs = DNS_TIMEOUT_MS,
                        )
                        sock.soTimeout = DNS_TIMEOUT_MS
                        val out = sock.getOutputStream()
                        val din = DataInputStream(sock.getInputStream())
                        out.write(framed)
                        out.flush()

                        val replyLen = din.readUnsignedShort()
                        if (replyLen in 12..4096) {
                            val reply = ByteArray(replyLen)
                            din.readFully(reply)
                            if (muxEnabled && running.get() && muxDnsPool.size < effectiveMaxDnsChannels) {
                                muxDnsPool.offer(
                                    PersistentDnsChannel(
                                        socket = sock,
                                        out = out,
                                        din = din,
                                        lastUsedMs = System.currentTimeMillis(),
                                    ),
                                )
                                sock = null
                            }
                            winner.complete(reply)
                            return@execute
                        }
                    } catch (_: Exception) {
                        // Ignore loser/timeout
                    } finally {
                        runCatching { sock?.close() }
                        if (remaining.decrementAndGet() == 0 && !winner.isDone) {
                            winner.complete(null)
                        }
                    }
                }
            }.onFailure {
                if (remaining.decrementAndGet() == 0 && !winner.isDone) {
                    winner.complete(null)
                }
            }
        }

        val raced = runCatching { winner.get(DNS_TIMEOUT_MS.toLong() + 150L, TimeUnit.MILLISECONDS) }.getOrNull()
        if (raced != null) return raced

        // Final fallback to last DNS upstream (e.g. Quad9 9.9.9.9)
        val fallbackIp = effectiveDnsUpstreams.lastOrNull() ?: return null
        var sock: Socket? = null
        return try {
            sock = openSocks5TcpTunnel(
                targetIp = fallbackIp,
                targetPort = 53,
                connectTimeoutMs = DNS_TIMEOUT_MS,
            )
            sock.soTimeout = DNS_TIMEOUT_MS
            val out = sock.getOutputStream()
            val din = DataInputStream(sock.getInputStream())
            out.write(framed)
            out.flush()
            val replyLen = din.readUnsignedShort()
            if (replyLen in 12..4096) {
                ByteArray(replyLen).also { din.readFully(it) }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { sock?.close() }
        }
    }

    private fun buildDnsCacheKey(query: ByteArray): String? {
        if (query.size < 16 || query.size > 512) return null
        // Skip first 2-byte transaction ID; preserve flags + question section
        val sb = StringBuilder((query.size - 2) * 2)
        for (i in 2 until query.size) {
            val v = query[i].toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    // ---- SOCKS5 Client Handshake (MUX Pre-Greeted Fast Path) ----

    private fun openSocks5TcpTunnel(
        targetIp: ByteArray,
        targetPort: Int,
        connectTimeoutMs: Int,
    ): Socket {
        // CONNECT request: VER=5, CMD=1 (CONNECT), RSV=0, ATYP=1 (IPv4), DST.ADDR(4), DST.PORT(2)
        val req = byteArrayOf(
            0x05,
            0x01,
            0x00,
            0x01,
            targetIp[0],
            targetIp[1],
            targetIp[2],
            targetIp[3],
            ((targetPort ushr 8) and 0xFF).toByte(),
            (targetPort and 0xFF).toByte(),
        )

        var attempts = 0
        var lastErr: Exception? = null
        while (attempts < 2) {
            attempts++
            val sock = if (attempts == 1) {
                acquireGreetedSocks5Socket(connectTimeoutMs)
            } else {
                openGreetedSocks5Socket(connectTimeoutMs)
            }
            try {
                sock.soTimeout = connectTimeoutMs
                val out = sock.getOutputStream()
                val inp = sock.getInputStream()

                out.write(req)
                out.flush()

                val repHeader = ByteArray(4)
                readExact(inp, repHeader, 4)
                if (repHeader[0] != 0x05.toByte() || repHeader[1] != 0x00.toByte()) {
                    throw IllegalStateException("SOCKS5 CONNECT failed code=${repHeader[1].toInt() and 0xFF}")
                }

                when (repHeader[3].toInt() and 0xFF) {
                    0x01 -> readExact(inp, ByteArray(6), 6)
                    0x03 -> {
                        val domainLen = inp.read()
                        if (domainLen < 0) throw EOFException("SOCKS5 domain len EOF")
                        readExact(inp, ByteArray(domainLen + 2), domainLen + 2)
                    }
                    0x04 -> readExact(inp, ByteArray(18), 18)
                    else -> throw IllegalStateException("Unknown SOCKS5 ATYP")
                }

                sock.soTimeout = 0
                return sock
            } catch (e: Exception) {
                runCatching { sock.close() }
                lastErr = e
                // If a pooled pre-greeted socket expired mid-flight, retry once on a fresh socket
                if (!muxEnabled || attempts >= 2) break
            }
        }
        throw lastErr ?: IllegalStateException("SOCKS5 CONNECT failed")
    }

    private fun readExact(inp: InputStream, buf: ByteArray, count: Int) {
        var offset = 0
        while (offset < count) {
            val r = inp.read(buf, offset, count - offset)
            if (r < 0) throw EOFException("Unexpected EOF during SOCKS5 handshake")
            offset += r
        }
    }

    // ---- Packet Builders & Checksums ----

    private fun sendTcpControl(session: TcpSession, flags: Int) {
        sendTcpPacket(
            srcIp = session.remoteIpBytes,
            srcPort = session.key.dstPort,
            dstIp = session.clientIpBytes,
            dstPort = session.key.srcPort,
            seq = session.serverSeq,
            ack = session.clientNextSeq,
            flags = flags,
            window = session.advertisedLocalWindow(),
        )
    }

    private fun sendTcpPacket(
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        window: Int,
        payload: ByteArray? = null,
        payloadOffset: Int = 0,
        payloadLen: Int = 0,
        includeMssOption: Boolean = false,
        wscaleShift: Int = -1,
    ) {
        val includeWscale = includeMssOption && wscaleShift >= 0
        val tcpHeaderLen = when {
            includeWscale -> 28 // 20 base + 4 MSS + 1 NOP + 3 WScale
            includeMssOption -> 24
            else -> 20
        }
        val tcpLen = tcpHeaderLen + payloadLen
        val totalLen = 20 + tcpLen
        val pkt = ByteArray(totalLen)

        writeIpv4Header(pkt, totalLen, IP_PROTO_TCP, srcIp, dstIp)

        // TCP header at offset 20
        writeU16(pkt, 20, srcPort)
        writeU16(pkt, 22, dstPort)
        writeU32(pkt, 24, seq)
        writeU32(pkt, 28, ack)
        pkt[32] = (((tcpHeaderLen / 4) shl 4) and 0xF0).toByte()
        pkt[33] = (flags and 0xFF).toByte()
        writeU16(pkt, 34, window.coerceIn(0, 65_535))
        // checksum at 36..37 filled below
        // urgent pointer at 38..39 = 0
        if (includeMssOption) {
            pkt[40] = 0x02 // Kind = MSS
            pkt[41] = 0x04 // Length = 4
            writeU16(pkt, 42, MSS)
            if (includeWscale) {
                pkt[44] = 0x01 // Kind = NOP (alignment)
                pkt[45] = 0x03 // Kind = Window Scale
                pkt[46] = 0x03 // Length = 3
                pkt[47] = wscaleShift.coerceIn(0, 14).toByte()
            }
        }
        if (payload != null && payloadLen > 0) {
            System.arraycopy(payload, payloadOffset, pkt, 20 + tcpHeaderLen, payloadLen)
        }

        val tcpChecksum = computeTransportChecksum(srcIp, dstIp, IP_PROTO_TCP, pkt, 20, tcpLen)
        writeU16(pkt, 36, tcpChecksum)

        writeTunPacket(pkt)
    }

    private fun sendUdpPacket(
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        payload: ByteArray,
    ) {
        val udpLen = 8 + payload.size
        val totalLen = 20 + udpLen
        val pkt = ByteArray(totalLen)

        writeIpv4Header(pkt, totalLen, IP_PROTO_UDP, srcIp, dstIp)

        writeU16(pkt, 20, srcPort)
        writeU16(pkt, 22, dstPort)
        writeU16(pkt, 24, udpLen)
        System.arraycopy(payload, 0, pkt, 28, payload.size)

        val rawSum = computeTransportChecksum(srcIp, dstIp, IP_PROTO_UDP, pkt, 20, udpLen)
        writeU16(pkt, 26, if (rawSum == 0) 0xFFFF else rawSum)

        writeTunPacket(pkt)
    }

    private fun sendIcmpPortUnreachable(
        origPkt: ByteArray,
        ihl: Int,
        totalLen: Int,
        srcIp: ByteArray,
        dstIp: ByteArray,
    ) {
        val quotedLen = (ihl + 8).coerceAtMost(totalLen)
        val icmpLen = 8 + quotedLen
        val pktTotalLen = 20 + icmpLen
        val pkt = ByteArray(pktTotalLen)

        writeIpv4Header(pkt, pktTotalLen, IP_PROTO_ICMP, srcIp, dstIp)
        pkt[20] = 3 // Destination Unreachable
        pkt[21] = 3 // Port Unreachable
        // bytes 22..23 checksum, bytes 24..27 unused 0
        System.arraycopy(origPkt, 0, pkt, 28, quotedLen)

        val icmpSum = computeOnesComplementChecksum(pkt, 20, icmpLen)
        writeU16(pkt, 22, icmpSum)

        writeTunPacket(pkt)
    }

    private fun writeIpv4Header(
        pkt: ByteArray,
        totalLen: Int,
        protocol: Int,
        srcIp: ByteArray,
        dstIp: ByteArray,
    ) {
        pkt[0] = 0x45
        pkt[1] = 0x00
        writeU16(pkt, 2, totalLen)
        writeU16(pkt, 4, ipIdCounter.incrementAndGet() and 0xFFFF)
        pkt[6] = 0x40 // DF
        pkt[7] = 0x00
        pkt[8] = 64 // TTL
        pkt[9] = protocol.toByte()
        pkt[10] = 0
        pkt[11] = 0
        System.arraycopy(srcIp, 0, pkt, 12, 4)
        System.arraycopy(dstIp, 0, pkt, 16, 4)

        val ipSum = computeOnesComplementChecksum(pkt, 0, 20)
        writeU16(pkt, 10, ipSum)
    }

    private fun writeTunPacket(pkt: ByteArray) {
        val out = tunOut ?: return
        if (!running.get()) return
        synchronized(tunWriteLock) {
            runCatching { out.write(pkt) }
        }
    }

    private fun computeTransportChecksum(
        srcIp: ByteArray,
        dstIp: ByteArray,
        protocol: Int,
        buf: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        var sum = 0L
        sum += ((srcIp[0].toInt() and 0xFF) shl 8) or (srcIp[1].toInt() and 0xFF)
        sum += ((srcIp[2].toInt() and 0xFF) shl 8) or (srcIp[3].toInt() and 0xFF)
        sum += ((dstIp[0].toInt() and 0xFF) shl 8) or (dstIp[1].toInt() and 0xFF)
        sum += ((dstIp[2].toInt() and 0xFF) shl 8) or (dstIp[3].toInt() and 0xFF)
        sum += (protocol and 0xFF)
        sum += (length and 0xFFFF)

        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) {
            sum += (buf[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    private fun computeOnesComplementChecksum(buf: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) {
            sum += (buf[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    private fun readU16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun readI32(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    private fun readU32(buf: ByteArray, offset: Int): Long =
        readI32(buf, offset).toLong() and 0xFFFFFFFFL

    private fun writeU16(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 1] = (value and 0xFF).toByte()
    }

    private fun writeU32(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = ((value ushr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }
}

private val HEX_CHARS = charArrayOf(
    '0', '1', '2', '3', '4', '5', '6', '7',
    '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
)
