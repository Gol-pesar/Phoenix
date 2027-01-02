package com.example.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.example.model.FrontingCdnProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class EscapeVectorKind {
    WEBRTC_CONDUIT,
    QUIC_UDP443,
    IPV6_DIRECT,
    MULTI_CDN,
    ALT_PORTS,
    DNS_TUNNEL_RECURSIVE,
}

enum class EscapeRecommendation {
    CONDUIT_INPROXY,
    QUIC_NATIVE_RACE,
    IPV6_SURVIVAL,
    MULTI_CDN_FRAGMENT,
    ALT_PORT_DIRECT,
    DNS_TUNNEL_ONLY,
    FULL_ISOLATION,
}

data class EscapeVectorProbeResult(
    val kind: EscapeVectorKind,
    val isOpen: Boolean,
    val latencyMs: Long = 0L,
    val detail: String = "",
)

data class OpenRecursiveDnsResult(
    val ip: String,
    val providerName: String,
    val latencyMs: Long,
    val supportsTxtReflection: Boolean,
    val proofDetail: String = "",
)

data class IntranetEscapeReport(
    val isScanning: Boolean = false,
    val completedVectors: Int = 0,
    val totalVectors: Int = 6,
    val vectors: List<EscapeVectorProbeResult> = emptyList(),
    val openRecursiveDns: List<OpenRecursiveDnsResult> = emptyList(),
    val openCdnProvider: FrontingCdnProvider? = null,
    val openCdnIp: String = "",
    val openCdnSni: String = "",
    val recommendation: EscapeRecommendation = EscapeRecommendation.FULL_ISOLATION,
    val elapsedMs: Long = 0L,
    val hasScannedOnce: Boolean = false,
)

/**
 * Real-Time Iran Intranet / Extreme Whitelist Escape Radar.
 *
 * Probes 6 distinct, genuine network escape vectors in parallel (~2–3.5 seconds total):
 *  1. **WebRTC / Psiphon Conduit UDP (RFC 5389 STUN)** — detects if P2P ICE/STUN UDP punches through.
 *  2. **QUIC / UDP:443 (RFC 9000 Version Negotiation)** — detects if HTTP/3 UDP:443 is open.
 *  3. **Global IPv6 Direct TLS** — detects if IPv6 bypasses IPv4 whitelist rules.
 *  4. **Multi-CDN Whitelist Edges (Fastly / CloudFront / Azure / Cloudflare / Akamai)** — checks if ANY CDN survives.
 *  5. **Alternative Non-443 TCP Ports (8443, 2053, 2083, 2096, 80)** — detects port-specific blocks.
 *  6. **True Non-Cached Recursive DNS Outbound Escape (for dnstt / Slipstream)** — sends unique
 *     uncacheable nonce + TXT reflection queries over UDP:53 to active ISP & Iranian resolvers to
 *     distinguish REAL external recursion from cached responses and `10.10.34.x` hijacking.
 */
object IntranetEscapeScanner {

    private val random = SecureRandom()

    private val STUN_ENDPOINTS = listOf(
        Triple("74.125.250.129", 19302, "Google STUN"),
        Triple("142.250.82.127", 19302, "Google STUN-2"),
        Triple("162.159.207.0", 3478, "Cloudflare STUN"),
        Triple("193.22.17.99", 3478, "Open STUN"),
    )

    private val QUIC_ENDPOINTS = listOf(
        Triple("1.1.1.1", 443, "Cloudflare QUIC"),
        Triple("162.159.135.42", 443, "Cloudflare Edge"),
        Triple("142.250.185.46", 443, "Google QUIC"),
        Triple("151.101.1.69", 443, "Fastly QUIC"),
    )

    private val IPV6_ENDPOINTS = listOf(
        Triple("2606:4700:4700::1111", "cloudflare.com", "Cloudflare IPv6"),
        Triple("2001:4860:4860::8888", "dns.google", "Google IPv6"),
        Triple("2a04:4e42::323", "www.fastly.com", "Fastly IPv6"),
        Triple("2600:1408:c400:11::17cd:6b54", "www.apple.com", "Akamai IPv6"),
    )

