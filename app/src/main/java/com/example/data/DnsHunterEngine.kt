package com.example.data

import android.net.Network
import com.example.model.FrontingCdnProvider
import com.example.model.ScannedIpResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

enum class DnsResolverCategory {
    IRAN_ISP,
    ANTI_SANCTION,
    GLOBAL,
    CUSTOM,
}

data class DnsResolverTarget(
    val ip: String,
    val name: String,
    val category: DnsResolverCategory,
)

/**
 * Per-SNI probe result returned by a specific DNS resolver.
 */
data class SniDnsHit(
    val sni: String,
    val dnsLatencyMs: Long,
    val resolvedIps: List<String>,
    val isPoisoned: Boolean,
    val verifiedTlsLatencyMs: Long? = null,
    val verifiedEdgeIp: String = "",
    val isMeekReady: Boolean = false,
)

data class DnsHunterResolverResult(
    val ip: String,
    val name: String,
    val category: DnsResolverCategory,
    val latencyMs: Long,
    val totalSnisTested: Int = 0,
    val matchedSniHits: List<SniDnsHit> = emptyList(),
    val resolvedIpv4s: List<String> = emptyList(),
    val resolvedIpv6s: List<String> = emptyList(),
    val isPoisoned: Boolean = false,
    val verifiedAkamaiCount: Int = 0,
    val meekReadyCount: Int = 0,
) {
    val cleanSniHits: List<SniDnsHit>
        get() = matchedSniHits.filter { !it.isPoisoned && it.resolvedIps.isNotEmpty() }

    val cleanSniCount: Int
        get() = cleanSniHits.size

    val bestSni: String
        get() = matchedSniHits
            .filter { !it.isPoisoned && it.resolvedIps.isNotEmpty() }
            .sortedWith(
                compareByDescending<SniDnsHit> { it.isMeekReady }
                    .thenBy { it.verifiedTlsLatencyMs ?: Long.MAX_VALUE }
                    .thenBy { it.dnsLatencyMs },
            )
            .firstOrNull()?.sni.orEmpty()

    val hasAkamaiPath: Boolean
        get() = !isPoisoned && cleanSniCount > 0
}

/**
 * Complete DNS-to-Akamai bridge discovery snapshot used by Auto Mode and Manual Mode:
 * - [winningDnsResolvers]: DNS resolvers that pinged & resolved Akamai SNIs cleanly (fastest/richest first)
 * - [winningSnis]: Akamai SNIs confirmed reachable through those winning DNS servers
 * - [verifiedEdges]: Akamai edge IPs returned by those DNS servers & verified on TLS:443 with matching SNI
 */
data class DnsAkamaiBridgeDiscovery(
    val winningDnsResolvers: List<DnsHunterResolverResult> = emptyList(),
    val winningSnis: List<String> = emptyList(),
    val verifiedEdges: List<ScannedIpResult> = emptyList(),
)

data class DnsHunterProgress(
    val isHunting: Boolean = false,
    val phase: Int = 0, // 0=idle, 1=probing DNS resolvers across Akamai SNIs, 2=verifying (SNI -> Edge IP) on TLS:443
    val testedResolvers: Int = 0,
    val totalResolvers: Int = 0,
    val cleanResolversCount: Int = 0,
    val poisonedResolversCount: Int = 0,
    val testedAkamaiIps: Int = 0,
    val totalAkamaiIps: Int = 0,
    val resolverResults: List<DnsHunterResolverResult> = emptyList(),
    val verifiedAkamaiIps: List<ScannedIpResult> = emptyList(),
    val testedSnis: List<String> = emptyList(),
    val targetDomain: String = "www.apple.com",
    val lastError: String? = null,
)

data class DnsHunterConfig(
    val targetDomains: List<String> = DnsHunterEngine.DEFAULT_AKAMAI_SNI_SUITE,
    val customResolverInput: String = "",
    val includeIpv6: Boolean = true,
    val prioritizeIpv6: Boolean = true,
    val dnsTimeoutMs: Int = 1_400,
    val tlsVerifyTimeoutMs: Int = 1_200,
    val directNetwork: Network? = null,
)

/**
 * SNI-First DNS Hunter & DNS-to-Akamai Bridge Engine.
 *
 * Workflow:
 * 1. Starts from a multi-SNI Akamai probe suite (global Akamai SNIs + BuiltWith Iran Akamai SNIs + user SNIs).
 * 2. Tests Iranian ISP, Anti-Sanction, Global, and Custom DNS resolvers via raw RFC 1035 UDP/TCP-53
 *    against EACH Akamai SNI, measuring exact per-SNI ping (RTT ms) and filtering Iranian sinkhole poisoning.
 * 3. Any DNS server that pings & resolves Akamai SNIs cleanly proves a live route toward Akamai!
 * 4. Verifies every `(SNI -> Resolved IP)` pair returned by those winning DNS resolvers on TLS:443 using
 *    the EXACT matching SNI (preventing SNI/Host mismatches), and exposes both:
 *    - Verified Akamai Edge IPs paired with their winning SNIs, AND
 *    - Winning DNS Resolver IPs so `PhoenixDpiEvasionProxy` + `PhoenixTun2Socks` route Akamai SNI resolution
 *      and tunnel traffic directly through the winning DNS bridge!
 */
object DnsHunterEngine {

    private const val QTYPE_A = 1
    private const val QTYPE_AAAA = 28

    /** Default multi-SNI Akamai suite tested first across every DNS server. */
    val DEFAULT_AKAMAI_SNI_SUITE: List<String> = listOf(
        "www.apple.com",
        "www.adobe.com",
        "a248.e.akamai.net",
        "www.microsoft.com",
        "www.nvidia.com",
        "www.cisco.com",
        "karangmotor.ir",
        "adco.ir",
    )

    val QUICK_AKAMAI_DOMAINS: List<String> = listOf(
        "www.apple.com",
        "www.adobe.com",
        "a248.e.akamai.net",
        "www.microsoft.com",
        "www.nvidia.com",
        "www.cisco.com",
        "www.sony.com",
        "www.ibm.com",
        "www.dell.com",
        "static.akamai.com",
        "karangmotor.ir",
        "adco.ir",
    )

