package com.example.vpn

import android.net.Network
import android.os.Process
import android.util.Base64
import com.example.model.CloudflareProxyCountryGroup
import com.example.model.LogLevel
import com.example.model.Nat64Preset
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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Native Kotlin implementation of the "Psiphon + CloudFlare" client bridge
 * combining the Rust Worker Client architecture (DoH + api.ip.sb GeoIP + TCP-443 ping,
 * NAT64 /96 synthesis, optional Secret + HMAC-SHA256 ACK, pre-warmed WS pool, 64 KB chunks)
 * with full backward compatibility for secretless chat.v2 Workers.
 *
 * Architecture:
 *  Device / Tun2Socks / LAN -> Local SOCKS5 (:localSocksPort) & HTTP (:localHttpPort)
 *    -> Pre-warmed WebSocket Pool (wss://<worker>, subprotocol "chat.v2", 16-byte XOR framing)
 *    -> Dialed THROUGH Hop 1 Psiphon's local SOCKS5 proxy (127.0.0.1:<hop1SocksPort>)
 *    -> Cloudflare Worker -> Selected ProxyIP (or NAT64 /96) -> Open Internet
 */
class CloudflareWorkerBridge(
    private val hop1SocksPort: Int,
    private val localSocksPort: Int,
    private val localHttpPort: Int,
    private val lanProxyEnabled: Boolean,
    private val workerUrl: String,
    private val workerSecret: String = "",
    private val cleanCfIp: String,
    private val proxyIpDomain: String,
    private val preferredRegionCode: String,
    private val selectedCountry: String = "",
    private val selectedSingleProxyIp: String = "",
    private val nat64Preset: Nat64Preset = Nat64Preset.DISABLED,
    private val onProxyGroupsDiscovered: (List<CloudflareProxyCountryGroup>) -> Unit = {},
    private val onLog: (LogLevel, String) -> Unit,
    private val onBytesUpdate: (sent: Long, received: Long) -> Unit,
) {
    companion object {
        // No default Worker URL: user must provide their own Worker endpoint.
        const val DEFAULT_WORKER_URL = ""
        const val DEFAULT_PROXYIP_DOMAIN = "Bpb.yousef.isegaro.com"

        private const val WS_SUBPROTOCOL = "chat.v2"
        private const val WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val ACK_TIMEOUT_MS = 8_000
        private const val DOH_TIMEOUT_MS = 6_000
        private const val GEOIP_TIMEOUT_MS = 5_000
        private const val TCP_PROBE_PORT = 443
        private const val TCP_PROBE_TIMEOUT_MS = 1_200
        private const val RELAY_BUFFER_SIZE = 64 * 1024 // 64 KB (matches Rust CHUNK_SIZE)
        private const val WS_POOL_SIZE = 6
        private const val WS_POOL_MAX_AGE_MS = 30_000L
        private const val WS_PING_INTERVAL_SEC = 20L
        private const val MAX_PROXY_IPS = 4 // Stick strictly to the 4 lowest-ping ProxyIPs
        private const val IPTOS_LOWDELAY = 0x10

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
         * Derives 16-byte stream key from `nonce` and `secret` (matches Rust `derive_key`).
         * When `secret` is blank, returns `nonce` directly (matches secretless Python Worker).
         */
        fun deriveKey(nonce: ByteArray, secret: String): ByteArray {
            val sb = secret.trim().toByteArray(Charsets.UTF_8)
            if (sb.isEmpty()) return nonce.copyOf(16)
            val k = ByteArray(16)
            for (i in 0 until 16) {
                k[i] = (sb[i % sb.size].toInt() xor nonce[i].toInt()).toByte()
            }
            return k
        }

        private fun hmacSha256Prefix16(key: ByteArray, message: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(message).copyOf(16)
        }

        /**
         * Converts IPv4 bytes into a NAT64 /96 IPv6 address (matches Rust `ipv4_to_nat64`).
         */
        fun ipv4ToNat64(prefix96: String, ipv4: ByteArray): ByteArray? {
            if (prefix96.isBlank() || ipv4.size != 4) return null
            val base = runCatching { InetAddress.getByName(prefix96).address }.getOrNull() ?: return null
            if (base.size != 16) return null
            val out = base.copyOf()
            System.arraycopy(ipv4, 0, out, 12, 4)
            return out
        }

        /**
         * Builds the Worker init packet matching both Rust `build_init` (with secret) and
         * Python `build_init_packet` (without secret).
         * Returns Pair(initPacketBytes, derivedXorKey).
         */
        fun buildInitPacket(
            secret: String,
            workerAtype: Int,
            targetHost: String,
            targetPort: Int,
            proxyIpStr: String,
            nat64V6Bytes: ByteArray? = null,
        ): Pair<ByteArray, ByteArray> {
            val nonce = ByteArray(16).also { secureRandom.nextBytes(it) }
            val key = deriveKey(nonce, secret)

            val body = ByteArrayOutputStream(64 + proxyIpStr.length)
            body.write(1) // cmd = 1 (TCP)
            body.write((targetPort ushr 8) and 0xFF)
            body.write(targetPort and 0xFF)

            if (nat64V6Bytes != null && nat64V6Bytes.size == 16) {
                body.write(3)
                body.write(nat64V6Bytes)
            } else {
                body.write(workerAtype and 0xFF)
                when (workerAtype) {
                    1 -> {
                        val addr = InetAddress.getByName(targetHost).address
                        if (addr.size != 4) throw IOException("Invalid IPv4 target: $targetHost")
                        body.write(addr)
                    }
                    2 -> {
                        val hostBytes = targetHost.toByteArray(Charsets.UTF_8)
                        val clamped = hostBytes.size.coerceAtMost(255)
                        body.write(clamped)
                        body.write(hostBytes, 0, clamped)
                    }
                    3 -> {
                        val addr = InetAddress.getByName(targetHost).address
                        if (addr.size != 16) throw IOException("Invalid IPv6 target: $targetHost")
                        body.write(addr)
                    }
                    else -> throw IOException("Unsupported address type: $workerAtype")
                }
            }

            val proxyBytes = proxyIpStr.trim().toByteArray(Charsets.UTF_8)
            val proxyLen = proxyBytes.size.coerceAtMost(65535)
            body.write((proxyLen ushr 8) and 0xFF)
            body.write(proxyLen and 0xFF)
            body.write(proxyBytes, 0, proxyLen)

            val encryptedBody = xorBytes(body.toByteArray(), key)
            val packet = ByteArray(16 + encryptedBody.size)
            System.arraycopy(nonce, 0, packet, 0, 16)
            System.arraycopy(encryptedBody, 0, packet, 16, encryptedBody.size)
            return packet to key
        }

        fun extractTwoLetterCodeStatic(countryLabel: String): String {
            val m = Regex("""\(([A-Za-z]{2})\)""").find(countryLabel)
            val found = m?.groupValues?.getOrNull(1)?.uppercase().orEmpty()
            if (found.length == 2 && found.all { it in 'A'..'Z' }) return found
            val trimmed = countryLabel.trim().uppercase()
            if (trimmed.length == 2 && trimmed.all { it in 'A'..'Z' }) return trimmed
            return ""
        }

        private fun isLiteralIp(value: String): Boolean {
            val v = value.trim()
            if (v.matches(Regex("""^\d{1,3}(\.\d{1,3}){3}$"""))) {
                val parts = v.split('.')
                return parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
            }
            if (v.contains(':') && v.length >= 3) {
                return runCatching { InetAddress.getByName(v) is Inet6Address }.getOrDefault(false)
            }
            return false
        }

        /**
         * Rust-exact Step 1 (`get_ips_from_doh`):
         * Queries both Cloudflare DoH (`cloudflare-dns.com/dns-query`) and Google DoH
         * (`dns.google/resolve`) with `Accept: application/dns-json`, collects all valid A-record IPs,
         * and falls back to system DNS lookup if DoH returns empty.
         */
        fun fetchIpsFromDoh(
            domainInput: String,
            socksPort: Int? = null,
            directNetwork: Network? = null,
            timeoutMs: Int = DOH_TIMEOUT_MS,
        ): List<String> {
            val trimmed = domainInput.trim()
                .removePrefix("https://")
                .removePrefix("http://")
                .substringBefore("/")
                .substringBefore(":")
                .ifBlank { DEFAULT_PROXYIP_DOMAIN }

            // Allow pasting raw comma/whitespace-separated IPs directly
            if (isLiteralIp(trimmed)) return listOf(trimmed)
            val pastedIps = trimmed.split(',', ' ', '\n', ';')
                .map { it.trim() }
                .filter { isLiteralIp(it) }
                .distinct()
            if (pastedIps.isNotEmpty() && pastedIps.size == trimmed.split(',', ' ', '\n', ';').count { it.isNotBlank() }) {
                return pastedIps
            }

            val ips = LinkedHashSet<String>()
            val encodedDomain = runCatching { URLEncoder.encode(trimmed, "UTF-8") }.getOrDefault(trimmed)
            val endpoints = listOf(
                Triple("cloudflare-dns.com", 443, "/dns-query?name=$encodedDomain&type=A"),
                Triple("dns.google", 443, "/resolve?name=$encodedDomain&type=A"),
            )

            val pool = Executors.newFixedThreadPool(2)
            try {
                val futures = endpoints.map { (host, port, path) ->
                    pool.submit<List<String>> {
                        val found = mutableListOf<String>()
                        runCatching {
                            val (status, body) = simpleHttpsGetStatic(
                                host = host,
                                port = port,
                                path = path,
                                headers = mapOf(
                                    "Accept" to "application/dns-json",
                                    "User-Agent" to "Mozilla/5.0",
                                ),
                                socksPort = socksPort,
                                directNetwork = directNetwork,
                                timeoutMs = timeoutMs,
                            )
                            if (status == 200 && body.isNotBlank()) {
                                val json = JSONObject(body)
                                val answers = json.optJSONArray("Answer")
                                if (answers != null) {
                                    for (i in 0 until answers.length()) {
                                        val data = answers.optJSONObject(i)?.optString("data", "")?.trim().orEmpty()
                                        if (isLiteralIp(data)) {
                                            found.add(data)
                                        }
                                    }
                                }
                            }
                        }
                        found
                    }
                }
                for (f in futures) {
                    runCatching { ips.addAll(f.get((timeoutMs + 1500L), TimeUnit.MILLISECONDS)) }
                }
            } finally {
                pool.shutdownNow()
            }

            // Fallback to system DNS just like Rust `tokio::net::lookup_host((domain, 443))`
            if (ips.isEmpty()) {
                runCatching {
                    val addrs = if (directNetwork != null) {
                        directNetwork.getAllByName(trimmed)
                    } else {
                        InetAddress.getAllByName(trimmed)
                    }
                    addrs.mapNotNull { it.hostAddress?.trim() }
                        .filter { isLiteralIp(it) }
                        .forEach { ips.add(it) }
                }
            }
            return ips.toList()
        }

        /**
         * Rust-exact Step 2 (`get_country_ip_sb`):
         * Queries `https://api.ip.sb/geoip/<ip>` with `User-Agent: Mozilla/5.0` and
         * `Accept: application/json` (5s timeout). Falls back to `https://ipwho.is/<ip>` if unavailable.
         */
        private fun lookupCountryIpSb(
            ip: String,
            socksPort: Int?,
            directNetwork: Network?,
            timeoutMs: Int = GEOIP_TIMEOUT_MS,
        ): Triple<String, String, String> {
            // Primary: api.ip.sb/geoip/<ip> (exact Rust method)
            runCatching {
                val (status, body) = simpleHttpsGetStatic(
                    host = "api.ip.sb",
                    port = 443,
                    path = "/geoip/$ip",
                    headers = mapOf(
                        "User-Agent" to "Mozilla/5.0",
                        "Accept" to "application/json",
                    ),
                    socksPort = socksPort,
                    directNetwork = directNetwork,
                    timeoutMs = timeoutMs,
                )
                if (status in 200..299 && body.isNotBlank()) {
                    val json = JSONObject(body)
                    val code = json.optString("country_code", "").trim().uppercase()
                    val country = json.optString("country", "").trim()
                    if (code.length == 2) {
                        return Triple(ip, code, country.ifBlank { code })
                    }
                }
            }
            // Secondary fallback: ipwho.is/<ip>
            runCatching {
                val (status, body) = simpleHttpsGetStatic(
                    host = "ipwho.is",
                    port = 443,
                    path = "/$ip",
                    headers = mapOf(
                        "User-Agent" to "Mozilla/5.0",
                        "Accept" to "application/json",
                    ),
                    socksPort = socksPort,
                    directNetwork = directNetwork,
                    timeoutMs = timeoutMs,
                )
                if (status in 200..299 && body.isNotBlank()) {
                    val json = JSONObject(body)
                    val code = json.optString("country_code", "").trim().uppercase()
                    val country = json.optString("country", "").trim()
                    if (code.length == 2) {
                        return Triple(ip, code, country.ifBlank { code })
                    }
                }
            }
            return Triple(ip, "XX", "Unknown")
        }

        /**
         * Rust-exact ProxyIP Scanner & Categorizer:
         * 1) Resolve all A-record IPs via Cloudflare + Google DoH (`get_ips_from_doh`)
         * 2) Concurrently lookup country via `https://api.ip.sb/geoip/<ip>` (`group_ips_by_country`)
         * 3) Group by ISO country code and sort descending by IP count.
         * Works WITHOUT needing a Worker URL — works both through active SOCKS5 or direct network!
         */
        fun fetchCategorizedProxyIps(
            proxyIpDomain: String,
            socksPort: Int? = null,
            directNetwork: Network? = null,
        ): List<CloudflareProxyCountryGroup> {
            val ips = fetchIpsFromDoh(
                domainInput = proxyIpDomain,
                socksPort = socksPort,
                directNetwork = directNetwork,
            )
            if (ips.isEmpty()) return emptyList()

            val concurrency = ips.size.coerceIn(1, 16)
            val pool = Executors.newFixedThreadPool(concurrency) { r ->
                Thread(r, "phoenix-geoip").apply { isDaemon = true }
            }
            val grouped = LinkedHashMap<String, Pair<String, MutableList<String>>>()
            try {
                val futures: List<Future<Triple<String, String, String>>> = ips.map { ip ->
                    pool.submit<Triple<String, String, String>> {
                        lookupCountryIpSb(ip, socksPort, directNetwork)
                    }
                }
                for (f in futures) {
                    val (ip, code, country) = runCatching {
                        f.get(GEOIP_TIMEOUT_MS + 3_000L, TimeUnit.MILLISECONDS)
                    }.getOrNull() ?: continue
                    if (code.equals("IL", ignoreCase = true)) continue
                    val entry = grouped.getOrPut(code) { country to mutableListOf() }
                    entry.second.add(ip)
                }
            } finally {
                pool.shutdownNow()
            }

            return grouped.entries.map { (code, pair) ->
                val (countryName, list) = pair
                val normalizedCode = if (code == "XX") "" else code
                CloudflareProxyCountryGroup(
                    countryLabel = if (normalizedCode.isNotEmpty()) "$countryName ($normalizedCode)" else countryName,
                    regionCode = normalizedCode,
                    proxies = list.distinct(),
                )
            }.sortedByDescending { it.proxies.size }
        }

        /**
         * Rust-exact Step 3 (`probe_tcp_ping` + `ping_ips_last_priority`):
         * Concurrently probes TCP port 443 for every IP in a country with 1200ms timeout,
         * sorting fastest reachable IPs first and timeouts (-1) last.
         */
        fun pingCountryIps(
            ips: List<String>,
            socksPort: Int? = null,
            directNetwork: Network? = null,
            timeoutMs: Int = TCP_PROBE_TIMEOUT_MS,
        ): Pair<List<String>, Map<String, Int>> {
            val distinct = ips.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            if (distinct.isEmpty()) return emptyList<String>() to emptyMap()

            val concurrency = distinct.size.coerceIn(1, 24)
            val pool = Executors.newFixedThreadPool(concurrency) { r ->
                Thread(r, "phoenix-cf-ping").apply { isDaemon = true }
            }
            val results = ConcurrentHashMap<String, Int>()
            try {
                val futures = distinct.map { ip ->
                    pool.submit {
                        val ms = probeTcpPing443(ip, socksPort, directNetwork, timeoutMs)
                        results[ip] = ms
                    }
                }
                for (f in futures) {
                    runCatching { f.get(timeoutMs + 1500L, TimeUnit.MILLISECONDS) }
                }
            } finally {
                pool.shutdownNow()
            }

            val sortedIps = distinct.sortedWith(
                compareBy<String> { ip ->
                    val p = results[ip] ?: -1
                    if (p >= 0) 0 else 1
                }.thenBy { ip ->
                    val p = results[ip] ?: -1
                    if (p >= 0) p else Int.MAX_VALUE
                },
            )
            return sortedIps to results.toMap()
        }

        private fun probeTcpPing443(
            ip: String,
            socksPort: Int?,
            directNetwork: Network?,
            timeoutMs: Int,
        ): Int {
            val startNs = System.nanoTime()
            var sock: Socket? = null
            return try {
                if (socksPort != null && socksPort > 0) {
                    sock = openSocks5SocketStatic(
                        socksPort = socksPort,
                        targetHost = ip,
                        targetPort = TCP_PROBE_PORT,
                        sniHost = ip,
                        isTls = false,
                        allowUntrustedCert = true,
                        timeoutMs = timeoutMs,
                    )
                } else {
                    sock = directNetwork?.socketFactory?.createSocket() ?: Socket()
                    sock.tcpNoDelay = true
                    sock.soTimeout = timeoutMs
                    sock.connect(InetSocketAddress(ip, TCP_PROBE_PORT), timeoutMs)
                }
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
                elapsedMs
            } catch (_: Exception) {
                -1
            } finally {
                runCatching { sock?.close() }
            }
        }

        private fun simpleHttpsGetStatic(
            host: String,
            port: Int,
            path: String,
            headers: Map<String, String>,
            socksPort: Int?,
            directNetwork: Network?,
            timeoutMs: Int,
        ): Pair<Int, String> {
            var sock: Socket? = null
            try {
                sock = if (socksPort != null && socksPort > 0) {
                    openSocks5SocketStatic(
                        socksPort = socksPort,
                        targetHost = host,
                        targetPort = port,
                        sniHost = host,
                        isTls = true,
                        allowUntrustedCert = false,
                        timeoutMs = timeoutMs,
                    )
                } else {
                    val raw = directNetwork?.socketFactory?.createSocket() ?: Socket()
                    raw.tcpNoDelay = true
                    raw.soTimeout = timeoutMs
                    val addr = if (directNetwork != null) {
                        InetSocketAddress(directNetwork.getByName(host), port)
                    } else {
                        InetSocketAddress(host, port)
                    }
                    raw.connect(addr, timeoutMs)
                    val ssl = defaultSslFactory.createSocket(raw, host, port, true) as SSLSocket
                    ssl.tcpNoDelay = true
                    ssl.soTimeout = timeoutMs
                    runCatching {
                        val params = ssl.sslParameters
                        params.serverNames = listOf(SNIHostName(host))
                        params.endpointIdentificationAlgorithm = "HTTPS"
                        ssl.sslParameters = params
                    }
                    ssl.startHandshake()
                    ssl
                }

                val out = BufferedOutputStream(sock.getOutputStream())
                val req = buildString {
                    append("GET ").append(path).append(" HTTP/1.1\r\n")
                    append("Host: ").append(host).append("\r\n")
                    for ((k, v) in headers) {
                        append(k).append(": ").append(v).append("\r\n")
                    }
                    append("Connection: close\r\n\r\n")
                }
                out.write(req.toByteArray(Charsets.US_ASCII))
                out.flush()
                return readHttpBodyStatic(sock.getInputStream())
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

    private data class PooledWs(
        val ws: WorkerWebSocket,
        val createdAtMs: Long,
    )

    private val running = AtomicBoolean(false)
    private val bytesSent = AtomicLong(0L)
    private val bytesReceived = AtomicLong(0L)
    private val wsPool = ArrayBlockingQueue<PooledWs>(WS_POOL_SIZE)

    @Volatile
    private var selectedProxyIp: String = selectedSingleProxyIp.trim().ifBlank { proxyIpDomain.ifBlank { DEFAULT_PROXYIP_DOMAIN } }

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

    private val secretTrimmed: String = workerSecret.trim()
    private val cleanIpTrimmed: String = cleanCfIp.trim()
    private val domainTrimmed: String = proxyIpDomain.trim().ifBlank { DEFAULT_PROXYIP_DOMAIN }
    private val endpoint: ParsedWorkerEndpoint = parseWorkerEndpoint(workerUrl)

    fun isRunning(): Boolean = running.get()

    /**
     * Resolves ProxyIPs via Rust DoH + api.ip.sb method (through Hop 1 Psiphon SOCKS5),
     * launches the pre-warmed WebSocket pool, and starts local SOCKS5 + HTTP proxy servers.
     */
    fun start(): StartResult {
        if (endpoint.host.isBlank()) {
            throw IOException("CloudFlare Worker URL is empty — set your Worker URL in Settings → Network & Proxy.")
        }
        if (!running.compareAndSet(false, true)) {
            return StartResult(
                actualSocksPort = socksServer?.localPort ?: localSocksPort,
                actualHttpPort = httpServer?.localPort ?: localHttpPort,
                resolvedCountryLabel = "CloudFlare",
                resolvedRegionCode = preferredRegionCode.ifBlank { "CF" },
                activeProxyCount = 1,
            )
        }

        val (resolvedProxyStr, countryLabel, regionCode, proxyCount) = resolveProxyIpsRustStyle()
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
            Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
                    r.run()
                },
                "phoenix-cf-worker",
            ).apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY + 1
            }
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

        // Start pre-warmed WebSocket pool workers (matching Rust start_ws_pool(WS_POOL_SIZE))
        repeat(WS_POOL_SIZE) { idx ->
            pool.execute { wsPoolFillerLoop(idx) }
        }

        pool.execute { acceptLoop(sServer, isHttp = false) }
        pool.execute { acceptLoop(hServer, isHttp = true) }

        val hostDisplay = if (lanProxyEnabled) "0.0.0.0" else "127.0.0.1"
        val nat64Tag = if (nat64Preset != Nat64Preset.DISABLED) " | NAT64=${nat64Preset.label}" else ""
        val secTag = if (secretTrimmed.isNotEmpty()) " | HMAC-Secret" else ""
        onLog(
            LogLevel.TUNNEL,
            "[CloudFlare] Ready! Worker=${endpoint.host} | Exit=$countryLabel ($proxyCount ProxyIP)$nat64Tag$secTag | SOCKS5 $hostDisplay:${sServer.localPort} • HTTP $hostDisplay:${hServer.localPort}",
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
        while (true) {
            val item = wsPool.poll() ?: break
            runCatching { item.ws.close() }
        }
        runCatching { socksServer?.close() }
        socksServer = null
        runCatching { httpServer?.close() }
        httpServer = null
        runCatching { scheduler?.shutdownNow() }
        scheduler = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
    }

    private fun wsPoolFillerLoop(workerIdx: Int) {
        while (running.get()) {
            try {
                if (wsPool.size >= WS_POOL_SIZE) {
                    Thread.sleep(50L)
                    continue
                }
                val ws = openWorkerWebSocket()
                val offered = wsPool.offer(PooledWs(ws, System.currentTimeMillis()), 250L, TimeUnit.MILLISECONDS)
                if (!offered) {
                    runCatching { ws.close() }
                }
            } catch (_: InterruptedException) {
                break
            } catch (_: Exception) {
                try {
                    Thread.sleep(300L + workerIdx * 75L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun borrowPooledWebSocket(): WorkerWebSocket {
        val now = System.currentTimeMillis()
        while (true) {
            val pooled = wsPool.poll() ?: break
            if ((now - pooled.createdAtMs) <= WS_POOL_MAX_AGE_MS && !pooled.ws.isClosed()) {
                return pooled.ws
            }
            runCatching { pooled.ws.close() }
        }
        val waited = runCatching { wsPool.poll(350L, TimeUnit.MILLISECONDS) }.getOrNull()
        if (waited != null && !waited.ws.isClosed()) {
            return waited.ws
        }
        return openWorkerWebSocket()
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
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return ParsedWorkerEndpoint(isTls = true, host = "", port = 443, pathAndQuery = "/")
        }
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
     * Resolves ProxyIPs using the Rust DoH + api.ip.sb + TCP-443 ping pipeline through Hop 1 Psiphon.
     * Respects an explicitly picked single ProxyIP (`selectedSingleProxyIp`) if provided!
     */
    private fun resolveProxyIpsRustStyle(): ResolvedProxySelection {
        val singleOverride = selectedSingleProxyIp.trim()
        if (singleOverride.isNotEmpty() && isLiteralIp(singleOverride)) {
            val code = selectedCountry.trim().uppercase().ifBlank { preferredRegionCode.trim().uppercase() }
            onLog(
                LogLevel.INFO,
                "[CloudFlare] Using selected ProxyIP $singleOverride (${code.ifBlank { "CF" }}) directly.",
            )
            return ResolvedProxySelection(
                proxyIpCsv = singleOverride,
                countryLabel = if (code.isNotEmpty()) code else singleOverride,
                regionCode = code.ifBlank { "CF" },
                count = 1,
            )
        }

        onLog(
            LogLevel.INFO,
            "[CloudFlare] Resolving ProxyIPs ($domainTrimmed) via Cloudflare+Google DoH + api.ip.sb…",
        )
        val groups = runCatching {
            fetchCategorizedProxyIps(
                proxyIpDomain = domainTrimmed,
                socksPort = hop1SocksPort,
                directNetwork = null,
            )
        }.getOrElse { e ->
            onLog(LogLevel.WARN, "[CloudFlare] DoH/GeoIP fallback (${e.message}); delegating $domainTrimmed to Worker.")
            emptyList()
        }

        if (groups.isEmpty()) {
            return ResolvedProxySelection(
                proxyIpCsv = domainTrimmed,
                countryLabel = "CloudFlare Auto",
                regionCode = preferredRegionCode.trim().uppercase().ifBlank { "CF" },
                count = 1,
            )
        }

        discoveredGroups = groups
        runCatching { onProxyGroupsDiscovered(groups) }

        val totalDiscovered = groups.sumOf { it.proxies.size }
        onLog(
            LogLevel.INFO,
            "[CloudFlare] Rust Scanner found $totalDiscovered ProxyIPs across ${groups.size} countries.",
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
                // Sort by TCP-443 ping if available, else keep discovered order
                val sorted = matched.proxies.distinct().sortedBy { ip ->
                    val p = matched.ipPings[ip]
                    if (p != null && p >= 0) p else Int.MAX_VALUE
                }
                val picked = sorted.take(MAX_PROXY_IPS)
                val code = matched.regionCode.ifBlank { prefUpper.take(2) }
                return ResolvedProxySelection(
                    proxyIpCsv = picked.joinToString(","),
                    countryLabel = matched.countryLabel,
                    regionCode = code,
                    count = picked.size,
                )
            }
        }

        val combined = groups.flatMap { it.proxies }.distinct().take(MAX_PROXY_IPS)
        val firstCountryCode = groups.firstOrNull()?.regionCode?.ifBlank { "CF" } ?: "CF"
        return ResolvedProxySelection(
            proxyIpCsv = combined.joinToString(","),
            countryLabel = "CloudFlare Mixed (${groups.size})",
            regionCode = firstCountryCode,
            count = combined.size,
        )
    }

    /**
     * Live-switches the active CloudFlare ProxyIP country or single IP without disconnecting Hop 1 Psiphon!
     */
    fun switchSelectedCountry(newCountry: String, singleIp: String = ""): Pair<String, String> {
        val single = singleIp.trim()
        if (single.isNotEmpty() && isLiteralIp(single)) {
            selectedProxyIp = single
            val code = newCountry.trim().uppercase().ifBlank { "CF" }
            onLog(LogLevel.TUNNEL, "[CloudFlare] Live-switched ProxyIP -> $single ($code).")
            return single to code
        }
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

    private fun resolveNat64V6(targetHost: String, workerAtype: Int): ByteArray? {
        if (nat64Preset == Nat64Preset.DISABLED || nat64Preset.prefix.isBlank()) return null
        return when (workerAtype) {
            1 -> {
                val v4 = runCatching { InetAddress.getByName(targetHost).address }.getOrNull()
                if (v4 != null && v4.size == 4) ipv4ToNat64(nat64Preset.prefix, v4) else null
            }
            2 -> {
                val v4 = runCatching {
                    InetAddress.getAllByName(targetHost).firstOrNull { it is Inet4Address }?.address
                }.getOrNull()
                if (v4 != null && v4.size == 4) ipv4ToNat64(nat64Preset.prefix, v4) else null
            }
            else -> null
        }
    }

    private fun openTunnelSocketToWorker(connectHost: String, connectPort: Int, timeoutMs: Int): Socket {
        val raw = Socket()
        raw.tcpNoDelay = true
        raw.keepAlive = true
        runCatching {
            raw.trafficClass = IPTOS_LOWDELAY
            raw.sendBufferSize = 65_536
            raw.receiveBufferSize = 131_072
        }
        raw.soTimeout = timeoutMs
        raw.connect(InetSocketAddress("127.0.0.1", hop1SocksPort), timeoutMs)

        try {
            val out = raw.getOutputStream()
            val inp = DataInputStream(raw.getInputStream())

            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val v = inp.readUnsignedByte()
            val m = inp.readUnsignedByte()
            if (v != 5 || m != 0) throw IOException("Hop 1 SOCKS5 auth failed ($v/$m)")

            val connectReq = ByteArrayOutputStream(32)
            connectReq.write(0x05)
            connectReq.write(0x01)
            connectReq.write(0x00)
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
            inp.readUnsignedByte()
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
            inp.readUnsignedShort()

            if (!endpoint.isTls) {
                return raw
            }

            val sslFactory = if (cleanIpTrimmed.isNotEmpty()) trustAllSslFactory else defaultSslFactory
            val sslSock = sslFactory.createSocket(raw, endpoint.host, connectPort, true) as SSLSocket
            sslSock.tcpNoDelay = true
            sslSock.keepAlive = true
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

    private fun verifyWorkerAck(ack: ByteArray?, key: ByteArray): Boolean {
        if (ack == null || ack.size < 16) return false
        if (secretTrimmed.isEmpty()) return true
        val decrypted = xorBytes(ack, key)
        val expected = hmacSha256Prefix16(key, "OK".toByteArray(Charsets.US_ASCII))
        for (i in 0 until 16) {
            if (decrypted[i] != expected[i]) return false
        }
        return true
    }

    private fun handleSocksClient(client: Socket) {
        var ws: WorkerWebSocket? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = 15_000
            val cin = DataInputStream(BufferedInputStream(client.getInputStream(), 32768))
            val cout = BufferedOutputStream(client.getOutputStream(), 32768)

            val ver = cin.readUnsignedByte()
            val nMethods = cin.readUnsignedByte()
            if (ver != 5) return
            val methods = ByteArray(nMethods)
            cin.readFully(methods)

            cout.write(byteArrayOf(0x05, 0x00))
            cout.flush()

            val reqVer = cin.readUnsignedByte()
            val cmd = cin.readUnsignedByte()
            cin.readUnsignedByte()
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

            val nat64V6 = resolveNat64V6(targetHost, workerAtype)
            val (initPacket, key) = buildInitPacket(
                secret = secretTrimmed,
                workerAtype = workerAtype,
                targetHost = targetHost,
                targetPort = targetPort,
                proxyIpStr = selectedProxyIp,
                nat64V6Bytes = nat64V6,
            )

            ws = borrowPooledWebSocket()
            ws.sendBinary(initPacket)
            val ack = ws.readBinaryMessage(ACK_TIMEOUT_MS)
            if (!verifyWorkerAck(ack, key)) {
                throw IOException("Invalid handshake ACK from worker")
            }

            cout.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            cout.flush()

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

    private fun handleHttpProxyClient(client: Socket) {
        var ws: WorkerWebSocket? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = 15_000
            val cin = BufferedInputStream(client.getInputStream(), 32768)
            val cout = BufferedOutputStream(client.getOutputStream(), 32768)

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
            val nat64V6 = resolveNat64V6(targetHost, workerAtype)
            val (initPacket, key) = buildInitPacket(
                secret = secretTrimmed,
                workerAtype = workerAtype,
                targetHost = targetHost,
                targetPort = targetPort,
                proxyIpStr = selectedProxyIp,
                nat64V6Bytes = nat64V6,
            )

            ws = borrowPooledWebSocket()
            ws.sendBinary(initPacket)
            val ack = ws.readBinaryMessage(ACK_TIMEOUT_MS)
            if (!verifyWorkerAck(ack, key)) {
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
                append("User-Agent: Phoenix-CF/2.0\r\n\r\n")
            }

            val out = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
            val inp = BufferedInputStream(socket.getInputStream(), 64 * 1024)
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

    private class WorkerWebSocket(
        private val socket: Socket,
        private val input: DataInputStream,
        private val output: BufferedOutputStream,
    ) {
        private val writeLock = Any()
        private val closed = AtomicBoolean(false)

        fun isClosed(): Boolean = closed.get() || socket.isClosed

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
                    0x08 -> {
                        close()
                        return null
                    }
                    0x09 -> runCatching { sendPong(payload) }
                    0x0A -> Unit
                    0x02, 0x01 -> {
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
                    0x00 -> {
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
                    output.write(0x88)
                    output.write(0x80)
                    output.write(mask)
                    output.flush()
                }
            }
            runCatching { socket.close() }
        }
    }
}