    private data class CdnTarget(
        val provider: FrontingCdnProvider,
        val ip: String,
        val sni: String,
        val label: String,
    )

    private val MULTI_CDN_TARGETS = listOf(
        CdnTarget(FrontingCdnProvider.AKAMAI, "151.101.1.69", "www.fastly.com", "Fastly"),
        CdnTarget(FrontingCdnProvider.AKAMAI, "151.101.65.69", "github.githubassets.com", "Fastly-2"),
        CdnTarget(FrontingCdnProvider.AKAMAI, "13.225.78.10", "d111111abcdef8.cloudfront.net", "CloudFront"),
        CdnTarget(FrontingCdnProvider.AKAMAI, "18.165.122.10", "www.amazon.com", "CloudFront-2"),
        CdnTarget(FrontingCdnProvider.AKAMAI, "13.107.246.40", "azureedge.net", "Azure"),
        CdnTarget(FrontingCdnProvider.AKAMAI, "204.79.197.200", "www.bing.com", "Azure-2"),
        CdnTarget(FrontingCdnProvider.AKAMAI, "104.16.132.229", "www.cloudflare.com", "Cloudflare"),
        CdnTarget(FrontingCdnProvider.AKAMAI, "162.159.135.42", "speed.cloudflare.com", "Cloudflare-2"),
        CdnTarget(FrontingCdnProvider.AKAMAI, "23.215.0.136", "www.apple.com", "Akamai"),
        CdnTarget(FrontingCdnProvider.AKAMAI, "23.192.228.80", "www.adobe.com", "Akamai-2"),
    )

    private val ALT_PORT_TARGETS = listOf(
        Triple("104.16.132.229", 8443, "8443"),
        Triple("162.159.135.42", 2053, "2053"),
        Triple("104.16.132.229", 2083, "2083"),
        Triple("162.159.135.42", 2096, "2096"),
        Triple("104.16.132.229", 80, "80"),
    )

    private val IRAN_AND_PUBLIC_RESOLVERS = listOf(
        "178.22.122.100" to "Shecan",
        "185.51.200.2" to "Shecan-2",
        "10.202.10.202" to "403.online",
        "10.202.10.102" to "403.online-2",
        "78.157.42.100" to "Electro",
        "78.157.42.101" to "Electro-2",
        "185.55.226.26" to "Begzar",
        "185.55.225.25" to "Begzar-2",
        "217.218.127.127" to "TCI (Mokhaberat)",
        "217.218.155.155" to "TCI-2",
        "194.225.62.80" to "IPM Iran",
        "91.99.101.12" to "Shatel",
        "85.15.1.14" to "Shatel-2",
        "195.146.32.2" to "ParsOnline",
        "80.191.40.41" to "Asiatech",
        "5.200.200.200" to "Irancell",
        "1.1.1.1" to "Cloudflare",
        "8.8.8.8" to "Google",
        "9.9.9.9" to "Quad9",
        "4.2.2.4" to "Level3",
    )