    val DEFAULT_RESOLVERS: List<DnsResolverTarget> = listOf(
        // Iranian ISP & Datacenter Resolvers (often peer directly with local/nearby Akamai edges)
        DnsResolverTarget("217.218.127.127", "TCI / Mokhaberat #1", DnsResolverCategory.IRAN_ISP),
        DnsResolverTarget("217.218.155.155", "TCI / Mokhaberat #2", DnsResolverCategory.IRAN_ISP),
        DnsResolverTarget("217.218.127.104", "TCI / Mokhaberat #3", DnsResolverCategory.IRAN_ISP),
        DnsResolverTarget("85.15.1.14", "Shatel #1", DnsResolverCategory.IRAN_ISP),
        DnsResolverTarget("85.15.1.15", "Shatel #2", DnsResolverCategory.IRAN_ISP),
        DnsResolverTarget("91.99.101.12", "ParsOnline #1", DnsResolverCategory.IRAN_ISP),
        DnsResolverTarget("46.224.1.221", "ParsOnline #2", DnsResolverCategory.IRAN_ISP),
        DnsResolverTarget("194.225.62.80", "Asiatech / IPM", DnsResolverCategory.IRAN_ISP),
        DnsResolverTarget("5.200.200.200", "MCI / Hamrah-e Avval", DnsResolverCategory.IRAN_ISP),
        DnsResolverTarget("2.189.44.44", "Sabanet IR", DnsResolverCategory.IRAN_ISP),
        DnsResolverTarget("185.231.182.126", "Iran DC / Arvan", DnsResolverCategory.IRAN_ISP),
        DnsResolverTarget("193.151.132.1", "Irancell Edge", DnsResolverCategory.IRAN_ISP),
        DnsResolverTarget("195.146.32.2", "HiWeb / IR ISP", DnsResolverCategory.IRAN_ISP),
        DnsResolverTarget("185.8.172.14", "Afranet IR", DnsResolverCategory.IRAN_ISP),
        // Anti-Sanction Domestic Resolvers (often return domestic SNI-proxy / peered edges!)
        DnsResolverTarget("178.22.122.100", "Shecan #1", DnsResolverCategory.ANTI_SANCTION),
        DnsResolverTarget("185.51.200.2", "Shecan #2", DnsResolverCategory.ANTI_SANCTION),
        DnsResolverTarget("10.202.10.202", "403.online #1", DnsResolverCategory.ANTI_SANCTION),
        DnsResolverTarget("10.202.10.102", "403.online #2", DnsResolverCategory.ANTI_SANCTION),
        DnsResolverTarget("185.55.226.26", "Begzar #1", DnsResolverCategory.ANTI_SANCTION),
        DnsResolverTarget("185.55.225.25", "Begzar #2", DnsResolverCategory.ANTI_SANCTION),
        DnsResolverTarget("78.157.42.100", "Electro #1", DnsResolverCategory.ANTI_SANCTION),
        DnsResolverTarget("78.157.42.101", "Electro #2", DnsResolverCategory.ANTI_SANCTION),
        DnsResolverTarget("10.202.10.10", "Radar #1", DnsResolverCategory.ANTI_SANCTION),
        DnsResolverTarget("10.202.10.11", "Radar #2", DnsResolverCategory.ANTI_SANCTION),
        DnsResolverTarget("5.202.100.100", "Shelter #1", DnsResolverCategory.ANTI_SANCTION),
        DnsResolverTarget("5.202.100.101", "Shelter #2", DnsResolverCategory.ANTI_SANCTION),
        DnsResolverTarget("172.29.2.100", "HostIran DNS", DnsResolverCategory.ANTI_SANCTION),
        // Clean Global Public Resolvers
        DnsResolverTarget("1.1.1.1", "Cloudflare #1", DnsResolverCategory.GLOBAL),
        DnsResolverTarget("1.0.0.1", "Cloudflare #2", DnsResolverCategory.GLOBAL),
        DnsResolverTarget("8.8.8.8", "Google #1", DnsResolverCategory.GLOBAL),
        DnsResolverTarget("8.8.4.4", "Google #2", DnsResolverCategory.GLOBAL),
        DnsResolverTarget("9.9.9.9", "Quad9", DnsResolverCategory.GLOBAL),
        DnsResolverTarget("94.140.14.14", "AdGuard #1", DnsResolverCategory.GLOBAL),
        DnsResolverTarget("94.140.15.15", "AdGuard #2", DnsResolverCategory.GLOBAL),
        DnsResolverTarget("208.67.222.222", "OpenDNS", DnsResolverCategory.GLOBAL),
        DnsResolverTarget("4.2.2.4", "Level3", DnsResolverCategory.GLOBAL),
        DnsResolverTarget("76.76.2.0", "ControlD", DnsResolverCategory.GLOBAL),
    )

    private const val DNS_CACHE_TTL_MS = 90_000L

    private data class CachedDnsEntry(
        val addresses: List<InetAddress>,
        val expiresAtMs: Long,
    )

    private val dnsResolutionCache = ConcurrentHashMap<String, CachedDnsEntry>()

    private val runtimeDnsExecutor by lazy {
        val seq = AtomicInteger(0)
        java.util.concurrent.ThreadPoolExecutor(
            8,
            48,
            45L,
            java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue(),
        ) { r ->
            Thread(r, "phoenix-dns-rt-${seq.incrementAndGet()}").apply { isDaemon = true }
        }.apply {
            allowCoreThreadTimeOut(true)
        }
    }

    fun clearResolutionCache() {
        dnsResolutionCache.clear()
    }

