package com.example.vpn

import com.example.data.DnsHunterEngine
import com.example.data.MtprotoProxyUtils
import com.example.data.MtprotoSecretKind
import com.example.data.NetworkUtils
import com.example.model.DpiEvasionMode
import com.example.model.LogLevel
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Full-Device Direct MTProto SOCKS5 Engine (NO Psiphon).
 *
 * Runs inside `:vpn` and serves [PhoenixTun2Socks] on `127.0.0.1:<port>`:
 *  1. **Telegram DC Traffic (`149.154.160.0/20`, `91.108.x.x`, `95.161.64.0/20`):**
 *     Transparently intercepts Telegram's obfuscated2 TCP streams and re-encapsulates them
 *     over the user's configured MTProto proxy (real AES-256-CTR + SHA-256 key derivation +
 *     `ee` FakeTLS ClientHello/TLS-1.3 record framing, `dd` padded, or standard 32-hex) via
 *     `VpnService.protect()` sockets — so Telegram works seamlessly without setting a proxy
 *     inside Telegram itself.
 *  2. **Direct MTProto Proxy Endpoint:**
 *     If Telegram or another app dials the MTProto server directly, relays via a protected
 *     direct TCP socket without double-wrapping.
 *  3. **All Other Device Traffic (Web/Apps/DNS-over-TCP):**
 *     Routes through protected direct sockets with optional Custom/DNS Hunter DNS resolution
 *     and [PhoenixDpiEvasionProxy] TLS ClientHello Anti-DPI fragmentation — keeping the entire
 *     device online through the Android VPN interface without starting Psiphon.
 */