    fun scan(
        context: Context,
        extraDnsResolvers: List<String> = emptyList(),
        directNetwork: Network? = null,
    ): Flow<IntranetEscapeReport> = channelFlow {
        val startMs = System.currentTimeMillis()
        val resolvedNetwork = directNetwork ?: NetworkUtils.findDirectPhysicalNetwork(context)
        send(IntranetEscapeReport(isScanning = true, completedVectors = 0, totalVectors = 6))

        val completed = java.util.concurrent.atomic.AtomicInteger(0)
        val vectorMap = java.util.concurrent.ConcurrentHashMap<EscapeVectorKind, EscapeVectorProbeResult>()
        val foundCdnProvider = java.util.concurrent.atomic.AtomicReference<FrontingCdnProvider?>(null)
        val foundCdnIp = java.util.concurrent.atomic.AtomicReference("")
        val foundCdnSni = java.util.concurrent.atomic.AtomicReference("")
        val foundOpenDns = java.util.concurrent.atomic.AtomicReference<List<OpenRecursiveDnsResult>>(emptyList())

        suspend fun emitProgress(finalizing: Boolean = false) {
            val ordered = EscapeVectorKind.entries.mapNotNull { vectorMap[it] }
            val currentOpenDns = foundOpenDns.get()
            val rec = computeRecommendation(ordered, currentOpenDns)
            send(
                IntranetEscapeReport(
                    isScanning = !finalizing,
                    completedVectors = completed.get().coerceAtMost(6),
                    totalVectors = 6,
                    vectors = ordered,
                    openRecursiveDns = currentOpenDns,
                    openCdnProvider = foundCdnProvider.get(),
                    openCdnIp = foundCdnIp.get(),
                    openCdnSni = foundCdnSni.get(),
                    recommendation = rec,
                    elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
                    hasScannedOnce = finalizing,
                ),
            )
        }

        coroutineScope {
            val j1 = async(Dispatchers.IO) {
                val res = probeWebRtcConduitStun(resolvedNetwork)
                vectorMap[EscapeVectorKind.WEBRTC_CONDUIT] = res
                completed.incrementAndGet()
                emitProgress()
            }
            val j2 = async(Dispatchers.IO) {
                val res = probeQuicUdp443(resolvedNetwork)
                vectorMap[EscapeVectorKind.QUIC_UDP443] = res
                completed.incrementAndGet()
                emitProgress()
            }
            val j3 = async(Dispatchers.IO) {
                val res = probeGlobalIpv6(context, resolvedNetwork)
                vectorMap[EscapeVectorKind.IPV6_DIRECT] = res
                completed.incrementAndGet()
                emitProgress()
            }
            val j4 = async(Dispatchers.IO) {
                val (res, cdnProvider, cdnIp, cdnSni) = probeMultiCdnWhitelist(resolvedNetwork)
                foundCdnProvider.set(cdnProvider)
                foundCdnIp.set(cdnIp)
                foundCdnSni.set(cdnSni)
                vectorMap[EscapeVectorKind.MULTI_CDN] = res
                completed.incrementAndGet()
                emitProgress()
            }
            val j5 = async(Dispatchers.IO) {
                val res = probeAltTcpPorts(resolvedNetwork)
                vectorMap[EscapeVectorKind.ALT_PORTS] = res
                completed.incrementAndGet()
                emitProgress()
            }
            val j6 = async(Dispatchers.IO) {
                val (res, resolvers) = probeTrueNonCachedRecursiveDns(
                    context = context,
                    extraDnsResolvers = extraDnsResolvers,
                    directNetwork = resolvedNetwork,
                )
                foundOpenDns.set(resolvers)
                vectorMap[EscapeVectorKind.DNS_TUNNEL_RECURSIVE] = res
                completed.incrementAndGet()
                emitProgress()
            }
            awaitAll(j1, j2, j3, j4, j5, j6)
        }
        emitProgress(finalizing = true)
    }

    private fun computeRecommendation(
        vectors: List<EscapeVectorProbeResult>,
        openDns: List<OpenRecursiveDnsResult>,
    ): EscapeRecommendation {
        val byKind = vectors.associateBy { it.kind }
        return when {
            byKind[EscapeVectorKind.WEBRTC_CONDUIT]?.isOpen == true -> EscapeRecommendation.CONDUIT_INPROXY
            byKind[EscapeVectorKind.QUIC_UDP443]?.isOpen == true -> EscapeRecommendation.QUIC_NATIVE_RACE
            byKind[EscapeVectorKind.IPV6_DIRECT]?.isOpen == true -> EscapeRecommendation.IPV6_SURVIVAL
            byKind[EscapeVectorKind.MULTI_CDN]?.isOpen == true -> EscapeRecommendation.MULTI_CDN_FRAGMENT
            byKind[EscapeVectorKind.ALT_PORTS]?.isOpen == true -> EscapeRecommendation.ALT_PORT_DIRECT
            openDns.isNotEmpty() -> EscapeRecommendation.DNS_TUNNEL_ONLY
            else -> EscapeRecommendation.FULL_ISOLATION
        }
    }