    fun parseCustomResolvers(raw: String): List<DnsResolverTarget> {
        if (raw.isBlank()) return emptyList()
        val tokens = raw.split(',', ';', '\n', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val out = LinkedHashMap<String, DnsResolverTarget>()
        for (token in tokens) {
            if (token.contains('/')) {
                val sampled = FrontingIpScanner.sampleIpsPer24(listOf(token), maxTargets = 48)
                sampled.forEach { (ip, _) ->
                    out.putIfAbsent(ip, DnsResolverTarget(ip, "Custom ($token)", DnsResolverCategory.CUSTOM))
                }
            } else {
                val clean = NetworkUtils.normalizeIpLiteral(token)
                if (isValidIpv4Literal(clean)) {
                    out.putIfAbsent(clean, DnsResolverTarget(clean, "Custom DNS", DnsResolverCategory.CUSTOM))
                }
            }
        }
        return out.values.toList()
    }

    fun parseIpv4StringList(raw: String): List<String> = raw
        .split(',', ';', '\n', ' ')
        .map { NetworkUtils.normalizeIpLiteral(it) }
        .filter { isValidIpv4Literal(it) }
        .distinct()

    fun isValidIpv4Literal(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        return parts.all { p ->
            val v = p.toIntOrNull() ?: return false
            v in 0..255
        }
    }

    /**
     * Rejects known Iranian ISP censorship sinkholes (`10.10.34.34-36`), loopback, RFC1918 private,
     * and non-routable IPv6 prefixes when validating external Akamai/CDN A & AAAA records.
     */
    fun isPoisonedOrInvalidExternalIp(ip: String): Boolean {
        val clean = NetworkUtils.normalizeIpLiteral(ip)
        if (clean.isEmpty()) return true
        if (clean.startsWith("10.10.34.")) return true
        if (clean == "0.0.0.0" || clean.startsWith("127.") || clean.startsWith("10.") ||
            clean.startsWith("192.168.") || clean.startsWith("169.254.")
        ) {
            return true
        }
        if (clean.startsWith("172.")) {
            val second = clean.split('.').getOrNull(1)?.toIntOrNull() ?: -1
            if (second in 16..31) return true
        }
        if (clean.contains(':')) {
            val lower = clean.lowercase(Locale.US)
            if (lower == "::" || lower == "::1" || lower.startsWith("fc") || lower.startsWith("fd") || lower.startsWith("fe80")) {
                return true
            }
        }
        return false
    }

    /**
     * Runs the SNI-First DNS Hunter matrix scan:
     * - Phase 1: Tests all DNS resolvers across every target Akamai SNI, measuring per-SNI DNS ping &
     *   discovering which DNS servers actually have a clean path to Akamai SNIs.
     * - Phase 2: Verifies every `(Edge IP, Exact Matching SNI)` pair returned by those DNS resolvers
     *   on live TLS:443 + Akamai HTTP check so we know exact working DNS -> Akamai bridges!
     */
    fun hunt(config: DnsHunterConfig): Flow<DnsHunterProgress> = channelFlow {
        val cleanedTargets = config.targetDomains
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { DEFAULT_AKAMAI_SNI_SUITE }

        val customTargets = parseCustomResolvers(config.customResolverInput)
        val resolvers = (customTargets + DEFAULT_RESOLVERS).distinctBy { it.ip }
        val directIpInputs = cleanedTargets.filter { isValidIpv4Literal(it) || it.contains(':') }
        val querySnis = cleanedTargets
            .filter { !isValidIpv4Literal(it) && !it.contains(':') && it.contains('.') }
            .ifEmpty { DEFAULT_AKAMAI_SNI_SUITE }
            .take(8)
        val primaryDomainLabel = querySnis.first()

        send(
            DnsHunterProgress(
                isHunting = true,
                phase = 1,
                testedResolvers = 0,
                totalResolvers = resolvers.size,
                testedSnis = querySnis,
                targetDomain = primaryDomainLabel,
            ),
        )

        val resolverResultsMap = ConcurrentHashMap<String, DnsHunterResolverResult>()
        // Maps (edgeIp to matchingSni) -> set of DNS resolver IPs that returned it
        val pairToOriginResolvers = ConcurrentHashMap<Pair<String, String>, MutableSet<String>>()
        val testedResolversCounter = AtomicInteger(0)
        val cleanResolversCounter = AtomicInteger(0)
        val poisonedResolversCounter = AtomicInteger(0)

        val executor = Executors.newFixedThreadPool(96) { r ->
            Thread(r, "phoenix-dns-hunter").apply { isDaemon = true }
        }
        val dispatcher = executor.asCoroutineDispatcher()

        try {
            // Phase 1: High-concurrency (96-thread) SNI-First matrix probe across ALL DNS resolvers concurrently
            coroutineScope {
                val queue = ConcurrentLinkedQueue(resolvers)
                val workerCount = resolvers.size.coerceAtMost(48)
                repeat(workerCount) {
                    launch(dispatcher) {
                        while (true) {
                            coroutineContext.ensureActive()
                            val target = queue.poll() ?: break
                            val res = probeResolverAcrossSnisConcurrent(
                                target = target,
                                snis = querySnis,
                                includeIpv6 = config.includeIpv6,
                                timeoutMs = config.dnsTimeoutMs,
                                directNetwork = config.directNetwork,
                                dispatcher = dispatcher,
                            )
                            val done = testedResolversCounter.incrementAndGet()
                            if (res != null) {
                                resolverResultsMap[res.ip] = res
                                if (res.isPoisoned) {
                                    poisonedResolversCounter.incrementAndGet()
                                } else if (res.cleanSniCount > 0) {
                                    cleanResolversCounter.incrementAndGet()
                                    res.cleanSniHits.forEach { hit ->
                                        hit.resolvedIps.forEach { edgeIp ->
                                            pairToOriginResolvers.computeIfAbsent(edgeIp to hit.sni) {
                                                ConcurrentHashMap.newKeySet()
                                            }.add(res.ip)
                                        }
                                    }
                                }
                            }
                            if (done % 2 == 0 || done == resolvers.size) {
                                trySend(
                                    DnsHunterProgress(
                                        isHunting = true,
                                        phase = 1,
                                        testedResolvers = done,
                                        totalResolvers = resolvers.size,
                                        cleanResolversCount = cleanResolversCounter.get(),
                                        poisonedResolversCount = poisonedResolversCounter.get(),
                                        resolverResults = sortResolverResults(resolverResultsMap.values),
                                        testedSnis = querySnis,
                                        targetDomain = primaryDomainLabel,
                                    ),
                                )
                            }
                        }
                    }
                }
            }

            // Build unique (edgeIp, exactMatchingSni) candidates discovered by responding DNS servers
            // + expand /24 cluster neighbors for IPv4 edges so we harvest a rich live Akamai pool!
            val candidatePairs = LinkedHashMap<String, String>()
            for (directIp in directIpInputs) {
                val norm = NetworkUtils.normalizeIpLiteral(directIp)
                if (norm.isNotEmpty() && !isPoisonedOrInvalidExternalIp(norm)) {
                    candidatePairs.putIfAbsent(norm, primaryDomainLabel)
                }
            }
            for ((edgeIp, sni) in pairToOriginResolvers.keys) {
                val norm = NetworkUtils.normalizeIpLiteral(edgeIp)
                if (norm.isNotEmpty() && !isPoisonedOrInvalidExternalIp(norm) && (config.includeIpv6 || !norm.contains(':'))) {
                    candidatePairs.putIfAbsent(norm, sni)
                }
            }
            val directSeedEntries = candidatePairs.entries.map { it.key to it.value }
            if (candidatePairs.size < 48) {
                for ((edgeIp, sni) in directSeedEntries) {
                    if (candidatePairs.size >= 84) break
                    if (!edgeIp.contains(':')) {
                        for (neighbor in expandIpv4SubnetNeighbors(edgeIp, maxNeighbors = 3)) {
                            if (candidatePairs.size >= 84) break
                            candidatePairs.putIfAbsent(neighbor, sni)
                        }
                    }
                }
            }
            val orderedPairs = candidatePairs.entries
                .map { it.key to it.value }
                .let { list ->
                    if (config.includeIpv6 && config.prioritizeIpv6) {
                        list.sortedByDescending { it.first.contains(':') }
                    } else {
                        list
                    }
                }

            val verifiedMap = ConcurrentHashMap<String, ScannedIpResult>()
            val testedEdgesCounter = AtomicInteger(0)

            send(
                DnsHunterProgress(
                    isHunting = true,
                    phase = 2,
                    testedResolvers = resolvers.size,
                    totalResolvers = resolvers.size,
                    cleanResolversCount = cleanResolversCounter.get(),
                    poisonedResolversCount = poisonedResolversCounter.get(),
                    testedAkamaiIps = 0,
                    totalAkamaiIps = orderedPairs.size,
                    resolverResults = sortResolverResults(resolverResultsMap.values),
                    testedSnis = querySnis,
                    targetDomain = primaryDomainLabel,
                ),
            )

            // Phase 2: Verify every (Edge IP, Matching SNI) pair on TLS:443 with DPI ClientHello fragmentation!
            if (orderedPairs.isNotEmpty()) {
                val sslFactory = FrontingIpScanner.createPermissiveSslSocketFactory()
                val edgeQueue = ConcurrentLinkedQueue(orderedPairs)
                coroutineScope {
                    val edgeWorkers = orderedPairs.size.coerceAtMost(96)
                    repeat(edgeWorkers) {
                        launch(dispatcher) {
                            while (true) {
                                coroutineContext.ensureActive()
                                val (edgeIp, matchingSni) = edgeQueue.poll() ?: break
                                val probeConfig = FrontingScanConfig(
                                    provider = FrontingCdnProvider.AKAMAI,
                                    cidrs = emptyList(),
                                    sniDomain = matchingSni,
                                    emptySni = false,
                                    meekFrontingHost = "",
                                    timeoutMs = config.tlsVerifyTimeoutMs.coerceIn(700, 3_500),
                                    directNetwork = config.directNetwork,
                                    includeIpv6 = config.includeIpv6,
                                    prioritizeIpv6 = config.prioritizeIpv6,
                                    useDpiFragmentation = true,
                                )
                                val hit = FrontingIpScanner.probeFrontingIp(
                                    ip = edgeIp,
                                    cidr = "DNS:$matchingSni",
                                    config = probeConfig,
                                    sslFactory = sslFactory,
                                )
                                val done = testedEdgesCounter.incrementAndGet()
                                if (hit != null) {
                                    verifiedMap[hit.ip] = hit
                                    // Credit every DNS resolver whose SNI returned this verified edge IP
                                    val owners = pairToOriginResolvers[edgeIp to matchingSni].orEmpty()
                                    for (resolverIp in owners) {
                                        resolverResultsMap.computeIfPresent(resolverIp) { _, prev ->
                                            val updatedHits = prev.matchedSniHits.map { sh ->
                                                if (sh.sni == matchingSni && edgeIp in sh.resolvedIps) {
                                                    val betterLatency = sh.verifiedTlsLatencyMs == null || hit.latencyMs < sh.verifiedTlsLatencyMs
                                                    if (betterLatency) {
                                                        sh.copy(
                                                            verifiedTlsLatencyMs = hit.latencyMs,
                                                            verifiedEdgeIp = hit.ip,
                                                            isMeekReady = sh.isMeekReady || hit.isClusterMatch,
                                                        )
                                                    } else {
                                                        sh.copy(isMeekReady = sh.isMeekReady || hit.isClusterMatch)
                                                    }
                                                } else {
                                                    sh
                                                }
                                            }
                                            prev.copy(
                                                matchedSniHits = updatedHits,
                                                verifiedAkamaiCount = prev.verifiedAkamaiCount + 1,
                                                meekReadyCount = prev.meekReadyCount + if (hit.isClusterMatch) 1 else 0,
                                            )
                                        }
                                    }
                                }
                                if (done % 2 == 0 || done == orderedPairs.size) {
                                    trySend(
                                        DnsHunterProgress(
                                            isHunting = true,
                                            phase = 2,
                                            testedResolvers = resolvers.size,
                                            totalResolvers = resolvers.size,
                                            cleanResolversCount = cleanResolversCounter.get(),
                                            poisonedResolversCount = poisonedResolversCounter.get(),
                                            testedAkamaiIps = done,
                                            totalAkamaiIps = orderedPairs.size,
                                            resolverResults = sortResolverResults(resolverResultsMap.values),
                                            verifiedAkamaiIps = sortVerifiedEdges(verifiedMap.values, config.prioritizeIpv6),
                                            testedSnis = querySnis,
                                            targetDomain = primaryDomainLabel,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            send(
                DnsHunterProgress(
                    isHunting = false,
                    phase = 0,
                    testedResolvers = resolvers.size,
                    totalResolvers = resolvers.size,
                    cleanResolversCount = cleanResolversCounter.get(),
                    poisonedResolversCount = poisonedResolversCounter.get(),
                    testedAkamaiIps = orderedPairs.size,
                    totalAkamaiIps = orderedPairs.size,
                    resolverResults = sortResolverResults(resolverResultsMap.values),
                    verifiedAkamaiIps = sortVerifiedEdges(verifiedMap.values, config.prioritizeIpv6),
                    testedSnis = querySnis,
                    targetDomain = primaryDomainLabel,
                ),
            )
        } finally {
            runCatching { executor.shutdownNow() }
        }
    }

    /**
     * High-concurrency (64-thread) SNI-First DNS-to-Akamai Bridge Discovery for Auto Mode & Manual Mode:
     * 1. Probes up to 28 ISP, Anti-Sanction, Global, and Custom DNS resolvers across 6 Akamai SNIs concurrently.
     * 2. Identifies WHICH DNS resolvers ping & resolve Akamai SNIs cleanly (ranked fastest first).
     * 3. Harvests resolved Akamai edge IPs (+ /24 subnet neighbors) and verifies up to 72 `(Edge IP, SNI)` pairs
     *    on TLS:443 WITH DPI ClientHello fragmentation!
     */
    suspend fun discoverDnsAkamaiBridge(
        sniDomains: List<String>,
        customResolvers: List<String> = emptyList(),
        includeIpv6: Boolean = true,
        prioritizeIpv6: Boolean = true,
        directNetwork: Network? = null,
        maxBudgetMs: Long = 1_850L,
    ): DnsAkamaiBridgeDiscovery = withContext(Dispatchers.IO) {
        val snis = (
            sniDomains
                .map { it.trim().lowercase(Locale.US) }
                .filter { it.isNotEmpty() && !it.equals("ALL", true) && !it.equals("EMPTY", true) && it.contains('.') } +
                DEFAULT_AKAMAI_SNI_SUITE
            ).distinct().take(6)

        val priorityTargets = buildList {
            customResolvers.filter { isValidIpv4Literal(it) }.forEach { ip ->
                add(DnsResolverTarget(ip, "Selected DNS", DnsResolverCategory.CUSTOM))
            }
            DEFAULT_RESOLVERS.forEach { add(it) }
        }.distinctBy { it.ip }.take(28)

        val resolverMap = ConcurrentHashMap<String, DnsHunterResolverResult>()
        val pairToOwners = ConcurrentHashMap<Pair<String, String>, MutableSet<String>>()
        val verifiedEdges = ConcurrentHashMap<String, ScannedIpResult>()

        val bridgeExecutor = Executors.newFixedThreadPool(64) { r ->
            Thread(r, "phoenix-dns-bridge").apply { isDaemon = true }
        }
        val bridgeDispatcher = bridgeExecutor.asCoroutineDispatcher()

        try {
            withTimeoutOrNull(maxBudgetMs) {
                // Step 1 (~45% budget): Probe ALL 28 resolvers × 6 SNIs concurrently on 64 threads!
                withTimeoutOrNull((maxBudgetMs * 46L / 100L).coerceAtLeast(600L)) {
                    coroutineScope {
                        for (target in priorityTargets) {
                            launch(bridgeDispatcher) {
                                val res = probeResolverAcrossSnisConcurrent(
                                    target = target,
                                    snis = snis,
                                    includeIpv6 = includeIpv6,
                                    timeoutMs = 550,
                                    directNetwork = directNetwork,
                                    dispatcher = bridgeDispatcher,
                                )
                                if (res != null && res.hasAkamaiPath) {
                                    resolverMap[res.ip] = res
                                    res.cleanSniHits.forEach { hit ->
                                        hit.resolvedIps.forEach { edgeIp ->
                                            pairToOwners.computeIfAbsent(edgeIp to hit.sni) {
                                                ConcurrentHashMap.newKeySet()
                                            }.add(res.ip)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Step 2 (~55% budget): Verify up to 72 unique DNS-discovered (Edge IP, Matching SNI) pairs
                // + /24 Akamai neighbors on TLS:443 WITH DPI fragmentation!
                val uniquePairs = LinkedHashMap<String, String>()
                for ((edgeIp, sni) in pairToOwners.keys) {
                    if (includeIpv6 || !edgeIp.contains(':')) {
                        uniquePairs.putIfAbsent(edgeIp, sni)
                    }
                }
                val directSeeds = uniquePairs.entries.map { it.key to it.value }
                if (uniquePairs.size < 40) {
                    for ((edgeIp, sni) in directSeeds) {
                        if (uniquePairs.size >= 72) break
                        if (!edgeIp.contains(':')) {
                            for (neighbor in expandIpv4SubnetNeighbors(edgeIp, maxNeighbors = 3)) {
                                if (uniquePairs.size >= 72) break
                                uniquePairs.putIfAbsent(neighbor, sni)
                            }
                        }
                    }
                }
                val candidates = uniquePairs.entries
                    .map { it.key to it.value }
                    .let { list ->
                        if (includeIpv6 && prioritizeIpv6) list.sortedByDescending { it.first.contains(':') } else list
                    }
                    .take(72)

                if (candidates.isNotEmpty()) {
                    val sslFactory = FrontingIpScanner.createPermissiveSslSocketFactory()
                    val queue = ConcurrentLinkedQueue(candidates)
                    val workerCount = candidates.size.coerceAtMost(64)
                    coroutineScope {
                        repeat(workerCount) {
                            launch(bridgeDispatcher) {
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val (edgeIp, matchingSni) = queue.poll() ?: break
                                    val probeCfg = FrontingScanConfig(
                                        provider = FrontingCdnProvider.AKAMAI,
                                        cidrs = emptyList(),
                                        sniDomain = matchingSni,
                                        emptySni = false,
                                        meekFrontingHost = "",
                                        timeoutMs = 850,
                                        directNetwork = directNetwork,
                                        includeIpv6 = includeIpv6,
                                        prioritizeIpv6 = prioritizeIpv6,
                                        useDpiFragmentation = true,
                                    )
                                    val hit = FrontingIpScanner.probeFrontingIp(
                                        ip = edgeIp,
                                        cidr = "DNS:$matchingSni",
                                        config = probeCfg,
                                        sslFactory = sslFactory,
                                    )
                                    if (hit != null) {
                                        verifiedEdges[hit.ip] = hit
                                        pairToOwners[edgeIp to matchingSni]?.forEach { resolverIp ->
                                            resolverMap.computeIfPresent(resolverIp) { _, prev ->
                                                prev.copy(
                                                    verifiedAkamaiCount = prev.verifiedAkamaiCount + 1,
                                                    meekReadyCount = prev.meekReadyCount + if (hit.isClusterMatch) 1 else 0,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            runCatching { bridgeDispatcher.close() }
            runCatching { bridgeExecutor.shutdownNow() }
        }

        val rankedResolvers = sortResolverResults(resolverMap.values).filter { it.hasAkamaiPath }
        val rankedEdges = sortVerifiedEdges(verifiedEdges.values, prioritizeIpv6)
        val winningSnis = (
            rankedEdges.mapNotNull { it.matchedSni.takeIf { s -> s.isNotBlank() && !s.equals("EMPTY", true) } } +
                rankedResolvers.flatMap { r -> r.cleanSniHits.sortedBy { it.dnsLatencyMs }.map { it.sni } }
            ).distinct()

        DnsAkamaiBridgeDiscovery(
            winningDnsResolvers = rankedResolvers,
            winningSnis = winningSnis,
            verifiedEdges = rankedEdges,
        )
    }

    /**
     * Rapidly harvests candidate Akamai edge IPs (IPv4 + IPv6 + /24 neighbors) by resolving Akamai SNIs
     * directly through the provided DNS resolvers in parallel. Used by [FrontingIpScanner.scan] so
     * manual & auto IP scans actively scan Akamai IPs discovered via DNS!
     */
    suspend fun harvestCandidateIpsFromDnsResolvers(
        resolvers: List<String>,
        snis: List<String> = DEFAULT_AKAMAI_SNI_SUITE,
        includeIpv6: Boolean = true,
        ipv6Only: Boolean = false,
        maxCount: Int = 80,
        directNetwork: Network? = null,
        timeoutMs: Long = 1_100L,
    ): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        val activeResolvers = resolvers
            .map { NetworkUtils.normalizeIpLiteral(it) }
            .filter { isValidIpv4Literal(it) }
            .distinct()
            .ifEmpty { DEFAULT_RESOLVERS.take(12).map { it.ip } }
            .take(16)
        val querySnis = snis
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() && !it.equals("ALL", true) && !it.equals("EMPTY", true) && it.contains('.') }
            .distinct()
            .ifEmpty { DEFAULT_AKAMAI_SNI_SUITE }
            .take(8)

        val discovered = ConcurrentHashMap<String, String>()
        val pool = Executors.newFixedThreadPool(48) { r ->
            Thread(r, "phoenix-dns-harvest").apply { isDaemon = true }
        }
        val disp = pool.asCoroutineDispatcher()
        try {
            withTimeoutOrNull(timeoutMs) {
                coroutineScope {
                    for (resolverIp in activeResolvers) {
                        for (sni in querySnis) {
                            if (!ipv6Only) {
                                launch(disp) {
                                    val (rtt4, ips4) = queryResolverOnce(
                                        resolverIp = resolverIp,
                                        domain = sni,
                                        qtype = QTYPE_A,
                                        timeoutMs = 650,
                                        directNetwork = directNetwork,
                                    )
                                    if (rtt4 > 0L) {
                                        for (ip in ips4) {
                                            if (!isPoisonedOrInvalidExternalIp(ip)) {
                                                discovered.putIfAbsent(ip, "DNS:$sni")
                                            }
                                        }
                                    }
                                }
                            }
                            if (includeIpv6 || ipv6Only) {
                                launch(disp) {
                                    val (rtt6, ips6) = queryResolverOnce(
                                        resolverIp = resolverIp,
                                        domain = sni,
                                        qtype = QTYPE_AAAA,
                                        timeoutMs = 650,
                                        directNetwork = directNetwork,
                                    )
                                    if (rtt6 > 0L) {
                                        for (ip in ips6) {
                                            if (!isPoisonedOrInvalidExternalIp(ip)) {
                                                discovered.putIfAbsent(ip, "DNS6:$sni")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            runCatching { disp.close() }
            runCatching { pool.shutdownNow() }
        }

        val result = LinkedHashMap<String, String>(maxCount)
        for ((ip, label) in discovered.entries) {
            if (result.size >= maxCount) break
            result.putIfAbsent(ip, label)
        }
        // Expand /24 subnet neighbors around clean DNS-discovered IPv4 edges to maximize reachable Akamai edges
        if (!ipv6Only && result.size < maxCount) {
            val seeds = result.entries.filter { !it.key.contains(':') }.map { it.key to it.value }
            for ((ip, label) in seeds) {
                if (result.size >= maxCount) break
                for (neighbor in expandIpv4SubnetNeighbors(ip, maxNeighbors = 4)) {
                    if (result.size >= maxCount) break
                    result.putIfAbsent(neighbor, label)
                }
            }
        }
        result.entries.map { it.key to it.value }
    }

    /**
     * Resolves a hostname concurrently across up to 4 custom DNS resolvers (UDP-53 + TCP-53 fallback)
     * with a 90-second thread-safe TTL cache so 64+ parallel Psiphon dial workers NEVER flood ISP DNS
     * and can rotate across EVERY clean IPv4/IPv6 edge IP returned!
     */
    fun resolveAllHostIpsViaResolvers(
        host: String,
        resolvers: List<String>,
        protectDatagram: ((DatagramSocket) -> Boolean)? = null,
        protectSocket: ((Socket) -> Boolean)? = null,
        preferIpv6: Boolean = false,
        timeoutMs: Int = 1_100,
    ): List<InetAddress> {
        val cleanHost = host.trim().lowercase(Locale.US)
        if (cleanHost.isEmpty()) return emptyList()
        val validResolvers = resolvers
            .map { NetworkUtils.normalizeIpLiteral(it) }
            .filter { isValidIpv4Literal(it) }
            .distinct()
            .take(4)
        if (validResolvers.isEmpty()) return emptyList()

        val cacheKey = "$cleanHost|$preferIpv6|${validResolvers.joinToString(",")}"
        val now = System.currentTimeMillis()
        val cached = dnsResolutionCache[cacheKey]
        if (cached != null && now < cached.expiresAtMs && cached.addresses.isNotEmpty()) {
            return cached.addresses
        }

        val collectedV4 = ConcurrentLinkedQueue<String>()
        val collectedV6 = ConcurrentLinkedQueue<String>()
        val tasks = ArrayList<java.util.concurrent.Future<*>>(validResolvers.size * 2)
        val latch = java.util.concurrent.CountDownLatch(1)

        for (resolverIp in validResolvers) {
            tasks.add(
                runtimeDnsExecutor.submit {
                    val (rtt, ips) = queryResolverOnce(
                        resolverIp = resolverIp,
                        domain = cleanHost,
                        qtype = QTYPE_A,
                        timeoutMs = timeoutMs,
                        protectDatagram = protectDatagram,
                        protectSocket = protectSocket,
                    )
                    if (rtt > 0L) {
                        var addedAny = false
                        for (ip in ips) {
                            if (!isPoisonedOrInvalidExternalIp(ip)) {
                                collectedV4.add(ip)
                                addedAny = true
                            }
                        }
                        if (addedAny && !preferIpv6) latch.countDown()
                    }
                },
            )
            if (preferIpv6) {
                tasks.add(
                    runtimeDnsExecutor.submit {
                        val (rtt, ips) = queryResolverOnce(
                            resolverIp = resolverIp,
                            domain = cleanHost,
                            qtype = QTYPE_AAAA,
                            timeoutMs = timeoutMs,
                            protectDatagram = protectDatagram,
                            protectSocket = protectSocket,
                        )
                        if (rtt > 0L) {
                            var addedAny = false
                            for (ip in ips) {
                                if (!isPoisonedOrInvalidExternalIp(ip)) {
                                    collectedV6.add(ip)
                                    addedAny = true
                                }
                            }
                            if (addedAny) latch.countDown()
                        }
                    },
                )
            }
        }

        // Wait for fastest clean hit (then short 90ms grace to gather sibling resolvers), capped at timeoutMs
        val gotFastHit = runCatching {
            latch.await(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (gotFastHit) {
            runCatching { Thread.sleep(90L) }
        }
        tasks.forEach { it.cancel(false) }

        val orderedIps = if (preferIpv6) {
            (collectedV6.toList() + collectedV4.toList()).distinct()
        } else {
            (collectedV4.toList() + collectedV6.toList()).distinct()
        }
        val addrs = orderedIps.mapNotNull { ip ->
            runCatching { InetAddress.getByName(ip) }.getOrNull()
        }
        if (addrs.isNotEmpty()) {
            dnsResolutionCache[cacheKey] = CachedDnsEntry(
                addresses = addrs,
                expiresAtMs = System.currentTimeMillis() + DNS_CACHE_TTL_MS,
            )
            // Keep cache bounded
            if (dnsResolutionCache.size > 256) {
                val cutoff = System.currentTimeMillis()
                dnsResolutionCache.entries.removeIf { it.value.expiresAtMs < cutoff }
            }
        }
        return addrs
    }

    /**
     * Resolves a hostname directly against a list of custom DNS resolvers (UDP-53 + TCP-53 fallback),
     * protecting sockets via [protectDatagram]/[protectSocket] when running inside `VpnService`.
     * Rejects Iranian DNS sinkholes (`10.10.34.x`).
     */
    fun resolveHostViaResolvers(
        host: String,
        resolvers: List<String>,
        protectDatagram: ((DatagramSocket) -> Boolean)? = null,
        protectSocket: ((Socket) -> Boolean)? = null,
        preferIpv6: Boolean = false,
        timeoutMs: Int = 1_200,
    ): InetAddress? = resolveAllHostIpsViaResolvers(
        host = host,
        resolvers = resolvers,
        protectDatagram = protectDatagram,
        protectSocket = protectSocket,
        preferIpv6 = preferIpv6,
        timeoutMs = timeoutMs,
    ).firstOrNull()

    private fun expandIpv4SubnetNeighbors(ip: String, maxNeighbors: Int): List<String> {
        val parts = ip.split('.')
        if (parts.size != 4) return emptyList()
        val last = parts[3].toIntOrNull() ?: return emptyList()
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
        val offsets = listOf(1, -1, 2, -2, 3, -3, 5, -5)
        val out = ArrayList<String>(maxNeighbors)
        for (d in offsets) {
            if (out.size >= maxNeighbors) break
            val next = last + d
            if (next in 1..254) {
                out.add("$prefix.$next")
            }
        }
        return out
    }

    private suspend fun probeResolverAcrossSnisConcurrent(
        target: DnsResolverTarget,
        snis: List<String>,
        includeIpv6: Boolean,
        timeoutMs: Int,
        directNetwork: Network?,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ): DnsHunterResolverResult? {
        if (snis.isEmpty()) return null
        // Quick liveness probe on first SNI so dead/blocked resolvers fail fast without spawning 8 extra tasks
        val firstSni = snis.first()
        val firstHit = probeSingleSniOnResolver(target.ip, firstSni, includeIpv6, timeoutMs, directNetwork)
        val sniHits = ConcurrentLinkedQueue<SniDnsHit>()
        if (firstHit != null) {
            sniHits.add(firstHit)
        } else if (snis.size >= 2) {
            // Try 2nd SNI once in case only the 1st SNI was dropped by DPI
            val secondHit = probeSingleSniOnResolver(target.ip, snis[1], includeIpv6, timeoutMs, directNetwork)
            if (secondHit == null) return null
            sniHits.add(secondHit)
        } else {
            return null
        }

        val remainingSnis = snis.drop(if (firstHit != null) 1 else 2)
        if (remainingSnis.isNotEmpty()) {
            coroutineScope {
                for (sni in remainingSnis) {
                    launch(dispatcher) {
                        val hit = probeSingleSniOnResolver(target.ip, sni, includeIpv6, timeoutMs, directNetwork)
                        if (hit != null) sniHits.add(hit)
                    }
                }
            }
        }

        val hitsList = sniHits.toList()
        if (hitsList.isEmpty()) return null
        val v4Set = LinkedHashSet<String>()
        val v6Set = LinkedHashSet<String>()
        var minRtt = Long.MAX_VALUE
        for (h in hitsList) {
            if (h.dnsLatencyMs < minRtt) minRtt = h.dnsLatencyMs
            for (ip in h.resolvedIps) {
                if (ip.contains(':')) v6Set.add(ip) else v4Set.add(ip)
            }
        }
        val anyClean = hitsList.any { !it.isPoisoned && it.resolvedIps.isNotEmpty() }
        val allPoisoned = !anyClean && hitsList.any { it.isPoisoned }
        return DnsHunterResolverResult(
            ip = target.ip,
            name = target.name,
            category = target.category,
            latencyMs = if (minRtt == Long.MAX_VALUE) timeoutMs.toLong() else minRtt,
            totalSnisTested = snis.size,
            matchedSniHits = hitsList.sortedBy { it.dnsLatencyMs },
            resolvedIpv4s = v4Set.toList(),
            resolvedIpv6s = v6Set.toList(),
            isPoisoned = allPoisoned,
            verifiedAkamaiCount = 0,
            meekReadyCount = 0,
        )
    }

    private fun probeSingleSniOnResolver(
        resolverIp: String,
        sni: String,
        includeIpv6: Boolean,
        timeoutMs: Int,
        directNetwork: Network?,
    ): SniDnsHit? {
        val (rtt4, ips4) = queryResolverOnce(
            resolverIp = resolverIp,
            domain = sni,
            qtype = QTYPE_A,
            timeoutMs = timeoutMs,
            directNetwork = directNetwork,
        )
        var sniBestRtt = if (rtt4 > 0L) rtt4 else Long.MAX_VALUE
        val cleanForSni = LinkedHashSet<String>()
        var poisonedForSni = false
        if (rtt4 > 0L) {
            for (ip in ips4) {
                if (isPoisonedOrInvalidExternalIp(ip)) {
                    poisonedForSni = true
                } else {
                    cleanForSni.add(ip)
                }
            }
        }
        if (includeIpv6 && rtt4 > 0L) {
            val (rtt6, ips6) = queryResolverOnce(
                resolverIp = resolverIp,
                domain = sni,
                qtype = QTYPE_AAAA,
                timeoutMs = (timeoutMs * 65 / 100).coerceAtLeast(380),
                directNetwork = directNetwork,
            )
            if (rtt6 > 0L) {
                if (rtt6 < sniBestRtt) sniBestRtt = rtt6
                for (ip in ips6) {
                    if (isPoisonedOrInvalidExternalIp(ip)) {
                        poisonedForSni = true
                    } else {
                        cleanForSni.add(ip)
                    }
                }
            }
        }
        return if (sniBestRtt < Long.MAX_VALUE) {
            SniDnsHit(
                sni = sni,
                dnsLatencyMs = sniBestRtt,
                resolvedIps = cleanForSni.toList(),
                isPoisoned = poisonedForSni && cleanForSni.isEmpty(),
            )
        } else {
            null
        }
    }

    private fun probeResolverAcrossSnis(
        target: DnsResolverTarget,
        snis: List<String>,
        includeIpv6: Boolean,
        timeoutMs: Int,
        directNetwork: Network?,
    ): DnsHunterResolverResult? {
        val sniHits = ArrayList<SniDnsHit>(snis.size)
        val v4Set = LinkedHashSet<String>()
        val v6Set = LinkedHashSet<String>()
        var minRtt = Long.MAX_VALUE
        var anyResponse = false
        var consecutiveTimeouts = 0

        for (sni in snis) {
            val (rtt4, ips4) = queryResolverOnce(
                resolverIp = target.ip,
                domain = sni,
                qtype = QTYPE_A,
                timeoutMs = timeoutMs,
                directNetwork = directNetwork,
            )
            var sniBestRtt = if (rtt4 > 0L) rtt4 else Long.MAX_VALUE
            val cleanForSni = LinkedHashSet<String>()
            var poisonedForSni = false

            if (rtt4 > 0L) {
                anyResponse = true
                consecutiveTimeouts = 0
                if (rtt4 < minRtt) minRtt = rtt4
                for (ip in ips4) {
                    if (isPoisonedOrInvalidExternalIp(ip)) {
                        poisonedForSni = true
                    } else {
                        v4Set.add(ip)
                        cleanForSni.add(ip)
                    }
                }
            }

            if (includeIpv6 && (rtt4 > 0L || consecutiveTimeouts == 0)) {
                val (rtt6, ips6) = queryResolverOnce(
                    resolverIp = target.ip,
                    domain = sni,
                    qtype = QTYPE_AAAA,
                    timeoutMs = (timeoutMs * 70 / 100).coerceAtLeast(420),
                    directNetwork = directNetwork,
                )
                if (rtt6 > 0L) {
                    anyResponse = true
                    consecutiveTimeouts = 0
                    if (rtt6 < minRtt) minRtt = rtt6
                    if (rtt6 < sniBestRtt) sniBestRtt = rtt6
                    for (ip in ips6) {
                        if (isPoisonedOrInvalidExternalIp(ip)) {
                            poisonedForSni = true
                        } else {
                            v6Set.add(ip)
                            cleanForSni.add(ip)
                        }
                    }
                }
            }

            if (sniBestRtt < Long.MAX_VALUE) {
                sniHits.add(
                    SniDnsHit(
                        sni = sni,
                        dnsLatencyMs = sniBestRtt,
                        resolvedIps = cleanForSni.toList(),
                        isPoisoned = poisonedForSni && cleanForSni.isEmpty(),
                    ),
                )
            } else {
                consecutiveTimeouts++
                // If first 2 distinct Akamai SNIs completely time out on this resolver, stop wasting budget
                if (!anyResponse && consecutiveTimeouts >= 2) break
            }
        }

        if (!anyResponse) return null
        val anyClean = sniHits.any { !it.isPoisoned && it.resolvedIps.isNotEmpty() }
        val allPoisoned = !anyClean && sniHits.any { it.isPoisoned }
        return DnsHunterResolverResult(
            ip = target.ip,
            name = target.name,
            category = target.category,
            latencyMs = if (minRtt == Long.MAX_VALUE) timeoutMs.toLong() else minRtt,
            totalSnisTested = snis.size,
            matchedSniHits = sniHits.sortedBy { it.dnsLatencyMs },
            resolvedIpv4s = v4Set.toList(),
            resolvedIpv6s = v6Set.toList(),
            isPoisoned = allPoisoned,
            verifiedAkamaiCount = 0,
            meekReadyCount = 0,
        )
    }

    /**
     * Executes a single RFC 1035 DNS query via UDP:53 (with automatic TCP:53 fallback on truncation or UDP block).
     * Returns `(latencyMs, resolvedIps)` where `latencyMs == -1L` indicates timeout/unreachable.
     */
    private fun queryResolverOnce(
        resolverIp: String,
        domain: String,
        qtype: Int,
        timeoutMs: Int,
        directNetwork: Network? = null,
        protectDatagram: ((DatagramSocket) -> Boolean)? = null,
        protectSocket: ((Socket) -> Boolean)? = null,
    ): Pair<Long, List<String>> {
        val txId = Random.nextInt(1, 0xFFFF)
        val query = buildDnsQueryPacket(domain, qtype, txId)
        val startMs = System.currentTimeMillis()
        var udpSocket: DatagramSocket? = null
        try {
            val resolverAddr = InetAddress.getByName(resolverIp)
            udpSocket = DatagramSocket()
            protectDatagram?.invoke(udpSocket)
            directNetwork?.let { net -> runCatching { net.bindSocket(udpSocket) } }
            udpSocket.soTimeout = timeoutMs
            val sendPacket = DatagramPacket(query, query.size, resolverAddr, 53)
            udpSocket.send(sendPacket)

            val recvBuf = ByteArray(1500)
            val recvPacket = DatagramPacket(recvBuf, recvBuf.size)
            udpSocket.receive(recvPacket)
            val rttMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)

            val (rcode, ips, truncated) = parseDnsResponse(recvBuf, recvPacket.length, txId)
            if (truncated) {
                return queryResolverTcp(resolverIp, query, txId, timeoutMs, directNetwork, protectSocket)
            }
            return if (rcode == 0 || ips.isNotEmpty()) {
                rttMs to ips
            } else {
                rttMs to emptyList()
            }
        } catch (_: Exception) {
            return queryResolverTcp(
                resolverIp = resolverIp,
                query = query,
                txId = txId,
                timeoutMs = (timeoutMs * 65 / 100).coerceAtLeast(400),
                directNetwork = directNetwork,
                protectSocket = protectSocket,
            )
        } finally {
            runCatching { udpSocket?.close() }
        }
    }

    private fun queryResolverTcp(
        resolverIp: String,
        query: ByteArray,
        txId: Int,
        timeoutMs: Int,
        directNetwork: Network?,
        protectSocket: ((Socket) -> Boolean)?,
    ): Pair<Long, List<String>> {
        val startMs = System.currentTimeMillis()
        var tcpSocket: Socket? = null
        return try {
            tcpSocket = Socket()
            protectSocket?.invoke(tcpSocket)
            directNetwork?.let { net -> runCatching { net.bindSocket(tcpSocket) } }
            tcpSocket.tcpNoDelay = true
            tcpSocket.connect(InetSocketAddress(InetAddress.getByName(resolverIp), 53), timeoutMs)
            tcpSocket.soTimeout = timeoutMs
            val out = tcpSocket.getOutputStream()
            val framed = ByteArray(2 + query.size)
            framed[0] = ((query.size ushr 8) and 0xFF).toByte()
            framed[1] = (query.size and 0xFF).toByte()
            System.arraycopy(query, 0, framed, 2, query.size)
            out.write(framed)
            out.flush()

            val din = DataInputStream(tcpSocket.getInputStream())
            val respLen = din.readUnsignedShort()
            if (respLen !in 12..4096) return -1L to emptyList()
            val respBuf = ByteArray(respLen)
            din.readFully(respBuf)
            val rttMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            val (_, ips, _) = parseDnsResponse(respBuf, respBuf.size, txId)
            rttMs to ips
        } catch (_: Exception) {
            -1L to emptyList()
        } finally {
            runCatching { tcpSocket?.close() }
        }
    }

    private fun buildDnsQueryPacket(domain: String, qtype: Int, txId: Int): ByteArray {
        val out = ByteArrayOutputStream(64)
        out.write((txId ushr 8) and 0xFF)
        out.write(txId and 0xFF)
        out.write(0x01) // RD = 1
        out.write(0x00)
        out.write(0x00); out.write(0x01) // QDCOUNT = 1
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)

        val labels = domain.trim().trimEnd('.').split('.')
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            if (bytes.isEmpty() || bytes.size > 63) continue
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00)
        out.write((qtype ushr 8) and 0xFF)
        out.write(qtype and 0xFF)
        out.write(0x00); out.write(0x01)
        return out.toByteArray()
    }

    private data class ParsedDnsPacket(
        val rcode: Int,
        val ips: List<String>,
        val truncated: Boolean,
    )

    private fun parseDnsResponse(buf: ByteArray, length: Int, expectedTxId: Int): ParsedDnsPacket {
        if (length < 12) return ParsedDnsPacket(-1, emptyList(), false)
        val respTxId = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
        if (respTxId != expectedTxId) return ParsedDnsPacket(-1, emptyList(), false)

        val flags = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
        val isResponse = (flags and 0x8000) != 0
        if (!isResponse) return ParsedDnsPacket(-1, emptyList(), false)
        val truncated = (flags and 0x0200) != 0
        val rcode = flags and 0x000F

        val qdCount = ((buf[4].toInt() and 0xFF) shl 8) or (buf[5].toInt() and 0xFF)
        val anCount = ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)

        var offset = 12
        for (i in 0 until qdCount) {
            offset = skipDnsName(buf, length, offset)
            if (offset < 0 || offset + 4 > length) return ParsedDnsPacket(rcode, emptyList(), truncated)
            offset += 4
        }

        val ips = ArrayList<String>(anCount.coerceIn(0, 16))
        for (i in 0 until anCount) {
            offset = skipDnsName(buf, length, offset)
            if (offset < 0 || offset + 10 > length) break
            val rrType = ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
            val rdLen = ((buf[offset + 8].toInt() and 0xFF) shl 8) or (buf[offset + 9].toInt() and 0xFF)
            offset += 10
            if (offset + rdLen > length) break

            if (rrType == QTYPE_A && rdLen == 4) {
                val addrBytes = buf.copyOfRange(offset, offset + 4)
                runCatching { Inet4Address.getByAddress(addrBytes).hostAddress }
                    .getOrNull()
                    ?.let { ips.add(it) }
            } else if (rrType == QTYPE_AAAA && rdLen == 16) {
                val addrBytes = buf.copyOfRange(offset, offset + 16)
                runCatching { Inet6Address.getByAddress(addrBytes).hostAddress }
                    .getOrNull()
                    ?.substringBefore('%')
                    ?.let { ips.add(it) }
            }
            offset += rdLen
        }
        return ParsedDnsPacket(rcode, ips.distinct(), truncated)
    }

    private fun skipDnsName(buf: ByteArray, length: Int, startOffset: Int): Int {
        var pos = startOffset
        var safety = 0
        while (pos < length && safety++ < 128) {
            val len = buf[pos].toInt() and 0xFF
            when {
                len == 0 -> return pos + 1
                (len and 0xC0) == 0xC0 -> return if (pos + 2 <= length) pos + 2 else -1
                else -> pos += 1 + len
            }
        }
        return -1
    }

    private fun sortResolverResults(items: Collection<DnsHunterResolverResult>): List<DnsHunterResolverResult> =
        items.sortedWith(
            compareBy<DnsHunterResolverResult> { it.isPoisoned }
                .thenByDescending { it.meekReadyCount }
                .thenByDescending { it.verifiedAkamaiCount }
                .thenByDescending { it.cleanSniCount }
                .thenBy { it.latencyMs },
        )

    private fun sortVerifiedEdges(items: Collection<ScannedIpResult>, prioritizeIpv6: Boolean): List<ScannedIpResult> =
        items.sortedWith(
            compareBy<ScannedIpResult> { if (prioritizeIpv6) (if (it.ip.contains(':')) 0 else 1) else 0 }
                .thenByDescending { it.isClusterMatch }
                .thenBy { it.latencyMs },
        )
}
