package com.example.vpn

import android.net.Network
import android.util.Base64
import com.example.model.CloudflareProxyCountryGroup
import com.example.model.LogLevel
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Native Kotlin implementation of the "Psiphon + CloudFlare" client bridge
 * (100% protocol-compatible with PSIPHON_to_Cloud_Flare_cbdd8582.py).
 *
 * Architecture:
 *  Device / Tun2Socks / LAN -> Local SOCKS5 (:localSocksPort) & HTTP (:localHttpPort)
 *    -> WebSocket (wss://<worker>, subprotocol "chat.v2", 16-byte XOR framing)
 *    -> Dialed THROUGH Hop 1 Psiphon's local SOCKS5 proxy (127.0.0.1:<hop1SocksPort>)
 *    -> Cloudflare Worker -> ProxyIP (resolved via /resolve-proxies?domain=...) -> Open Internet
 */
class CloudflareWorkerBridge(
    private val hop1SocksPort: Int,
    private val localSocksPort: Int,
    private val localHttpPort: Int,
    private val lanProxyEnabled: Boolean,
    private val workerUrl: String,
    private val cleanCfIp: String,
    private val proxyIpDomain: String,
    private val preferredRegionCode: String,
    private val selectedCountry: String = "",
    private val onProxyGroupsDiscovered: (List<CloudflareProxyCountryGroup>) -> Unit = {},
    private val onLog: (LogLevel, String) -> Unit,
    private val onBytesUpdate: (sent: Long, received: Long) -> Unit,
) {
    companion object {
        const val DEFAULT_WORKER_URL = "wss://wild-dream-af11.iliaparsa098.workers.dev"
        const val DEFAULT_PROXYIP_DOMAIN = "Bpb.yousef.isegaro.com"

        private const val WS_SUBPROTOCOL = "chat.v2"
        private const val WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val ACK_TIMEOUT_MS = 10_000
        private const val RESOLVE_TIMEOUT_MS = 12_000
        private const val RELAY_BUFFER_SIZE = 32 * 1024
        private const val WS_PING_INTERVAL_SEC = 20L
        private const val MAX_PROXY_IPS = 12

        private val secureRandom = SecureRandom()

        private val trustAllSslFactory: SSLSocketFactory by lazy {
            val tm = arrayOf<TrustManager>(
                object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                },
            )
            SSLContext.getInstance("TLS").apply {
                init(null, tm, secureRandom)
            }.socketFactory
        }

        private val defaultSslFactory: SSLSocketFactory by lazy {
            SSLSocketFactory.getDefault() as SSLSocketFactory
        }

        /**
         * Fast repeating 16-byte XOR matching Python's `xor_bytes(data, key)`.
         */
        fun xorBytes(data: ByteArray, key: ByteArray, offset: Int = 0, length: Int = data.size): ByteArray {
            if (length <= 0) return ByteArray(0)
            val out = ByteArray(length)
            val kLen = key.size
            for (i in 0 until length) {
                out[i] = (data[offset + i].toInt() xor key[i % kLen].toInt()).toByte()
            }
            return out
        }

        /**
         * Builds the Worker init packet matching Python `build_init_packet`:
         *   key (16 bytes) + xor( [0x01][port:2 BE][atype:1][addr][proxyLen:2 BE][proxyBytes], key )
         * where atype: 1=IPv4 (4 bytes), 2=Domain (1-byte len + UTF-8), 3=IPv6 (16 bytes).
         */
        fun buildInitPacket(
            key: ByteArray,
            workerAtype: Int,
            targetHost: String,
            targetPort: Int,
            proxyIpStr: String,
        ): ByteArray {
            val body = ByteArrayOutputStream(64 + proxyIpStr.length)
            body.write(1) // cmd = 1 (TCP)
            body.write((targetPort ushr 8) and 0xFF)
            body.write(targetPort and 0xFF)
            body.write(workerAtype and 0xFF)

            when (workerAtype) {
                1 -> {
                    val addr = InetAddress.getByName(targetHost).address
                    if (addr.size != 4) throw IOException("Invalid IPv4 target: $targetHost")
                    body.write(addr)
                }
                2 -> {
                    val hostBytes = targetHost.toByteArray(Charsets.UTF_8)
                    if (hostBytes.size > 255) throw IOException("Domain too long: $targetHost")
                    body.write(hostBytes.size)
                    body.write(hostBytes)
                }
                3 -> {
                    val addr = InetAddress.getByName(targetHost).address
                    if (addr.size != 16) throw IOException("Invalid IPv6 target: $targetHost")
                    body.write(addr)
                }
                else -> throw IOException("Unsupported address type: $workerAtype")
            }

            val proxyBytes = proxyIpStr.toByteArray(Charsets.UTF_8)
            body.write((proxyBytes.size ushr 8) and 0xFF)
            body.write(proxyBytes.size and 0xFF)
            body.write(proxyBytes)

            val encryptedBody = xorBytes(body.toByteArray(), key)
            val packet = ByteArray(key.size + encryptedBody.size)
            System.arraycopy(key, 0, packet, 0, key.size)
            System.arraycopy(encryptedBody, 0, packet, key.size, encryptedBody.size)
            return packet
        }

        fun extractTwoLetterCodeStatic(countryLabel: String): String {
            val m = Regex("""\(([A-Za-z]{2})\)""").find(countryLabel)
            val found = m?.groupValues?.getOrNull(1)?.uppercase().orEmpty()
            if (found.length == 2 && found.all { it in 'A'..'Z' }) return found
            val trimmed = countryLabel.trim().uppercase()
            if (trimmed.length == 2 && trimmed.all { it in 'A'..'Z' }) return trimmed
            return ""
        }

        /**
         * Standalone ProxyIP country fetcher callable from UI Settings (both when connected via local
         * SOCKS5 OR directly over HTTPS when disconnected) to categorize all IPs behind `proxyIpDomain`.
         */
        fun fetchCategorizedProxyIps(
            workerUrl: String,
            cleanCfIp: String,
            proxyIpDomain: String,
            socksPort: Int? = null,
            directNetwork: Network? = null,
            timeoutMs: Int = RESOLVE_TIMEOUT_MS,
        ): List<CloudflareProxyCountryGroup> {
            val trimmedWorker = workerUrl.trim().ifBlank { DEFAULT_WORKER_URL }
            val normalized = when {
                trimmedWorker.startsWith("wss://", true) || trimmedWorker.startsWith("ws://", true) -> trimmedWorker
                trimmedWorker.startsWith("https://", true) -> "wss://" + trimmedWorker.substring(8)
                trimmedWorker.startsWith("http://", true) -> "ws://" + trimmedWorker.substring(7)
                else -> "wss://$trimmedWorker"
            }
            val uri = runCatching { URI(normalized) }.getOrNull()
            val isTls = !normalized.startsWith("ws://", true)
            val host = uri?.host?.takeIf { it.isNotBlank() }
                ?: normalized.substringAfter("://").substringBefore("/").substringBefore(":")
            val port = uri?.port?.takeIf { it in 1..65535 } ?: if (isTls) 443 else 80
            val cleanIp = cleanCfIp.trim()
            val connectHost = cleanIp.ifBlank { host }
            val domain = proxyIpDomain.trim().ifBlank { DEFAULT_PROXYIP_DOMAIN }
            val encodedDomain = runCatching { URLEncoder.encode(domain, "UTF-8") }.getOrDefault(domain)
            val requestPath = "/resolve-proxies?domain=$encodedDomain"

            var sock: Socket? = null
            try {
                sock = if (socksPort != null && socksPort > 0) {
                    openSocks5SocketStatic(
                        socksPort = socksPort,
                        targetHost = connectHost,
                        targetPort = port,
                        sniHost = host,
                        isTls = isTls,
                        allowUntrustedCert = cleanIp.isNotEmpty(),
                        timeoutMs = timeoutMs,
                    )
                } else {
                    val raw = directNetwork?.socketFactory?.createSocket() ?: Socket()
                    raw.tcpNoDelay = true
                    raw.soTimeout = timeoutMs
                    raw.connect(InetSocketAddress(connectHost, port), timeoutMs)
                    if (!isTls) {
                        raw
                    } else {
                        val factory = if (cleanIp.isNotEmpty()) trustAllSslFactory else defaultSslFactory
                        val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
                        ssl.tcpNoDelay = true
                        ssl.soTimeout = timeoutMs
                        runCatching {
                            val params = ssl.sslParameters
                            params.serverNames = listOf(SNIHostName(host))
                            if (cleanIp.isEmpty()) params.endpointIdentificationAlgorithm = "HTTPS"
                            ssl.sslParameters = params
                        }
                        ssl.startHandshake()
                        ssl
                    }
                }

                val out = BufferedOutputStream(sock.getOutputStream())
                val req = buildString {
                    append("GET ").append(requestPath).append(" HTTP/1.1\r\n")
                    append("Host: ").append(host).append("\r\n")
                    append("User-Agent: Phoenix-CF/1.0\r\n")
                    append("Accept: application/json\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(req.toByteArray(Charsets.US_ASCII))
                out.flush()

                val resp = readHttpBodyStatic(sock.getInputStream())
                if (resp.first != 200 || resp.second.isBlank()) {
                    throw IOException("Worker HTTP ${resp.first}")
                }
                val json = JSONObject(resp.second)
                val arr = json.optJSONArray("list") ?: return emptyList()
                val grouped = LinkedHashMap<String, MutableList<String>>()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val country = item.optString("country", "Unknown (??)").ifBlank { "Unknown (??)" }
                    val proxy = item.optString("proxy", "").trim()
                    if (proxy.isNotEmpty()) {
                        grouped.getOrPut(country) { mutableListOf() }.add(proxy)
                    }
                }
                return grouped.entries.map { (label, proxies) ->
                    CloudflareProxyCountryGroup(
                        countryLabel = label,
                        regionCode = extractTwoLetterCodeStatic(label),
                        proxies = proxies.distinct(),
                    )
                }.sortedByDescending { it.proxies.size }
            } finally {
                runCatching { sock?.close() }
            }
        }

        private fun openSocks5SocketStatic(
            socksPort: Int,
            targetHost: String,
            targetPort: Int,
            sniHost: String,
            isTls: Boolean,
            allowUntrustedCert: Boolean,
            timeoutMs: Int,
        ): Socket {
            val raw = Socket()
            raw.tcpNoDelay = true
            raw.soTimeout = timeoutMs
            raw.connect(InetSocketAddress("127.0.0.1", socksPort), timeoutMs)
            try {
                val out = raw.getOutputStream()
                val inp = DataInputStream(raw.getInputStream())
                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                val v = inp.readUnsignedByte()
                val m = inp.readUnsignedByte()
                if (v != 5 || m != 0) throw IOException("SOCKS5 greeting failed ($v/$m)")

                val hostBytes = targetHost.toByteArray(Charsets.UTF_8)
                val req = ByteArrayOutputStream(8 + hostBytes.size)
                req.write(0x05); req.write(0x01); req.write(0x00); req.write(0x03)
                req.write(hostBytes.size); req.write(hostBytes)
                req.write((targetPort ushr 8) and 0xFF); req.write(targetPort and 0xFF)
                out.write(req.toByteArray())
                out.flush()

                val rv = inp.readUnsignedByte()
                val rc = inp.readUnsignedByte()
                inp.readUnsignedByte()
                val atyp = inp.readUnsignedByte()
                if (rv != 5 || rc != 0) throw IOException("SOCKS5 CONNECT failed (rep=$rc)")
                when (atyp) {
                    1 -> inp.readFully(ByteArray(4))
                    3 -> { val l = inp.readUnsignedByte(); inp.readFully(ByteArray(l)) }
                    4 -> inp.readFully(ByteArray(16))
                }
                inp.readUnsignedShort()
                if (!isTls) return raw

                val factory = if (allowUntrustedCert) trustAllSslFactory else defaultSslFactory
                val ssl = factory.createSocket(raw, sniHost, targetPort, true) as SSLSocket
                ssl.tcpNoDelay = true
                ssl.soTimeout = timeoutMs
                runCatching {
                    val params = ssl.sslParameters
                    params.serverNames = listOf(SNIHostName(sniHost))
                    if (!allowUntrustedCert) params.endpointIdentificationAlgorithm = "HTTPS"
                    ssl.sslParameters = params
                }
                ssl.startHandshake()
                return ssl
            } catch (e: Exception) {
                runCatching { raw.close() }
                throw e
            }
        }

        private fun readAsciiLineStatic(input: InputStream): String? {
            val sb = StringBuilder(128)
            var got = false
            while (true) {
                val b = input.read()
                if (b < 0) return if (got) sb.toString() else null
                got = true
                if (b == '\n'.code) break
                if (b != '\r'.code) sb.append(b.toChar())
                if (sb.length > 8192) break
            }
            return sb.toString()
        }

        private fun readHttpBodyStatic(input: InputStream): Pair<Int, String> {
            val bis = BufferedInputStream(input, 8192)
            val statusLine = readAsciiLineStatic(bis) ?: return 0 to ""
            val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            var chunked = false
            var contentLen = -1
            while (true) {
                val line = readAsciiLineStatic(bis) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val k = line.substring(0, colon).trim().lowercase()
                    val v = line.substring(colon + 1).trim()
                    if (k == "transfer-encoding" && v.contains("chunked", true)) chunked = true
                    if (k == "content-length") contentLen = v.toIntOrNull() ?: -1
                }
            }
            val bytes = if (chunked) {
                val out = ByteArrayOutputStream()
                while (true) {
                    val szLine = readAsciiLineStatic(bis) ?: break
                    val sz = szLine.substringBefore(';').trim().toIntOrNull(16) ?: break
                    if (sz <= 0) break
                    val buf = ByteArray(sz)
                    var pos = 0
                    while (pos < sz) {
                        val n = bis.read(buf, pos, sz - pos)
                        if (n <= 0) break
                        pos += n
                    }
                    out.write(buf, 0, pos)
                    readAsciiLineStatic(bis)
                }
                out.toByteArray()
            } else if (contentLen >= 0) {
                val buf = ByteArray(contentLen.coerceAtMost(2 * 1024 * 1024))
                var pos = 0
                while (pos < buf.size) {
                    val n = bis.read(buf, pos, buf.size - pos)
                    if (n <= 0) break
                    pos += n
                }
                buf.copyOf(pos)
            } else {
                val out = ByteArrayOutputStream()
                val tmp = ByteArray(4096)
                while (out.size() < 2 * 1024 * 1024) {
                    val n = bis.read(tmp)
                    if (n <= 0) break
                    out.write(tmp, 0, n)
                }
                out.toByteArray()
            }
            return code to String(bytes, Charsets.UTF_8)
        }
    }

    data class StartResult(
        val actualSocksPort: Int,
        val actualHttpPort: Int,
        val resolvedCountryLabel: String,
        val resolvedRegionCode: String,
        val activeProxyCount: Int,
    )

    private data class ParsedWorkerEndpoint(
        val isTls: Boolean,
        val host: String,
        val port: Int,
        val pathAndQuery: String,
    )

    private val running = AtomicBoolean(false)
    private val bytesSent = AtomicLong(0L)
    private val bytesReceived = AtomicLong(0L)

    @Volatile
    private var selectedProxyIp: String = proxyIpDomain.ifBlank { DEFAULT_PROXYIP_DOMAIN }

    @Volatile
    private var discoveredGroups: List<CloudflareProxyCountryGroup> = emptyList()

    @Volatile
    private var socksServer: ServerSocket? = null

    @Volatile
    private var httpServer: ServerSocket? = null

    @Volatile
    private var workerPool: ExecutorService? = null

    @Volatile
    private var scheduler: ScheduledExecutorService? = null

    private val endpoint: ParsedWorkerEndpoint = parseWorkerEndpoint(workerUrl.ifBlank { DEFAULT_WORKER_URL })
    private val cleanIpTrimmed: String = cleanCfIp.trim()
    private val domainTrimmed: String = proxyIpDomain.trim().ifBlank { DEFAULT_PROXYIP_DOMAIN }

    fun isRunning(): Boolean = running.get()

    /**
     * Resolves ProxyIPs via Cloudflare Worker (through Hop 1 Psiphon SOCKS5) and starts
     * the local SOCKS5 + HTTP proxy servers. Throws IOException if servers fail to bind.
     */
    fun start(): StartResult {
        if (!running.compareAndSet(false, true)) {
            return StartResult(
                actualSocksPort = socksServer?.localPort ?: localSocksPort,
                actualHttpPort = httpServer?.localPort ?: localHttpPort,
                resolvedCountryLabel = "CloudFlare",
                resolvedRegionCode = preferredRegionCode.ifBlank { "CF" },
                activeProxyCount = 1,
            )
        }

        val (resolvedProxyStr, countryLabel, regionCode, proxyCount) = resolveProxyIpsThroughWorker()
        selectedProxyIp = resolvedProxyStr

        val bindAddress = if (lanProxyEnabled) {
            InetAddress.getByName("0.0.0.0")
        } else {
            InetAddress.getByName("127.0.0.1")
        }

        val sServer = bindServerSocket(bindAddress, localSocksPort)
        val hServer = bindServerSocket(bindAddress, localHttpPort)
        socksServer = sServer
        httpServer = hServer

        val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "phoenix-cf-worker").apply { isDaemon = true }
        }
        workerPool = pool

        val sched = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "phoenix-cf-stats").apply { isDaemon = true }
        }
        scheduler = sched
        sched.scheduleAtFixedRate(
            {
                if (running.get()) {
                    onBytesUpdate(bytesSent.get(), bytesReceived.get())
                }
            },
            1L,
            1L,
            TimeUnit.SECONDS,
        )

        pool.execute { acceptLoop(sServer, isHttp = false) }
        pool.execute { acceptLoop(hServer, isHttp = true) }

        val hostDisplay = if (lanProxyEnabled) "0.0.0.0" else "127.0.0.1"
        onLog(
            LogLevel.TUNNEL,
            "[CloudFlare] Ready! Worker=${endpoint.host} | Exit=$countryLabel ($proxyCount ProxyIPs) | SOCKS5 $hostDisplay:${sServer.localPort} • HTTP $hostDisplay:${hServer.localPort}",
        )

        return StartResult(
            actualSocksPort = sServer.localPort,
            actualHttpPort = hServer.localPort,
            resolvedCountryLabel = countryLabel,
            resolvedRegionCode = regionCode,
            activeProxyCount = proxyCount,
        )
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { socksServer?.close() }
        socksServer = null
        runCatching { httpServer?.close() }
        httpServer = null
        runCatching { scheduler?.shutdownNow() }
        scheduler = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
    }

    private fun bindServerSocket(bindAddr: InetAddress, preferredPort: Int): ServerSocket {
        return try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddr, preferredPort), 128)
            }
        } catch (_: Exception) {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddr, 0), 128)
            }
        }
    }

    private fun parseWorkerEndpoint(raw: String): ParsedWorkerEndpoint {
        val trimmed = raw.trim().ifBlank { DEFAULT_WORKER_URL }
        val normalized = when {
            trimmed.startsWith("wss://", ignoreCase = true) ||
                trimmed.startsWith("ws://", ignoreCase = true) -> trimmed
            trimmed.startsWith("https://", ignoreCase = true) -> "wss://" + trimmed.substring(8)
            trimmed.startsWith("http://", ignoreCase = true) -> "ws://" + trimmed.substring(7)
            else -> "wss://$trimmed"
        }
        val uri = runCatching { URI(normalized) }.getOrNull()
        val isTls = !normalized.startsWith("ws://", ignoreCase = true)
        val host = uri?.host?.takeIf { it.isNotBlank() }
            ?: normalized.substringAfter("://").substringBefore("/").substringBefore(":")
        val port = uri?.port?.takeIf { it in 1..65535 } ?: if (isTls) 443 else 80
        val rawPath = uri?.rawPath?.takeIf { it.isNotBlank() } ?: "/"
        val query = uri?.rawQuery?.takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty()
        return ParsedWorkerEndpoint(isTls = isTls, host = host, port = port, pathAndQuery = rawPath + query)
    }

    private data class ResolvedProxySelection(
        val proxyIpCsv: String,
        val countryLabel: String,
        val regionCode: String,
        val count: Int,
    )

    /**
     * Fetches `/resolve-proxies?domain=<domain>` via Hop 1 Psiphon SOCKS5 -> Worker HTTPS,
     * categorizing ProxyIPs by country just like `fetch_and_categorize_proxyips()` in the Python client.
     */
    private fun resolveProxyIpsThroughWorker(): ResolvedProxySelection {
        onLog(
            LogLevel.INFO,
            "[CloudFlare] Resolving ProxyIPs ($domainTrimmed) via ${endpoint.host} through Psiphon Hop 1…",
        )
        val connectHost = cleanIpTrimmed.ifBlank { endpoint.host }
        val encodedDomain = runCatching { URLEncoder.encode(domainTrimmed, "UTF-8") }.getOrDefault(domainTrimmed)
        val requestPath = "/resolve-proxies?domain=$encodedDomain"

        val categorized = LinkedHashMap<String, MutableList<String>>()
        var socket: Socket? = null
        try {
            socket = openTunnelSocketToWorker(connectHost, endpoint.port, RESOLVE_TIMEOUT_MS)
            val out = BufferedOutputStream(socket.getOutputStream())
            val req = buildString {
                append("GET ").append(requestPath).append(" HTTP/1.1\r\n")
                append("Host: ").append(endpoint.host).append("\r\n")
                append("User-Agent: Phoenix-CF/1.0\r\n")
                append("Accept: application/json\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(req.toByteArray(Charsets.US_ASCII))
            out.flush()

            val rawResp = readHttpResponseBody(socket.getInputStream())
            if (rawResp.statusCode == 200 && rawResp.body.isNotBlank()) {
                val json = JSONObject(rawResp.body)
                val arr = json.optJSONArray("list")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val country = item.optString("country", "Unknown (??)").ifBlank { "Unknown (??)" }
                        val proxy = item.optString("proxy", "").trim()
                        if (proxy.isNotEmpty()) {
                            categorized.getOrPut(country) { mutableListOf() }.add(proxy)
                        }
                    }
                }
            } else {
                onLog(LogLevel.WARN, "[CloudFlare] /resolve-proxies returned HTTP ${rawResp.statusCode}; falling back to $domainTrimmed.")
            }
        } catch (e: Exception) {
            onLog(LogLevel.WARN, "[CloudFlare] ProxyIP list fetch fallback (${e.message}); delegating $domainTrimmed to Worker.")
        } finally {
            runCatching { socket?.close() }
        }

        if (categorized.isEmpty()) {
            return ResolvedProxySelection(
                proxyIpCsv = domainTrimmed,
                countryLabel = "CloudFlare Auto",
                regionCode = preferredRegionCode.trim().uppercase().ifBlank { "CF" },
                count = 1,
            )
        }

        val groups = categorized.entries.map { (label, proxies) ->
            CloudflareProxyCountryGroup(
                countryLabel = label,
                regionCode = extractTwoLetterCode(label),
                proxies = proxies.distinct(),
            )
        }.sortedByDescending { it.proxies.size }
        discoveredGroups = groups
        runCatching { onProxyGroupsDiscovered(groups) }

        val totalDiscovered = groups.sumOf { it.proxies.size }
        onLog(
            LogLevel.INFO,
            "[CloudFlare] Discovered $totalDiscovered ProxyIPs across ${groups.size} countries.",
        )

        val pref = selectedCountry.trim().ifBlank { preferredRegionCode.trim() }
        return selectFromGroups(groups, pref)
    }

    private fun selectFromGroups(
        groups: List<CloudflareProxyCountryGroup>,
        preference: String,
    ): ResolvedProxySelection {
        val pref = preference.trim()
        if (pref.isNotBlank()) {
            val prefUpper = pref.uppercase()
            val matched = groups.firstOrNull { g ->
                g.regionCode.equals(prefUpper, ignoreCase = true) ||
                    g.countryLabel.equals(pref, ignoreCase = true) ||
                    g.countryLabel.contains("($prefUpper)", ignoreCase = true)
            }
            if (matched != null && matched.proxies.isNotEmpty()) {
                val picked = matched.proxies.distinct().take(MAX_PROXY_IPS)
                val code = matched.regionCode.ifBlank { prefUpper.take(2) }
                return ResolvedProxySelection(
                    proxyIpCsv = picked.joinToString(","),
                    countryLabel = matched.countryLabel,
                    regionCode = code,
                    count = picked.size,
                )
            }
        }

        // Combined mode across all countries (matches Python choice 0)
        val combined = groups.flatMap { it.proxies }.distinct().take(MAX_PROXY_IPS)
        val firstCountryCode = groups.firstOrNull()?.regionCode?.ifBlank { "CF" } ?: "CF"
        return ResolvedProxySelection(
            proxyIpCsv = combined.joinToString(","),
            countryLabel = "CloudFlare Mixed (${groups.size} regions)",
            regionCode = firstCountryCode,
            count = combined.size,
        )
    }

    /**
     * Live-switches the active CloudFlare ProxyIP country without disconnecting Hop 1 Psiphon!
     * Returns (countryLabel, regionCode).
     */
    fun switchSelectedCountry(newCountry: String): Pair<String, String> {
        val groups = discoveredGroups
        if (groups.isEmpty()) return "CloudFlare Auto" to newCountry.trim().uppercase().ifBlank { "CF" }
        val sel = selectFromGroups(groups, newCountry)
        selectedProxyIp = sel.proxyIpCsv
        onLog(
            LogLevel.TUNNEL,
            "[CloudFlare] Live-switched exit country -> ${sel.countryLabel} (${sel.count} ProxyIPs).",
        )
        return sel.countryLabel to sel.regionCode
    }

    private fun extractTwoLetterCode(countryLabel: String): String =
        extractTwoLetterCodeStatic(countryLabel)

    private data class SimpleHttpResponse(val statusCode: Int, val body: String)

    private fun readHttpResponseBody(input: InputStream): SimpleHttpResponse {
        val bis = BufferedInputStream(input, 8192)
        val statusLine = readAsciiLine(bis) ?: return SimpleHttpResponse(0, "")
        val parts = statusLine.split(' ')
        val statusCode = parts.getOrNull(1)?.toIntOrNull() ?: 0
        var isChunked = false
        var contentLength = -1

        while (true) {
            val line = readAsciiLine(bis) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val k = line.substring(0, colon).trim().lowercase()
                val v = line.substring(colon + 1).trim()
                when (k) {
                    "transfer-encoding" -> if (v.contains("chunked", ignoreCase = true)) isChunked = true
                    "content-length" -> contentLength = v.toIntOrNull() ?: -1
                }
            }
        }

        val bodyBytes = if (isChunked) {
            readChunkedBody(bis)
        } else if (contentLength >= 0) {
            val buf = ByteArray(contentLength.coerceAtMost(2 * 1024 * 1024))
            var pos = 0
            while (pos < buf.size) {
                val n = bis.read(buf, pos, buf.size - pos)
                if (n <= 0) break
                pos += n
            }
            buf.copyOf(pos)
        } else {
            val baos = ByteArrayOutputStream()
            val tmp = ByteArray(4096)
            var total = 0
            while (total < 2 * 1024 * 1024) {
                val n = bis.read(tmp)
                if (n <= 0) break
                baos.write(tmp, 0, n)
                total += n
            }
            baos.toByteArray()
        }
        return SimpleHttpResponse(statusCode, String(bodyBytes, Charsets.UTF_8))
    }

    private fun readChunkedBody(bis: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readAsciiLine(bis) ?: break
            val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
            if (chunkSize <= 0) break
            var remaining = chunkSize
            val buf = ByteArray(4096)
            while (remaining > 0) {
                val n = bis.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n
            }
            readAsciiLine(bis) // trailing CRLF
        }
        return out.toByteArray()
    }

    /**
     * Opens a TCP socket through Hop 1 Psiphon's local SOCKS5 proxy (`127.0.0.1:<hop1SocksPort>`)
     * to `(connectHost, connectPort)` and wraps it in TLS with SNI = `endpoint.host` if `endpoint.isTls`.
     */
    private fun openTunnelSocketToWorker(connectHost: String, connectPort: Int, timeoutMs: Int): Socket {
        val raw = Socket()
        raw.tcpNoDelay = true
        raw.soTimeout = timeoutMs
        raw.connect(InetSocketAddress("127.0.0.1", hop1SocksPort), timeoutMs)

        try {
            val out = raw.getOutputStream()
            val inp = DataInputStream(raw.getInputStream())

            // SOCKS5 Greeting: NO AUTH
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val v = inp.readUnsignedByte()
            val m = inp.readUnsignedByte()
            if (v != 5 || m != 0) throw IOException("Hop 1 SOCKS5 auth failed ($v/$m)")

            // SOCKS5 CONNECT to connectHost:connectPort
            val connectReq = ByteArrayOutputStream(32)
            connectReq.write(0x05)
            connectReq.write(0x01) // CONNECT
            connectReq.write(0x00) // RSV
            val literalIp = parseLiteralIp(connectHost)
            if (literalIp is Inet4Address) {
                connectReq.write(0x01)
                connectReq.write(literalIp.address)
            } else if (literalIp is Inet6Address) {
                connectReq.write(0x04)
                connectReq.write(literalIp.address)
            } else {
                val hostBytes = connectHost.toByteArray(Charsets.UTF_8)
                connectReq.write(0x03)
                connectReq.write(hostBytes.size)
                connectReq.write(hostBytes)
            }
            connectReq.write((connectPort ushr 8) and 0xFF)
            connectReq.write(connectPort and 0xFF)
            out.write(connectReq.toByteArray())
            out.flush()

            val repVer = inp.readUnsignedByte()
            val repCode = inp.readUnsignedByte()
            inp.readUnsignedByte() // RSV
            val repAtype = inp.readUnsignedByte()
            if (repVer != 5 || repCode != 0) {
                throw IOException("Hop 1 SOCKS5 CONNECT to $connectHost:$connectPort failed (rep=$repCode)")
            }
            when (repAtype) {
                1 -> inp.readFully(ByteArray(4))
                3 -> {
                    val len = inp.readUnsignedByte()
                    inp.readFully(ByteArray(len))
                }
                4 -> inp.readFully(ByteArray(16))
            }
            inp.readUnsignedShort() // BND.PORT

            if (!endpoint.isTls) {
                return raw
            }

            val sslFactory = if (cleanIpTrimmed.isNotEmpty()) trustAllSslFactory else defaultSslFactory
            val sslSock = sslFactory.createSocket(raw, endpoint.host, connectPort, true) as SSLSocket
            sslSock.tcpNoDelay = true
            sslSock.soTimeout = timeoutMs
            runCatching {
                val params = sslSock.sslParameters
                params.serverNames = listOf(SNIHostName(endpoint.host))
                if (cleanIpTrimmed.isEmpty()) {
                    params.endpointIdentificationAlgorithm = "HTTPS"
                }
                sslSock.sslParameters = params
            }
            sslSock.startHandshake()
            return sslSock
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }
    }

    private fun parseLiteralIp(host: String): InetAddress? {
        val h = host.trim()
        if (h.matches(Regex("""^\d{1,3}(\.\d{1,3}){3}$""")) || h.contains(':')) {
            return runCatching { InetAddress.getByName(h) }.getOrNull()
        }
        return null
    }

    private fun acceptLoop(server: ServerSocket, isHttp: Boolean) {
        while (running.get() && !server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: Exception) {
                break
            }
            val pool = workerPool
            if (!running.get() || pool == null || pool.isShutdown) {
                runCatching { client.close() }
                break
            }
            pool.execute {
                if (isHttp) {
                    handleHttpProxyClient(client)
                } else {
                    handleSocksClient(client)
                }
            }
        }
    }

    /**
     * Handles an incoming SOCKS5 connection identically to Python's `handle_socks_client`.
     */
    private fun handleSocksClient(client: Socket) {
        var ws: WorkerWebSocket? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = 15_000
            val cin = DataInputStream(BufferedInputStream(client.getInputStream(), 16384))
            val cout = BufferedOutputStream(client.getOutputStream(), 16384)

            val ver = cin.readUnsignedByte()
            val nMethods = cin.readUnsignedByte()
            if (ver != 5) return
            val methods = ByteArray(nMethods)
            cin.readFully(methods)

            // Reply: NO AUTH (0x05 0x00)
            cout.write(byteArrayOf(0x05, 0x00))
            cout.flush()

            val reqVer = cin.readUnsignedByte()
            val cmd = cin.readUnsignedByte()
            cin.readUnsignedByte() // RSV
            val socksAtype = cin.readUnsignedByte()
            if (reqVer != 5) return
            if (cmd != 1) {
                cout.write(byteArrayOf(0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                cout.flush()
                return
            }

            val targetHost: String
            val workerAtype: Int
            when (socksAtype) {
                1 -> {
                    val addr = ByteArray(4)
                    cin.readFully(addr)
                    targetHost = InetAddress.getByAddress(addr).hostAddress ?: return
                    workerAtype = 1
                }
                3 -> {
                    val len = cin.readUnsignedByte()
                    val domainBytes = ByteArray(len)
                    cin.readFully(domainBytes)
                    targetHost = String(domainBytes, Charsets.UTF_8)
                    workerAtype = 2
                }
                4 -> {
                    val addr = ByteArray(16)
                    cin.readFully(addr)
                    targetHost = InetAddress.getByAddress(addr).hostAddress ?: return
                    workerAtype = 3
                }
                else -> return
            }
            val targetPort = cin.readUnsignedShort()

            val key = ByteArray(16).also { secureRandom.nextBytes(it) }
            val initPacket = buildInitPacket(key, workerAtype, targetHost, targetPort, selectedProxyIp)

            ws = openWorkerWebSocket()
            ws.sendBinary(initPacket)
            val ack = ws.readBinaryMessage(ACK_TIMEOUT_MS)
            if (ack == null || ack.size != 16) {
                throw IOException("Invalid handshake ACK from worker")
            }

            // SOCKS5 Success Reply
            cout.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            cout.flush()

            // Clear idle read timeout for long-lived streams
            client.soTimeout = 0
            relayClientAndWorker(client, cin, cout, ws, key, initialPayload = null)
        } catch (_: Exception) {
            runCatching {
                val out = client.getOutputStream()
                out.write(byteArrayOf(0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                out.flush()
            }
        } finally {
            runCatching { ws?.close() }
            runCatching { client.close() }
        }
    }

    /**
     * Handles HTTP CONNECT and plain HTTP proxy requests on `localHttpPort` so Android's
     * `setHttpProxy`, Real Delay test, and LAN HTTP clients route through the exact same
     * Cloudflare Worker tunnel.
     */
    private fun handleHttpProxyClient(client: Socket) {
        var ws: WorkerWebSocket? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = 15_000
            val cin = BufferedInputStream(client.getInputStream(), 16384)
            val cout = BufferedOutputStream(client.getOutputStream(), 16384)

            val requestLine = readAsciiLine(cin) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 3) return
            val method = parts[0].uppercase()
            val target = parts[1]
            val httpVersion = parts[2]

            val headerLines = mutableListOf<String>()
            var hostHeader = ""
            while (true) {
                val line = readAsciiLine(cin) ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Host:", ignoreCase = true)) {
                    hostHeader = line.substringAfter(':').trim()
                }
                if (!line.startsWith("Proxy-Connection:", ignoreCase = true) &&
                    !line.startsWith("Proxy-Authorization:", ignoreCase = true)
                ) {
                    headerLines.add(line)
                }
            }

            val targetHost: String
            val targetPort: Int
            var initialPayload: ByteArray? = null

            if (method == "CONNECT") {
                val (h, p) = splitHostPort(target, 443)
                targetHost = h
                targetPort = p
            } else {
                val parsedUri = runCatching { URI(target) }.getOrNull()
                val rawHost = parsedUri?.host?.takeIf { it.isNotBlank() } ?: hostHeader.substringBefore(':')
                val parsedPort = parsedUri?.port?.takeIf { it in 1..65535 }
                    ?: hostHeader.substringAfter(':', "").toIntOrNull()
                    ?: 80
                if (rawHost.isBlank()) return
                targetHost = rawHost
                targetPort = parsedPort
                val relPath = buildString {
                    append(parsedUri?.rawPath?.takeIf { it.isNotBlank() } ?: "/")
                    if (!parsedUri?.rawQuery.isNullOrBlank()) {
                        append('?').append(parsedUri!!.rawQuery)
                    }
                }
                val rebuilt = buildString {
                    append(method).append(' ').append(relPath).append(' ').append(httpVersion).append("\r\n")
                    for (hl in headerLines) append(hl).append("\r\n")
                    append("Connection: close\r\n\r\n")
                }
                initialPayload = rebuilt.toByteArray(Charsets.ISO_8859_1)
            }

            val workerAtype = classifyWorkerAtype(targetHost)
            val key = ByteArray(16).also { secureRandom.nextBytes(it) }
            val initPacket = buildInitPacket(key, workerAtype, targetHost, targetPort, selectedProxyIp)

            ws = openWorkerWebSocket()
            ws.sendBinary(initPacket)
            val ack = ws.readBinaryMessage(ACK_TIMEOUT_MS)
            if (ack == null || ack.size != 16) {
                throw IOException("Invalid handshake ACK from worker")
            }

            if (method == "CONNECT") {
                cout.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
                cout.flush()
            }

            client.soTimeout = 0
            relayClientAndWorker(client, cin, cout, ws, key, initialPayload)
        } catch (_: Exception) {
            runCatching {
                val out = client.getOutputStream()
                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
            }
        } finally {
            runCatching { ws?.close() }
            runCatching { client.close() }
        }
    }

    private fun splitHostPort(authority: String, defaultPort: Int): Pair<String, Int> {
        val trimmed = authority.trim()
        if (trimmed.startsWith("[")) {
            val endBracket = trimmed.indexOf(']')
            if (endBracket > 1) {
                val host = trimmed.substring(1, endBracket)
                val port = trimmed.substring(endBracket + 1).removePrefix(":").toIntOrNull() ?: defaultPort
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

    private fun classifyWorkerAtype(host: String): Int {
        val literal = parseLiteralIp(host)
        return when (literal) {
            is Inet4Address -> 1
            is Inet6Address -> 3
            else -> 2
        }
    }

    /**
     * Full-duplex relay matching Python's `local_to_ws()` + `ws_to_local()`.
     * Each chunk sent to WS and each binary message received from WS is XORed with `key`
     * starting at index 0.
     */
    private fun relayClientAndWorker(
        client: Socket,
        cin: InputStream,
        cout: OutputStream,
        ws: WorkerWebSocket,
        key: ByteArray,
        initialPayload: ByteArray?,
    ) {
        val closed = AtomicBoolean(false)
        val pool = workerPool ?: return

        val pingTask = scheduler?.scheduleAtFixedRate(
            {
                if (!closed.get() && running.get()) {
                    runCatching { ws.sendPing() }.onFailure {
                        closed.set(true)
                        runCatching { ws.close() }
                    }
                }
            },
            WS_PING_INTERVAL_SEC,
            WS_PING_INTERVAL_SEC,
            TimeUnit.SECONDS,
        )

        val wsToLocalFuture = pool.submit {
            try {
                while (!closed.get() && running.get()) {
                    val msg = ws.readBinaryMessage(timeoutMs = 0) ?: break
                    if (msg.isNotEmpty()) {
                        val plain = xorBytes(msg, key)
                        cout.write(plain)
                        cout.flush()
                        bytesReceived.addAndGet(plain.size.toLong())
                    }
                }
            } catch (_: Exception) {
                // Stream closed
            } finally {
                closed.set(true)
                runCatching { client.shutdownOutput() }
                runCatching { client.close() }
            }
        }

        try {
            if (initialPayload != null && initialPayload.isNotEmpty()) {
                ws.sendBinary(xorBytes(initialPayload, key))
                bytesSent.addAndGet(initialPayload.size.toLong())
            }
            val buf = ByteArray(RELAY_BUFFER_SIZE)
            while (!closed.get() && running.get()) {
                val n = cin.read(buf)
                if (n <= 0) break
                val enc = xorBytes(buf, key, 0, n)
                ws.sendBinary(enc)
                bytesSent.addAndGet(n.toLong())
            }
        } catch (_: Exception) {
            // Stream closed
        } finally {
            closed.set(true)
            pingTask?.cancel(false)
            runCatching { ws.close() }
            runCatching { wsToLocalFuture.get(1500L, TimeUnit.MILLISECONDS) }
            wsToLocalFuture.cancel(true)
        }
    }

    /**
     * Opens an RFC 6455 WebSocket connection (`Sec-WebSocket-Protocol: chat.v2`)
     * to the Cloudflare Worker through Hop 1 Psiphon's local SOCKS5 proxy.
     */
    private fun openWorkerWebSocket(): WorkerWebSocket {
        val connectHost = cleanIpTrimmed.ifBlank { endpoint.host }
        val socket = openTunnelSocketToWorker(connectHost, endpoint.port, CONNECT_TIMEOUT_MS)
        try {
            val nonce = ByteArray(16).also { secureRandom.nextBytes(it) }
            val secKey = Base64.encodeToString(nonce, Base64.NO_WRAP)

            val hostHeader = if ((endpoint.isTls && endpoint.port == 443) || (!endpoint.isTls && endpoint.port == 80)) {
                endpoint.host
            } else {
                "${endpoint.host}:${endpoint.port}"
            }

            val upgradeReq = buildString {
                append("GET ").append(endpoint.pathAndQuery).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(secKey).append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                append("Sec-WebSocket-Protocol: ").append(WS_SUBPROTOCOL).append("\r\n")
                append("User-Agent: Phoenix-CF/1.0\r\n\r\n")
            }

            val out = BufferedOutputStream(socket.getOutputStream(), 32 * 1024)
            val inp = BufferedInputStream(socket.getInputStream(), 32 * 1024)
            out.write(upgradeReq.toByteArray(Charsets.US_ASCII))
            out.flush()

            val statusLine = readAsciiLine(inp) ?: throw IOException("Worker closed connection before WS handshake")
            if (!statusLine.contains(" 101")) {
                throw IOException("Worker rejected WebSocket upgrade: $statusLine")
            }
            var acceptHeader = ""
            while (true) {
                val line = readAsciiLine(inp) ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Sec-WebSocket-Accept:", ignoreCase = true)) {
                    acceptHeader = line.substringAfter(':').trim()
                }
            }
            val expectedAccept = Base64.encodeToString(
                MessageDigest.getInstance("SHA-1").digest((secKey + WS_MAGIC_GUID).toByteArray(Charsets.US_ASCII)),
                Base64.NO_WRAP,
            )
            if (acceptHeader.isNotEmpty() && acceptHeader != expectedAccept) {
                throw IOException("Invalid Sec-WebSocket-Accept from Worker")
            }

            return WorkerWebSocket(socket, DataInputStream(inp), out)
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder(128)
        var gotAny = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (gotAny) sb.toString() else null
            gotAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 8192) break
        }
        return sb.toString()
    }

    /**
     * Minimal, thread-safe RFC 6455 WebSocket binary framer with client masking,
     * fragmented message reassembly, Ping/Pong, and Close frames.
     */
    private class WorkerWebSocket(
        private val socket: Socket,
        private val input: DataInputStream,
        private val output: BufferedOutputStream,
    ) {
        private val writeLock = Any()
        private val closed = AtomicBoolean(false)

        fun sendBinary(payload: ByteArray) {
            sendFrame(opcode = 0x02, payload = payload)
        }

        fun sendPing() {
            sendFrame(opcode = 0x09, payload = ByteArray(0))
        }

        private fun sendPong(payload: ByteArray) {
            sendFrame(opcode = 0x0A, payload = payload)
        }

        private fun sendFrame(opcode: Int, payload: ByteArray) {
            if (closed.get()) throw IOException("WebSocket closed")
            val mask = ByteArray(4).also { secureRandom.nextBytes(it) }
            val len = payload.size
            synchronized(writeLock) {
                if (closed.get()) throw IOException("WebSocket closed")
                output.write(0x80 or (opcode and 0x0F))
                when {
                    len <= 125 -> output.write(0x80 or len)
                    len <= 65535 -> {
                        output.write(0x80 or 126)
                        output.write((len ushr 8) and 0xFF)
                        output.write(len and 0xFF)
                    }
                    else -> {
                        output.write(0x80 or 127)
                        val l = len.toLong()
                        for (shift in 56 downTo 0 step 8) {
                            output.write(((l ushr shift) and 0xFFL).toInt())
                        }
                    }
                }
                output.write(mask)
                if (len > 0) {
                    val masked = ByteArray(len)
                    for (i in 0 until len) {
                        masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                    }
                    output.write(masked)
                }
                output.flush()
            }
        }

        /**
         * Reads the next complete Binary WebSocket message (reassembling fragmented frames
         * and transparently replying to server Pings). Returns null on clean Close / EOF.
         */
        fun readBinaryMessage(timeoutMs: Int): ByteArray? {
            socket.soTimeout = timeoutMs
            var fragmented: ByteArrayOutputStream? = null

            while (!closed.get()) {
                val b0 = try {
                    input.readUnsignedByte()
                } catch (_: EOFException) {
                    return null
                }
                val b1 = input.readUnsignedByte()

                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var payloadLen = (b1 and 0x7F).toLong()

                if (payloadLen == 126L) {
                    payloadLen = input.readUnsignedShort().toLong()
                } else if (payloadLen == 127L) {
                    payloadLen = input.readLong()
                }
                if (payloadLen < 0L || payloadLen > 16L * 1024L * 1024L) {
                    throw IOException("Invalid WebSocket frame length: $payloadLen")
                }

                val maskKey = if (masked) {
                    ByteArray(4).also { input.readFully(it) }
                } else {
                    null
                }

                val payload = ByteArray(payloadLen.toInt())
                if (payload.isNotEmpty()) {
                    input.readFully(payload)
                    if (maskKey != null) {
                        for (i in payload.indices) {
                            payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                        }
                    }
                }

                when (opcode) {
                    0x08 -> { // CLOSE
                        close()
                        return null
                    }
                    0x09 -> { // PING -> reply PONG
                        runCatching { sendPong(payload) }
                    }
                    0x0A -> { // PONG -> ignore
                    }
                    0x02, 0x01 -> { // BINARY (or TEXT fallback)
                        if (fin && fragmented == null) {
                            return if (opcode == 0x02) payload else continue
                        }
                        if (opcode == 0x02) {
                            val acc = fragmented ?: ByteArrayOutputStream(payload.size * 2).also { fragmented = it }
                            acc.write(payload)
                            if (fin) {
                                val full = acc.toByteArray()
                                fragmented = null
                                return full
                            }
                        }
                    }
                    0x00 -> { // CONTINUATION
                        val acc = fragmented
                        if (acc != null) {
                            acc.write(payload)
                            if (fin) {
                                val full = acc.toByteArray()
                                fragmented = null
                                return full
                            }
                        }
                    }
                }
            }
            return null
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching {
                synchronized(writeLock) {
                    val mask = ByteArray(4).also { secureRandom.nextBytes(it) }
                    output.write(0x88) // FIN + CLOSE
                    output.write(0x80) // MASK + len 0
                    output.write(mask)
                    output.flush()
                }
            }
            runCatching { socket.close() }
        }
    }
}