    /**
     * Vector 1: Real RFC 5389 STUN Binding Request over UDP (detects WebRTC / Psiphon Conduit reachability).
     */
    private suspend fun probeWebRtcConduitStun(directNetwork: Network?): EscapeVectorProbeResult = coroutineScope {
        val results = STUN_ENDPOINTS.map { (ip, port, label) ->
            async(Dispatchers.IO) {
                var sock: DatagramSocket? = null
                try {
                    sock = DatagramSocket()
                    runCatching { directNetwork?.bindSocket(sock) }
                    sock.soTimeout = 1_500

                    val txId = ByteArray(12).also { random.nextBytes(it) }
                    val req = ByteArray(20).apply {
                        this[0] = 0x00; this[1] = 0x01 // Binding Request
                        this[2] = 0x00; this[3] = 0x00 // Length = 0
                        this[4] = 0x21; this[5] = 0x12; this[6] = 0xA4.toByte(); this[7] = 0x42 // Magic Cookie
                        System.arraycopy(txId, 0, this, 8, 12)
                    }
                    val startNs = System.nanoTime()
                    val addr = InetAddress.getByName(ip)
                    sock.send(DatagramPacket(req, req.size, addr, port))

                    val rxBuf = ByteArray(512)
                    val rxPkt = DatagramPacket(rxBuf, rxBuf.size)
                    sock.receive(rxPkt)
                    val rttMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)

                    val valid = rxPkt.length >= 20 &&
                        rxBuf[0] == 0x01.toByte() && rxBuf[1] == 0x01.toByte() && // Binding Success Response
                        rxBuf[4] == 0x21.toByte() && rxBuf[5] == 0x12.toByte() &&
                        rxBuf[6] == 0xA4.toByte() && rxBuf[7] == 0x42.toByte() &&
                        (0 until 12).all { rxBuf[8 + it] == txId[it] }

                    if (valid) Triple(true, rttMs, "$label:$port") else null
                } catch (_: Exception) {
                    null
                } finally {
                    runCatching { sock?.close() }
                }
            }
        }.awaitAll().filterNotNull().minByOrNull { it.second }