class PhoenixMtprotoDirectServer(
    private val listenPort: Int,
    private val lanProxyEnabled: Boolean,
    private val mtprotoHost: String,
    private val mtprotoPort: Int,
    private val mtprotoSecret: String,
    private val dpiEvasionMode: DpiEvasionMode,
    private val dpiFragmentSize: Int,
    private val dpiJitterMs: Int,
    private val customDnsResolvers: List<String> = emptyList(),
    private val protectDatagram: ((DatagramSocket) -> Boolean)? = null,
    private val protectSocket: (Socket) -> Boolean,
    private val onLog: (LogLevel, String) -> Unit,
    private val onBytesUpdate: (sentDelta: Long, recvDelta: Long) -> Unit,
) {
    companion object {
        private const val CONNECT_TIMEOUT_MS = 7_000
        private const val RELAY_BUFFER_SIZE = 32 * 1024
        private const val FAKE_TLS_MAX_RECORD = 16_384
        private const val STATS_FLUSH_INTERVAL_MS = 900L

        private val secureRandom = SecureRandom()

        private fun isObfuscated2Tag(b0: Byte, b1: Byte, b2: Byte, b3: Byte): Boolean {
            val u0 = b0.toInt() and 0xFF
            val u1 = b1.toInt() and 0xFF
            val u2 = b2.toInt() and 0xFF
            val u3 = b3.toInt() and 0xFF
            return (u0 == 0xEF && u1 == 0xEF && u2 == 0xEF && u3 == 0xEF) ||
                (u0 == 0xEE && u1 == 0xEE && u2 == 0xEE && u3 == 0xEE) ||
                (u0 == 0xDD && u1 == 0xDD && u2 == 0xDD && u3 == 0xDD)
        }

        private fun inferTelegramDcId(ip: String): Int {
            val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size != 4) return 2
            val a = parts[0]
            val b = parts[1]
            val c = parts[2]
            val d = parts[3]
            return when {
                a == 149 && b == 154 && c == 175 && d in 50..59 -> 1
                a == 149 && b == 154 && c == 175 && d in 100..119 -> 3
                a == 149 && b == 154 && c == 167 && d == 91 -> 4
                a == 149 && b == 154 && c == 167 -> 2
                a == 149 && b == 154 && c == 171 -> 5
                a == 149 && b == 154 && c in 164..166 -> 4
                a == 91 && b == 108 && c in 56..59 -> 5
                a == 91 && b == 108 && c in 4..7 -> 4
                a == 91 && b == 108 && c in 8..11 -> 2
                a == 95 && b == 161 && c == 76 -> 2
                else -> 2
            }
        }

        private fun hexToBytes(hex: String): ByteArray {
            val clean = hex.trim()
            if (clean.length % 2 != 0) return ByteArray(0)
            return ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }

        private fun sha256(a: ByteArray, b: ByteArray): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(a)
            md.update(b)
            return md.digest()
        }

        private fun newAesCtrCipher(key: ByteArray, iv: ByteArray, encrypt: Boolean): Cipher {
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            val mode = if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE
            cipher.init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            return cipher
        }

        private fun isForbiddenInitPrefix(buf: ByteArray): Boolean {
            val b0 = buf[0].toInt() and 0xFF
            if (b0 == 0xEF) return true
            val first4 = ((buf[0].toInt() and 0xFF) shl 24) or
                ((buf[1].toInt() and 0xFF) shl 16) or
                ((buf[2].toInt() and 0xFF) shl 8) or
                (buf[3].toInt() and 0xFF)
            if (first4 == 0x48454144 || // HEAD
                first4 == 0x504F5354 || // POST
                first4 == 0x47455420 || // GET_
                first4 == 0x4F505449 || // OPTI
                first4 == 0x16030102 || // TLS
                first4 == 0xDDDDDDDD.toInt() ||
                first4 == 0xEEEEEEEE.toInt()
            ) {
                return true
            }
            if (buf[4] == 0.toByte() && buf[5] == 0.toByte() && buf[6] == 0.toByte() && buf[7] == 0.toByte()) {
                return true
            }
            return false
        }
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var statsThread: Thread? = null
    private var workerPool: ExecutorService? = null

    private val pendingSentBytes = AtomicLong(0L)
    private val pendingRecvBytes = AtomicLong(0L)
    private val telegramTunneledCount = AtomicLong(0L)
    private val directRoutedCount = AtomicLong(0L)

    @Volatile
    private var cachedProxyIps: Set<String> = emptySet()

    @Volatile
    var actualPort: Int = 0
        private set

    fun isRunning(): Boolean = running.get()

    /**
     * Verifies reachability (and FakeTLS handshake if `ee` secret) to the MTProto server
     * using a `VpnService.protect()` socket BEFORE switching the device VPN into Direct Mode.
     */
    fun verifyMtprotoServer(): Pair<Boolean, String> {
        val cleanHost = mtprotoHost.trim()
        if (cleanHost.isBlank() || mtprotoPort !in 1..65535) {
            return false to "Invalid MTProto server host or port."
        }
        val normalizedHex = MtprotoProxyUtils.normalizeSecretToHex(mtprotoSecret)
        val (kind, fakeTlsSni) = MtprotoProxyUtils.decodeSecretInfo(normalizedHex)
        if (kind == MtprotoSecretKind.INVALID) {
            return false to "Invalid MTProto secret (must be 32-hex, dd..., or ee... FakeTLS)."
        }

        val addrs = resolveTargetAddresses(cleanHost)
        if (addrs.isEmpty()) {
            return false to "Could not resolve MTProto host $cleanHost."
        }
        cachedProxyIps = addrs.mapNotNull { it.hostAddress?.let(NetworkUtils::normalizeIpLiteral) }.toSet()

        var lastError = "Connection failed"
        for (addr in addrs.take(3)) {
            val sock = Socket()
            try {
                protectSocket(sock)
                sock.tcpNoDelay = true
                sock.soTimeout = CONNECT_TIMEOUT_MS
                val startNs = System.nanoTime()
                sock.connect(InetSocketAddress(addr, mtprotoPort), CONNECT_TIMEOUT_MS)
                val tcpMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)

                if (kind == MtprotoSecretKind.EE_FAKE_TLS) {
                    val clientHello = MtprotoProxyUtils.buildFakeTlsClientHello(normalizedHex, fakeTlsSni)
                    if (clientHello == null) {
                        lastError = "Invalid FakeTLS secret payload"
                        continue
                    }
                    sock.getOutputStream().write(clientHello)
                    sock.getOutputStream().flush()
                    val firstByte = sock.getInputStream().read()
                    if (firstByte != 0x16) {
                        lastError = "FakeTLS handshake rejected (byte=$firstByte)"
                        continue
                    }
                }
                val sniSuffix = if (fakeTlsSni.isNotBlank()) " • FakeTLS($fakeTlsSni)" else ""
                return true to "MTProto server reachable in ${tcpMs}ms (${addr.hostAddress}:$mtprotoPort$sniSuffix)"
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
            } finally {
                runCatching { sock.close() }
            }
        }
        return false to "MTProto server unreachable ($cleanHost:$mtprotoPort): $lastError"
    }

    @Throws(IOException::class)
    fun start(): Int {
        if (running.getAndSet(true)) return actualPort

        val bindAddr = if (lanProxyEnabled) {
            InetAddress.getByName("0.0.0.0")
        } else {
            InetAddress.getByName("127.0.0.1")
        }

        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddr, listenPort), 256)
            }
        } catch (_: Exception) {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddr, 0), 256)
            }
        }
        serverSocket = ss
        actualPort = ss.localPort

        // Pre-warm MTProto proxy IP cache
        if (cachedProxyIps.isEmpty()) {
            val resolved = runCatching { resolveTargetAddresses(mtprotoHost.trim()) }.getOrDefault(emptyList())
            cachedProxyIps = resolved.mapNotNull { it.hostAddress?.let(NetworkUtils::normalizeIpLiteral) }.toSet()
        }

        workerPool = ThreadPoolExecutor(
            12,
            160,
            25L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            ThreadPoolExecutor.CallerRunsPolicy(),
        )

        acceptThread = Thread({
            while (running.get()) {
                val client = try {
                    ss.accept()
                } catch (_: Exception) {
                    if (!running.get()) break
                    continue
                }
                try {
                    workerPool?.execute { handleSocks5Client(client) }
                } catch (_: Exception) {
                    runCatching { client.close() }
                }
            }
        }, "phoenix-mtproto-direct-accept").apply {
            isDaemon = true
            start()
        }

        statsThread = Thread({
            while (running.get()) {
                try {
                    Thread.sleep(STATS_FLUSH_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running.get()) break
                val s = pendingSentBytes.getAndSet(0L)
                val r = pendingRecvBytes.getAndSet(0L)
                if (s > 0L || r > 0L) {
                    runCatching { onBytesUpdate(s, r) }
                }
            }
        }, "phoenix-mtproto-direct-stats").apply {
            isDaemon = true
            start()
        }

        val (kind, sni) = MtprotoProxyUtils.decodeSecretInfo(mtprotoSecret)
        val sniTag = if (sni.isNotBlank()) " • SNI=$sni" else ""
        onLog(
            LogLevel.TUNNEL,
            "[MTProto Direct] Local SOCKS5 active on :$actualPort (No Psiphon) | Proxy=$mtprotoHost:$mtprotoPort (${kind.name}$sniTag) | Anti-DPI=${dpiEvasionMode.name}",
        )
        return actualPort
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { statsThread?.interrupt() }
        statsThread = null
        runCatching { acceptThread?.interrupt() }
        acceptThread = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
        actualPort = 0
    }

    private fun handleSocks5Client(client: Socket) {
        var remote: Socket? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = 15_000
            val cin = BufferedInputStream(client.getInputStream(), 16 * 1024)
            val cout = client.getOutputStream()

            // 1. SOCKS5 Greeting
            val ver = cin.read()
            if (ver != 0x05) return
            val nMethods = cin.read()
            if (nMethods <= 0) return
            val methods = ByteArray(nMethods)
            readFully(cin, methods, 0, nMethods)
            cout.write(byteArrayOf(0x05, 0x00)) // NO AUTH
            cout.flush()

            // 2. SOCKS5 Request: VER CMD RSV ATYP DST.ADDR DST.PORT
            val header = ByteArray(4)
            readFully(cin, header, 0, 4)
            if (header[0].toInt() != 0x05 || header[1].toInt() != 0x01) {
                sendSocks5Reply(cout, 0x07) // Command not supported
                return
            }

            val dstHost: String = when (header[3].toInt() and 0xFF) {
                0x01 -> { // IPv4
                    val ipBytes = ByteArray(4)
                    readFully(cin, ipBytes, 0, 4)
                    "${ipBytes[0].toInt() and 0xFF}.${ipBytes[1].toInt() and 0xFF}.${ipBytes[2].toInt() and 0xFF}.${ipBytes[3].toInt() and 0xFF}"
                }
                0x03 -> { // Domain
                    val len = cin.read()
                    if (len <= 0) return
                    val domBytes = ByteArray(len)
                    readFully(cin, domBytes, 0, len)
                    String(domBytes, Charsets.UTF_8)
                }
                0x04 -> { // IPv6
                    val ipBytes = ByteArray(16)
                    readFully(cin, ipBytes, 0, 16)
                    InetAddress.getByAddress(ipBytes).hostAddress ?: return
                }
                else -> {
                    sendSocks5Reply(cout, 0x08) // Address type not supported
                    return
                }
            }
            val portBytes = ByteArray(2)
            readFully(cin, portBytes, 0, 2)
            val dstPort = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
            if (dstPort !in 1..65535) {
                sendSocks5Reply(cout, 0x04)
                return
            }

            val cleanDst = NetworkUtils.normalizeIpLiteral(dstHost)
            val isDirectToMtprotoServer = (
                cleanDst.equals(mtprotoHost.trim(), ignoreCase = true) ||
                    cleanDst in cachedProxyIps
                ) && dstPort == mtprotoPort

            val cleanDstIpv4Bytes = if (DnsHunterEngine.isValidIpv4Literal(cleanDst)) {
                cleanDst.split('.').mapNotNull { it.toIntOrNull()?.toByte() }.toByteArray().takeIf { it.size == 4 }
            } else {
                null
            }
            val isTelegramDc = !isDirectToMtprotoServer &&
                cleanDstIpv4Bytes != null &&
                MtprotoProxyUtils.isTelegramDcIpv4(cleanDstIpv4Bytes)

            if (isTelegramDc) {
                // Accept SOCKS5 first so Telegram sends its 64-byte obfuscated2 init packet
                sendSocks5Reply(cout, 0x00)
                client.soTimeout = 0
                handleTelegramMtprotoBridge(client, cin, cout, cleanDst, dstPort)
            } else {
                // Direct protected TCP socket with optional Custom/Hunter DNS + Anti-DPI ClientHello fragmentation
                val connectStart = System.nanoTime()
                val opened = openProtectedDirectSocket(cleanDst, dstPort)
                if (opened == null) {
                    sendSocks5Reply(cout, 0x05)
                    return
                }
                remote = opened
                val rttMs = ((System.nanoTime() - connectStart) / 1_000_000L).coerceAtLeast(1L)
                sendSocks5Reply(cout, 0x00)
                client.soTimeout = 0
                opened.soTimeout = 0
                directRoutedCount.incrementAndGet()
                relayDirectWithAntiDpi(
                    client = client,
                    cin = cin,
                    cout = cout,
                    remote = opened,
                    applyAntiDpi = !isDirectToMtprotoServer && dpiEvasionMode != DpiEvasionMode.OFF,
                    connectRttMs = rttMs,
                )
            }
        } catch (_: Exception) {
            // Normal client disconnect or handshake timeout
        } finally {
            runCatching { remote?.close() }
            runCatching { client.close() }
        }
    }

    /**
     * Transparently bridges a Telegram app's direct obfuscated2 stream through the configured
     * MTProto proxy (supporting `ee` FakeTLS, `dd` random padding, and standard 32-hex secrets).
     */
    private fun handleTelegramMtprotoBridge(
        client: Socket,
        cin: BufferedInputStream,
        cout: OutputStream,
        telegramDcIp: String,
        telegramDcPort: Int,
    ) {
        // Peek first bytes from Telegram (64 bytes for obfuscated2)
        val firstBuf = ByteArray(64)
        var firstRead = 0
        try {
            client.soTimeout = 8_000
            while (firstRead < 64) {
                val n = cin.read(firstBuf, firstRead, 64 - firstRead)
                if (n <= 0) break
                firstRead += n
                // If client started with TLS ClientHello (0x16 0x03) or HTTP, don't wait for 64 bytes
                if (firstRead >= 2 && firstBuf[0] == 0x16.toByte() && firstBuf[1] == 0x03.toByte()) {
                    break
                }
            }
            client.soTimeout = 0
        } catch (_: Exception) {
            if (firstRead <= 0) return
        }
        if (firstRead <= 0) return

        // Try to decode Telegram client's obfuscated2 header
        var clientDecCipher: Cipher? = null
        var clientEncCipher: Cipher? = null
        var protoTag: ByteArray? = null
        var dcId = inferTelegramDcId(telegramDcIp)

        if (firstRead == 64) {
            val cDecKey = firstBuf.copyOfRange(8, 40)
            val cDecIv = firstBuf.copyOfRange(40, 56)
            val cRev = firstBuf.copyOfRange(8, 56).reversedArray()
            val cEncKey = cRev.copyOfRange(0, 32)
            val cEncIv = cRev.copyOfRange(32, 48)

            val dec = newAesCtrCipher(cDecKey, cDecIv, encrypt = false)
            dec.update(firstBuf, 0, 56) // Advance keystream to offset 56
            val decryptedTail = dec.update(firstBuf, 56, 8)
            if (decryptedTail != null && decryptedTail.size == 8 &&
                isObfuscated2Tag(decryptedTail[0], decryptedTail[1], decryptedTail[2], decryptedTail[3])
            ) {
                clientDecCipher = dec
                clientEncCipher = newAesCtrCipher(cEncKey, cEncIv, encrypt = true)
                protoTag = decryptedTail.copyOfRange(0, 4)
                val parsedDc = (decryptedTail[4].toInt() and 0xFF) or (decryptedTail[5].toInt() shl 8)
                if (parsedDc in -5..5 && parsedDc != 0) {
                    dcId = parsedDc
                }
            }
        }

        // If Telegram didn't send obfuscated2 (e.g. HTTPS CDN or non-obfuscated transport), fall back cleanly to protected direct + Anti-DPI
        if (clientDecCipher == null || clientEncCipher == null || protoTag == null) {
            val fallbackSock = openProtectedDirectSocket(telegramDcIp, telegramDcPort) ?: return
            try {
                fallbackSock.soTimeout = 0
                val rOut = fallbackSock.getOutputStream()
                if (dpiEvasionMode != DpiEvasionMode.OFF) {
                    PhoenixDpiEvasionProxy.writeFirstPacketWithEvasion(
                        out = rOut,
                        data = firstBuf,
                        length = firstRead,
                        mode = dpiEvasionMode,
                        fragmentSize = dpiFragmentSize,
                        jitterMs = dpiJitterMs,
                        connectRttMs = 80L,
                    )
                } else {
                    rOut.write(firstBuf, 0, firstRead)
                    rOut.flush()
                }
                pendingSentBytes.addAndGet(firstRead.toLong())
                relayRawStreams(cin, cout, fallbackSock.getInputStream(), rOut, client, fallbackSock)
            } finally {
                runCatching { fallbackSock.close() }
            }
            return
        }

        // Open protected connection to the user's MTProto proxy server
        val proxySock = openProtectedDirectSocket(mtprotoHost.trim(), mtprotoPort) ?: return
        try {
            proxySock.soTimeout = 10_000
            val normalizedHex = MtprotoProxyUtils.normalizeSecretToHex(mtprotoSecret)
            val (secretKind, fakeTlsSni) = MtprotoProxyUtils.decodeSecretInfo(normalizedHex)
            if (secretKind == MtprotoSecretKind.INVALID) return

            val raw16Secret = when (secretKind) {
                MtprotoSecretKind.EE_FAKE_TLS,
                MtprotoSecretKind.DD_RANDOM_PADDING -> hexToBytes(normalizedHex.substring(2, 34))
                MtprotoSecretKind.STANDARD -> hexToBytes(normalizedHex.substring(0, 32))
                MtprotoSecretKind.INVALID -> return
            }
            if (raw16Secret.size != 16) return

            val rawProxyIn = BufferedInputStream(proxySock.getInputStream(), 16 * 1024)
            val rawProxyOut = proxySock.getOutputStream()

            val proxyStreamIn: InputStream
            val proxyStreamOut: OutputStream

            if (secretKind == MtprotoSecretKind.EE_FAKE_TLS) {
                val clientHello = MtprotoProxyUtils.buildFakeTlsClientHello(normalizedHex, fakeTlsSni) ?: return
                rawProxyOut.write(clientHello)
                rawProxyOut.flush()
                pendingSentBytes.addAndGet(clientHello.size.toLong())
                if (!consumeFakeTlsServerHandshake(rawProxyIn)) {
                    return
                }
                proxyStreamIn = FakeTlsInputStream(rawProxyIn)
                proxyStreamOut = FakeTlsOutputStream(rawProxyOut)
            } else {
                proxyStreamIn = rawProxyIn
                proxyStreamOut = rawProxyOut
            }

            // Build fresh 64-byte obfuscated2 handshake for the MTProto proxy
            val proxyInit = ByteArray(64)
            do {
                secureRandom.nextBytes(proxyInit)
            } while (isForbiddenInitPrefix(proxyInit))

            // Copy Telegram client's exact transport tag so inner MTProto packet framing stays 100% intact
            System.arraycopy(protoTag, 0, proxyInit, 56, 4)
            proxyInit[60] = (dcId and 0xFF).toByte()
            proxyInit[61] = ((dcId shr 8) and 0xFF).toByte()

            val pEncKey = sha256(proxyInit.copyOfRange(8, 40), raw16Secret)
            val pEncIv = proxyInit.copyOfRange(40, 56)
            val pRev = proxyInit.copyOfRange(8, 56).reversedArray()
            val pDecKey = sha256(pRev.copyOfRange(0, 32), raw16Secret)
            val pDecIv = pRev.copyOfRange(32, 48)

            val proxyEncCipher = newAesCtrCipher(pEncKey, pEncIv, encrypt = true)
            val proxyDecCipher = newAesCtrCipher(pDecKey, pDecIv, encrypt = false)

            // Encrypt full 64B (advances proxyEncCipher to offset 64) and place encrypted tail at [56..63]
            val encInit = proxyEncCipher.update(proxyInit, 0, 64) ?: return
            System.arraycopy(encInit, 56, proxyInit, 56, 8)

            proxyStreamOut.write(proxyInit)
            proxyStreamOut.flush()
            pendingSentBytes.addAndGet(64L)
            proxySock.soTimeout = 0

            val count = telegramTunneledCount.incrementAndGet()
            if (count <= 3L || count % 25L == 0L) {
                onLog(
                    LogLevel.TUNNEL,
                    "[MTProto Direct] Telegram DC$dcId ($telegramDcIp) tunneled via $mtprotoHost:$mtprotoPort (#$count)",
                )
            }

            // Bidirectional AES-CTR re-encryption relay
            val done = AtomicBoolean(false)
            val downThread = Thread({
                val buf = ByteArray(RELAY_BUFFER_SIZE)
                try {
                    while (!done.get() && running.get()) {
                        val n = proxyStreamIn.read(buf)
                        if (n <= 0) break
                        val plain = proxyDecCipher.update(buf, 0, n)
                        if (plain != null && plain.isNotEmpty()) {
                            val reEnc = clientEncCipher.update(plain)
                            if (reEnc != null && reEnc.isNotEmpty()) {
                                cout.write(reEnc)
                                cout.flush()
                                pendingRecvBytes.addAndGet(reEnc.size.toLong())
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Normal EOF / close
                } finally {
                    done.set(true)
                    runCatching { client.shutdownOutput() }
                }
            }, "phoenix-mtproto-down").apply {
                isDaemon = true
                start()
            }

            val upBuf = ByteArray(RELAY_BUFFER_SIZE)
            try {
                while (!done.get() && running.get()) {
                    val n = cin.read(upBuf)
                    if (n <= 0) break
                    val plain = clientDecCipher.update(upBuf, 0, n)
                    if (plain != null && plain.isNotEmpty()) {
                        val reEnc = proxyEncCipher.update(plain)
                        if (reEnc != null && reEnc.isNotEmpty()) {
                            proxyStreamOut.write(reEnc)
                            proxyStreamOut.flush()
                            pendingSentBytes.addAndGet(reEnc.size.toLong())
                        }
                    }
                }
            } catch (_: Exception) {
                // Normal EOF / close
            } finally {
                done.set(true)
                runCatching { proxySock.shutdownOutput() }
                runCatching { downThread.join(1_500L) }
            }
        } finally {
            runCatching { proxySock.close() }
        }
    }

    /**
     * Reads the MTProto FakeTLS ServerHello + ChangeCipherSpec + initial ApplicationData handshake records.
     */
    private fun consumeFakeTlsServerHandshake(input: InputStream): Boolean {
        val hdr = ByteArray(5)
        var sawServerHello = false
        var recordsRead = 0
        while (recordsRead < 6) {
            if (!tryReadFully(input, hdr, 0, 5)) return false
            val recType = hdr[0].toInt() and 0xFF
            val recLen = ((hdr[3].toInt() and 0xFF) shl 8) or (hdr[4].toInt() and 0xFF)
            if (recLen < 0 || recLen > 32_768) return false
            val payload = ByteArray(recLen)
            if (recLen > 0 && !tryReadFully(input, payload, 0, recLen)) return false
            pendingRecvBytes.addAndGet((5 + recLen).toLong())
            recordsRead++
            when (recType) {
                0x16 -> sawServerHello = true // Handshake (ServerHello)
                0x14 -> Unit // ChangeCipherSpec
                0x17 -> return sawServerHello // Initial FakeTLS Server ApplicationData finished!
                else -> return false
            }
        }
        return sawServerHello
    }

    /**
     * Opens a `VpnService.protect()` TCP socket, preferring Custom / DNS Hunter resolvers when configured.
     */
    private fun openProtectedDirectSocket(host: String, port: Int): Socket? {
        val addrs = resolveTargetAddresses(host)
        for (addr in addrs.take(3)) {
            val sock = Socket()
            try {
                protectSocket(sock)
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(addr, port), CONNECT_TIMEOUT_MS)
                return sock
            } catch (_: Exception) {
                runCatching { sock.close() }
            }
        }
        return null
    }

    private fun resolveTargetAddresses(host: String): List<InetAddress> {
        val clean = NetworkUtils.normalizeIpLiteral(host)
        if (clean.isBlank()) return emptyList()
        // Literal IPv4 or IPv6
        if (DnsHunterEngine.isValidIpv4Literal(clean) || clean.contains(':')) {
            return runCatching { listOf(InetAddress.getByName(clean)) }.getOrDefault(emptyList())
        }
        // Custom / DNS Hunter resolvers first when active
        if (customDnsResolvers.isNotEmpty()) {
            val hunterAddrs = runCatching {
                DnsHunterEngine.resolveAllHostIpsViaResolvers(
                    host = clean,
                    resolvers = customDnsResolvers,
                    timeoutMs = 1_600,
                    protectDatagram = protectDatagram,
                )
            }.getOrDefault(emptyList())
            if (hunterAddrs.isNotEmpty()) return hunterAddrs
        }
        // Fallback to system DNS (preferring IPv4 first for stability with TUN IPv4)
        return runCatching {
            val all = InetAddress.getAllByName(clean).toList()
            all.sortedBy { if (it is Inet4Address) 0 else 1 }
        }.getOrDefault(emptyList())
    }

    private fun relayDirectWithAntiDpi(
        client: Socket,
        cin: BufferedInputStream,
        cout: OutputStream,
        remote: Socket,
        applyAntiDpi: Boolean,
        connectRttMs: Long,
    ) {
        val rIn = remote.getInputStream()
        val rOut = remote.getOutputStream()

        val done = AtomicBoolean(false)
        val downThread = Thread({
            val buf = ByteArray(RELAY_BUFFER_SIZE)
            try {
                while (!done.get() && running.get()) {
                    val n = rIn.read(buf)
                    if (n <= 0) break
                    cout.write(buf, 0, n)
                    cout.flush()
                    pendingRecvBytes.addAndGet(n.toLong())
                }
            } catch (_: Exception) {
                // Normal EOF
            } finally {
                done.set(true)
                runCatching { client.shutdownOutput() }
            }
        }, "phoenix-direct-down").apply {
            isDaemon = true
            start()
        }

        val upBuf = ByteArray(RELAY_BUFFER_SIZE)
        var firstPacket = true
        try {
            while (!done.get() && running.get()) {
                val n = cin.read(upBuf)
                if (n <= 0) break
                if (firstPacket && applyAntiDpi) {
                    firstPacket = false
                    PhoenixDpiEvasionProxy.writeFirstPacketWithEvasion(
                        out = rOut,
                        data = upBuf,
                        length = n,
                        mode = dpiEvasionMode,
                        fragmentSize = dpiFragmentSize,
                        jitterMs = dpiJitterMs,
                        connectRttMs = connectRttMs,
                    )
                } else {
                    firstPacket = false
                    rOut.write(upBuf, 0, n)
                    rOut.flush()
                }
                pendingSentBytes.addAndGet(n.toLong())
            }
        } catch (_: Exception) {
            // Normal EOF
        } finally {
            done.set(true)
            runCatching { remote.shutdownOutput() }
            runCatching { downThread.join(1_500L) }
        }
    }

    private fun relayRawStreams(
        cin: InputStream,
        cout: OutputStream,
        rIn: InputStream,
        rOut: OutputStream,
        client: Socket,
        remote: Socket,
    ) {
        val done = AtomicBoolean(false)
        val downThread = Thread({
            val buf = ByteArray(RELAY_BUFFER_SIZE)
            try {
                while (!done.get() && running.get()) {
                    val n = rIn.read(buf)
                    if (n <= 0) break
                    cout.write(buf, 0, n)
                    cout.flush()
                    pendingRecvBytes.addAndGet(n.toLong())
                }
            } catch (_: Exception) {
            } finally {
                done.set(true)
                runCatching { client.shutdownOutput() }
            }
        }, "phoenix-raw-down").apply {
            isDaemon = true
            start()
        }

        val upBuf = ByteArray(RELAY_BUFFER_SIZE)
        try {
            while (!done.get() && running.get()) {
                val n = cin.read(upBuf)
                if (n <= 0) break
                rOut.write(upBuf, 0, n)
                rOut.flush()
                pendingSentBytes.addAndGet(n.toLong())
            }
        } catch (_: Exception) {
        } finally {
            done.set(true)
            runCatching { remote.shutdownOutput() }
            runCatching { downThread.join(1_500L) }
        }
    }

    private fun sendSocks5Reply(out: OutputStream, rep: Int) {
        out.write(byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        out.flush()
    }

    private fun readFully(input: InputStream, buf: ByteArray, offset: Int, len: Int) {
        if (!tryReadFully(input, buf, offset, len)) throw EOFException("Unexpected EOF")
    }

    private fun tryReadFully(input: InputStream, buf: ByteArray, offset: Int, len: Int): Boolean {
        var read = 0
        while (read < len) {
            val n = input.read(buf, offset + read, len - read)
            if (n <= 0) return false
            read += n
        }
        return true
    }

    /**
     * Wraps outbound MTProto stream bytes into TLS 1.3 ApplicationData records (`0x17 0x03 0x03 <len>`).
     */
    private class FakeTlsOutputStream(private val delegate: OutputStream) : OutputStream() {
        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var pos = off
            var remaining = len
            while (remaining > 0) {
                val chunk = minOf(remaining, FAKE_TLS_MAX_RECORD)
                val hdr = byteArrayOf(
                    0x17,
                    0x03,
                    0x03,
                    ((chunk shr 8) and 0xFF).toByte(),
                    (chunk and 0xFF).toByte(),
                )
                delegate.write(hdr)
                delegate.write(b, pos, chunk)
                pos += chunk
                remaining -= chunk
            }
        }

        override fun flush() {
            delegate.flush()
        }
    }

    /**
     * Unwraps incoming TLS 1.3 ApplicationData records (`0x17 0x03 0x03 <len>`) from an `ee` FakeTLS MTProto proxy.
     */
    private class FakeTlsInputStream(private val delegate: InputStream) : InputStream() {
        private val dataIn = DataInputStream(delegate)
        private var currentPayload: ByteArray = ByteArray(0)
        private var payloadPos = 0
        private var payloadLen = 0

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            while (payloadPos >= payloadLen) {
                if (!readNextRecord()) return -1
            }
            val avail = payloadLen - payloadPos
            val toCopy = minOf(len, avail)
            System.arraycopy(currentPayload, payloadPos, b, off, toCopy)
            payloadPos += toCopy
            return toCopy
        }

        private fun readNextRecord(): Boolean {
            while (true) {
                val b0 = delegate.read()
                if (b0 < 0) return false
                val b1 = delegate.read()
                val b2 = delegate.read()
                val hi = delegate.read()
                val lo = delegate.read()
                if (b1 < 0 || b2 < 0 || hi < 0 || lo < 0) return false
                val recLen = (hi shl 8) or lo
                if (recLen < 0 || recLen > 65_535) throw IOException("Invalid FakeTLS record length: $recLen")
                if (currentPayload.size < recLen) {
                    currentPayload = ByteArray(recLen)
                }
                if (recLen > 0) {
                    dataIn.readFully(currentPayload, 0, recLen)
                }
                if (b0 == 0x17) { // ApplicationData
                    payloadPos = 0
                    payloadLen = recLen
                    return true
                }
                if (b0 == 0x15) { // Alert
                    return false
                }
                // Ignore ChangeCipherSpec (0x14) or Handshake (0x16) records and continue
            }
        }
    }
}