        if (results != null) {
            EscapeVectorProbeResult(
                kind = EscapeVectorKind.WEBRTC_CONDUIT,
                isOpen = true,
                latencyMs = results.second,
                detail = "${results.third} (${results.second}ms)",
            )
        } else {
            EscapeVectorProbeResult(
                kind = EscapeVectorKind.WEBRTC_CONDUIT,
                isOpen = false,
                detail = "UDP STUN blocked",
            )
        }
    }

    /**
     * Vector 2: Real RFC 9000 QUIC GREASE Version-Negotiation probe on UDP:443.
     */
    private suspend fun probeQuicUdp443(directNetwork: Network?): EscapeVectorProbeResult = coroutineScope {
        val results = QUIC_ENDPOINTS.map { (ip, port, label) ->
            async(Dispatchers.IO) {
                var sock: DatagramSocket? = null
                try {
                    sock = DatagramSocket()
                    runCatching { directNetwork?.bindSocket(sock) }
                    sock.soTimeout = 1_500

                    // 1200-byte QUIC Long Header with GREASE version 0x0A0A0A0A -> forces immediate Version Negotiation
                    val pkt = ByteArray(1200)
                    random.nextBytes(pkt)
                    pkt[0] = 0xC3.toByte() // Long Header, Fixed Bit=1, Initial
                    pkt[1] = 0x0A; pkt[2] = 0x0A; pkt[3] = 0x0A; pkt[4] = 0x0A // GREASE Version
                    pkt[5] = 0x08 // DCID len = 8
                    pkt[14] = 0x08 // SCID len = 8

                    val startNs = System.nanoTime()
                    sock.send(DatagramPacket(pkt, pkt.size, InetAddress.getByName(ip), port))

                    val rxBuf = ByteArray(1500)
                    val rxPkt = DatagramPacket(rxBuf, rxBuf.size)
                    sock.receive(rxPkt)
                    val rttMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)

                    // Version Negotiation packet: Long Header bit (0x80) set and Version == 0x00000000
                    val validVn = rxPkt.length >= 11 &&
                        ((rxBuf[0].toInt() and 0x80) != 0) &&
                        rxBuf[1] == 0.toByte() && rxBuf[2] == 0.toByte() &&
                        rxBuf[3] == 0.toByte() && rxBuf[4] == 0.toByte()

                    if (validVn) Triple(true, rttMs, "$label:443") else null
                } catch (_: Exception) {
                    null
                } finally {
                    runCatching { sock?.close() }
                }
            }
        }.awaitAll().filterNotNull().minByOrNull { it.second }

        if (results != null) {
            EscapeVectorProbeResult(
                kind = EscapeVectorKind.QUIC_UDP443,
                isOpen = true,
                latencyMs = results.second,
                detail = "${results.third} (${results.second}ms)",
            )
        } else {
            EscapeVectorProbeResult(
                kind = EscapeVectorKind.QUIC_UDP443,
                isOpen = false,
                detail = "UDP:443 QUIC blocked",
            )
        }
    }

    /**
     * Vector 3: Real Global IPv6 TCP+TLS reachability probe.
     */
    private suspend fun probeGlobalIpv6(
        context: Context,
        directNetwork: Network?,
    ): EscapeVectorProbeResult = coroutineScope {
        if (!NetworkUtils.hasGlobalIpv6Connectivity(context)) {
            return@coroutineScope EscapeVectorProbeResult(
                kind = EscapeVectorKind.IPV6_DIRECT,
                isOpen = false,
                detail = "No global IPv6 on SIM/Wi-Fi",
            )
        }
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val best = IPV6_ENDPOINTS.map { (ipv6, sni, label) ->
            async(Dispatchers.IO) {
                var raw: Socket? = null
                var ssl: SSLSocket? = null
                try {
                    raw = directNetwork?.socketFactory?.createSocket() ?: Socket()
                    raw.tcpNoDelay = true
                    val startNs = System.nanoTime()
                    raw.connect(InetSocketAddress(InetAddress.getByName(ipv6), 443), 1_700)
                    ssl = sslFactory.createSocket(raw, sni, 443, true) as SSLSocket
                    ssl.soTimeout = 1_700
                    val params = ssl.sslParameters
                    params.serverNames = listOf(SNIHostName(sni))
                    ssl.sslParameters = params
                    ssl.startHandshake()
                    val rttMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                    Triple(true, rttMs, label)
                } catch (_: Exception) {
                    null
                } finally {
                    runCatching { ssl?.close() }
                    runCatching { raw?.close() }
                }
            }
        }.awaitAll().filterNotNull().minByOrNull { it.second }

        if (best != null) {
            EscapeVectorProbeResult(
                kind = EscapeVectorKind.IPV6_DIRECT,
                isOpen = true,
                latencyMs = best.second,
                detail = "${best.third} (${best.second}ms)",
            )
        } else {
            EscapeVectorProbeResult(
                kind = EscapeVectorKind.IPV6_DIRECT,
                isOpen = false,
                detail = "IPv6 present, external TLS blocked",
            )
        }
    }

    private data class MultiCdnOutcome(
        val vector: EscapeVectorProbeResult,
        val provider: FrontingCdnProvider?,
        val ip: String,
        val sni: String,
    )

    /**
     * Vector 4: Concurrent Multi-CDN edge probe (Fastly, CloudFront, Azure, Cloudflare, Akamai)
     * with Stealth ClientHello fragmentation.
     */
    private suspend fun probeMultiCdnWhitelist(directNetwork: Network?): MultiCdnOutcome = coroutineScope {
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val activeSockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
        val hits = MULTI_CDN_TARGETS.map { target ->
            async(Dispatchers.IO) {
                val cfg = FrontingScanConfig(
                    provider = target.provider,
                    cidrs = emptyList(),
                    sniDomain = target.sni,
                    emptySni = false,
                    meekFrontingHost = "",
                    timeoutMs = 1_800,
                    concurrency = 1,
                    maxTargets = 1,
                    directNetwork = directNetwork,
                    useDpiFragmentation = true,
                )
                val hit = FrontingIpScanner.probeFrontingIp(
                    ip = target.ip,
                    cidr = "${target.ip}/32",
                    config = cfg,
                    sslFactory = sslFactory,
                    activeSockets = activeSockets,
                )
                if (hit != null) target to hit.latencyMs else null
            }
        }.awaitAll().filterNotNull().sortedBy { it.second }

        activeSockets.forEach { runCatching { it.close() } }
        val winner = hits.firstOrNull()
        if (winner != null) {
            val openLabels = hits.map { it.first.provider.label }.distinct().joinToString(", ")
            MultiCdnOutcome(
                vector = EscapeVectorProbeResult(
                    kind = EscapeVectorKind.MULTI_CDN,
                    isOpen = true,
                    latencyMs = winner.second,
                    detail = "$openLabels (${winner.second}ms)",
                ),
                provider = winner.first.provider,
                ip = winner.first.ip,
                sni = winner.first.sni,
            )
        } else {
            MultiCdnOutcome(
                vector = EscapeVectorProbeResult(
                    kind = EscapeVectorKind.MULTI_CDN,
                    isOpen = false,
                    detail = "All 5 CDNs blocked on :443",
                ),
                provider = null,
                ip = "",
                sni = "",
            )
        }
    }

    /**
     * Vector 5: Non-443 Alternative TCP Ports probe (`8443`, `2053`, `2083`, `2096`, `80`).
     */
    private suspend fun probeAltTcpPorts(directNetwork: Network?): EscapeVectorProbeResult = coroutineScope {
        val openPorts = ALT_PORT_TARGETS.map { (ip, port, label) ->
            async(Dispatchers.IO) {
                var sock: Socket? = null
                try {
                    sock = directNetwork?.socketFactory?.createSocket() ?: Socket()
                    sock.tcpNoDelay = true
                    val startNs = System.nanoTime()
                    sock.connect(InetSocketAddress(InetAddress.getByName(ip), port), 1_500)
                    val rttMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                    label to rttMs
                } catch (_: Exception) {
                    null
                } finally {
                    runCatching { sock?.close() }
                }
            }
        }.awaitAll().filterNotNull().sortedBy { it.second }

        if (openPorts.isNotEmpty()) {
            EscapeVectorProbeResult(
                kind = EscapeVectorKind.ALT_PORTS,
                isOpen = true,
                latencyMs = openPorts.first().second,
                detail = "Open: ${openPorts.joinToString(", ") { ":${it.first}" }}",
            )
        } else {
            EscapeVectorProbeResult(
                kind = EscapeVectorKind.ALT_PORTS,
                isOpen = false,
                detail = "8443/2053/2083/2096/80 blocked",
            )
        }
    }

    /**
     * Vector 6: True Non-Cached Recursive DNS Outbound Escape Probe (for `dnstt` / `Slipstream`).
     *
     * Auto-discovers active system/ISP DNS servers + Iranian ISP & Anti-Sanction resolvers, then
     * sends:
     *  - `TXT` reflection query to `o-o.myaddr.l.google.com` (CANNOT be cached/faked without real external recursion)
     *  - Unique uncacheable random nonce `px<8hex>.cloudflare.com` (`A`, `RD=1`) checking for real
     *    external `NXDOMAIN (RCODE=3)` with Authority SOA record (rejecting `10.10.34.x` hijacks!).
     */
    private suspend fun probeTrueNonCachedRecursiveDns(
        context: Context,
        extraDnsResolvers: List<String>,
        directNetwork: Network?,
    ): Pair<EscapeVectorProbeResult, List<OpenRecursiveDnsResult>> = coroutineScope {
        val resolverList = LinkedHashMap<String, String>()
        extraDnsResolvers.forEachIndexed { idx, ip ->
            val trimmed = ip.trim()
            if (DnsHunterEngine.isValidIpv4Literal(trimmed)) {
                resolverList.putIfAbsent(trimmed, "Custom DNS #${idx + 1}")
            }
        }
        // 1. Device's live ISP/Wi-Fi DNS servers FIRST (most likely to stay open during national intranet!)
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = directNetwork ?: cm?.activeNetwork
            val lp = if (net != null) cm?.getLinkProperties(net) else null
            lp?.dnsServers?.forEachIndexed { idx, addr ->
                if (addr is Inet4Address) {
                    val ip = addr.hostAddress.orEmpty().trim()
                    if (ip.isNotEmpty()) {
                        resolverList[ip] = "Active ISP DNS #${idx + 1}"
                    }
                }
            }
        }
        // 2. Iranian ISP, Anti-Sanction & global DNS resolvers
        for ((ip, name) in IRAN_AND_PUBLIC_RESOLVERS) {
            resolverList.putIfAbsent(ip, name)
        }

        val hits = resolverList.entries.map { (ip, label) ->
            async(Dispatchers.IO) {
                testSingleRecursiveDnsEscape(ip, label, directNetwork)
            }
        }.awaitAll()
            .filterNotNull()
            .sortedWith(
                compareByDescending<OpenRecursiveDnsResult> { it.supportsTxtReflection }
                    .thenBy { it.latencyMs },
            )

        val vector = if (hits.isNotEmpty()) {
            EscapeVectorProbeResult(
                kind = EscapeVectorKind.DNS_TUNNEL_RECURSIVE,
                isOpen = true,
                latencyMs = hits.first().latencyMs,
                detail = "${hits.size} resolver(s) reach outside (${hits.first().ip} • ${hits.first().latencyMs}ms)",
            )
        } else {
            EscapeVectorProbeResult(
                kind = EscapeVectorKind.DNS_TUNNEL_RECURSIVE,
                isOpen = false,
                detail = "No uncached external DNS recursion",
            )
        }
        vector to hits
    }

    private fun testSingleRecursiveDnsEscape(
        resolverIp: String,
        providerName: String,
        directNetwork: Network?,
    ): OpenRecursiveDnsResult? {
        // Probe A: Real TXT reflection query to Google's authoritative `o-o.myaddr.l.google.com`
        val txtProbe = sendRawDnsQuery(
            resolverIp = resolverIp,
            qname = "o-o.myaddr.l.google.com",
            qtype = 16, // TXT
            directNetwork = directNetwork,
            timeoutMs = 1_450,
        )
        if (txtProbe != null && txtProbe.rcode == 0 && txtProbe.txtAnswer.isNotBlank() &&
            !isPoisonedCensorText(txtProbe.txtAnswer)
        ) {
            return OpenRecursiveDnsResult(
                ip = resolverIp,
                providerName = providerName,
                latencyMs = txtProbe.latencyMs,
                supportsTxtReflection = true,
                proofDetail = "TXT=${txtProbe.txtAnswer.take(28)}",
            )
        }

        // Probe B: Unique uncacheable random nonce subdomain -> genuine external recursion returns
        // RCODE=3 (NXDOMAIN) with Authority section (SOA from cloudflare.com), NOT a forged 10.10.34.x A record!
        val nonceHex = buildString {
            repeat(8) { append("0123456789abcdef"[random.nextInt(16)]) }
        }
        val nonceProbe = sendRawDnsQuery(
            resolverIp = resolverIp,
            qname = "px$nonceHex.cloudflare.com",
            qtype = 1, // A
            directNetwork = directNetwork,
            timeoutMs = 1_450,
        )
        if (nonceProbe != null && nonceProbe.rcode == 3 && nonceProbe.nsCount > 0 && nonceProbe.anCount == 0) {
            return OpenRecursiveDnsResult(
                ip = resolverIp,
                providerName = providerName,
                latencyMs = nonceProbe.latencyMs,
                supportsTxtReflection = false,
                proofDetail = "Uncached NXDOMAIN+SOA",
            )
        }
        return null
    }

    private fun isPoisonedCensorText(txt: String): Boolean {
        val clean = txt.trim()
        return clean.startsWith("10.10.34.") || clean.startsWith("127.") || clean == "0.0.0.0"
    }

    private data class RawDnsReply(
        val rcode: Int,
        val anCount: Int,
        val nsCount: Int,
        val txtAnswer: String,
        val latencyMs: Long,
    )

    private fun sendRawDnsQuery(
        resolverIp: String,
        qname: String,
        qtype: Int,
        directNetwork: Network?,
        timeoutMs: Int,
    ): RawDnsReply? {
        var sock: DatagramSocket? = null
        return try {
            val txId = random.nextInt(0xFFFF)
            val query = buildDnsPacket(txId, qname, qtype)
            sock = DatagramSocket()
            runCatching { directNetwork?.bindSocket(sock) }
            sock.soTimeout = timeoutMs
            val startNs = System.nanoTime()
            sock.send(DatagramPacket(query, query.size, InetAddress.getByName(resolverIp), 53))

            val rxBuf = ByteArray(1500)
            val rxPkt = DatagramPacket(rxBuf, rxBuf.size)
            sock.receive(rxPkt)
            val rttMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            val len = rxPkt.length
            if (len < 12) return null

            val rxId = ((rxBuf[0].toInt() and 0xFF) shl 8) or (rxBuf[1].toInt() and 0xFF)
            if (rxId != txId) return null
            val flags = ((rxBuf[2].toInt() and 0xFF) shl 8) or (rxBuf[3].toInt() and 0xFF)
            if ((flags and 0x8000) == 0) return null // Not a response
            val rcode = flags and 0x000F
            val qdCount = ((rxBuf[4].toInt() and 0xFF) shl 8) or (rxBuf[5].toInt() and 0xFF)
            val anCount = ((rxBuf[6].toInt() and 0xFF) shl 8) or (rxBuf[7].toInt() and 0xFF)
            val nsCount = ((rxBuf[8].toInt() and 0xFF) shl 8) or (rxBuf[9].toInt() and 0xFF)

            var txtOut = ""
            if (qtype == 16 && anCount > 0) {
                txtOut = extractFirstTxtRecord(rxBuf, len, qdCount, anCount)
            }
            RawDnsReply(
                rcode = rcode,
                anCount = anCount,
                nsCount = nsCount,
                txtAnswer = txtOut,
                latencyMs = rttMs,
            )
        } catch (_: Exception) {
            null
        } finally {
            runCatching { sock?.close() }
        }
    }

    private fun buildDnsPacket(txId: Int, domain: String, qtype: Int): ByteArray {
        val out = ByteArrayOutputStream(96)
        out.write((txId shr 8) and 0xFF)
        out.write(txId and 0xFF)
        out.write(0x01); out.write(0x00) // RD=1
        out.write(0x00); out.write(0x01) // QDCOUNT=1
        out.write(0x00); out.write(0x00) // ANCOUNT=0
        out.write(0x00); out.write(0x00) // NSCOUNT=0
        out.write(0x00); out.write(0x01) // ARCOUNT=1 (EDNS0 OPT)

        for (label in domain.trim().trimEnd('.').split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size and 0xFF)
            out.write(bytes)
        }
        out.write(0x00)
        out.write((qtype shr 8) and 0xFF); out.write(qtype and 0xFF)
        out.write(0x00); out.write(0x01) // IN

        // EDNS0 OPT record (UDP payload 1232 bytes)
        out.write(0x00) // Root
        out.write(0x00); out.write(0x29) // OPT (41)
        out.write(0x04); out.write(0xD0) // 1232 bytes
        out.write(0x00); out.write(0x00); out.write(0x00); out.write(0x00) // Ext RCODE + Flags
        out.write(0x00); out.write(0x00) // RDLEN = 0
        return out.toByteArray()
    }

    private fun extractFirstTxtRecord(buf: ByteArray, len: Int, qdCount: Int, anCount: Int): String {
        var pos = 12
        repeat(qdCount) {
            pos = skipDnsName(buf, pos, len)
            if (pos < 0 || pos + 4 > len) return ""
            pos += 4
        }
        repeat(anCount) {
            pos = skipDnsName(buf, pos, len)
            if (pos < 0 || pos + 10 > len) return ""
            val type = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
            val rdLen = ((buf[pos + 8].toInt() and 0xFF) shl 8) or (buf[pos + 9].toInt() and 0xFF)
            pos += 10
            if (pos + rdLen > len) return ""
            if (type == 16 && rdLen >= 2) {
                val txtLen = buf[pos].toInt() and 0xFF
                if (txtLen in 1 until rdLen) {
                    return String(buf, pos + 1, txtLen, Charsets.UTF_8).trim()
                }
            }
            pos += rdLen
        }
        return ""
    }

    private fun skipDnsName(buf: ByteArray, start: Int, len: Int): Int {
        var pos = start
        var steps = 0
        while (pos < len && steps < 64) {
            val b = buf[pos].toInt() and 0xFF
            if (b == 0) return pos + 1
            if ((b and 0xC0) == 0xC0) return if (pos + 2 <= len) pos + 2 else -1
            pos += 1 + b
            steps++
        }
        return -1
    }
}
