package com.example.data

import com.example.model.FrontingCdnProvider
import com.example.model.PhoenixSettings
import com.example.model.ScannedIpResult
import com.example.model.TlsProfilePreset
import com.example.model.TunnelProtocolPreset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class AutoModeStrategy(
    val name: String,
    val settings: PhoenixSettings,
    val scoreMs: Long,
)

/**
 * High-concurrency multi-threaded Auto Mode discovery engine designed for beginners.
 * Silently probes multiple CDN providers, clean Anycast IPs, and direct/protocol paths
 * in parallel using a wide thread pool, then synthesizes a ranked fallback chain of
 * optimal Psiphon tunnel configurations.
 */
object AutoModeOptimizer {

    private const val MAX_CONCURRENT_THREADS = 32
    private const val PER_CDN_CANDIDATES = 10
    private const val PROBE_TIMEOUT_MS = 1_750
    private const val OVERALL_SWEEP_BUDGET_MS = 4_200L

    private data class DirectProbeResult(
        val reachable: Boolean,
        val latencyMs: Long,
    )

    private data class CdnProbeGroup(
        val provider: FrontingCdnProvider,
        val sni: String,
        val emptySni: Boolean,
        val hits: List<ScannedIpResult>,
    ) {
        val bestLatencyMs: Long
            get() = hits.minOfOrNull { it.latencyMs } ?: Long.MAX_VALUE

        val clusterHits: List<ScannedIpResult>
            get() = hits.filter { it.isClusterMatch }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun discoverRankedStrategies(baseSettings: PhoenixSettings): List<AutoModeStrategy> {
        val ioPool = Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_THREADS)
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val semaphore = Semaphore(MAX_CONCURRENT_THREADS)

        // Probe matrix: all 5 CDN fronting pools + Fastly Empty SNI + direct connectivity probe
        val probeMatrix = listOf(
            Triple(FrontingCdnProvider.AKAMAI, FrontingCdnProvider.AKAMAI.defaultSni, false),
            Triple(FrontingCdnProvider.FASTLY, FrontingCdnProvider.FASTLY.defaultSni, false),
            Triple(FrontingCdnProvider.FASTLY, "", true),
            Triple(FrontingCdnProvider.AZURE, FrontingCdnProvider.AZURE.defaultSni, false),
            Triple(FrontingCdnProvider.CLOUDFRONT, FrontingCdnProvider.CLOUDFRONT.defaultSni, false),
            Triple(FrontingCdnProvider.GOOGLE_CDN, FrontingCdnProvider.GOOGLE_CDN.defaultSni, false),
        )

        var directProbe = DirectProbeResult(reachable = false, latencyMs = Long.MAX_VALUE)
        val cdnGroups = mutableListOf<CdnProbeGroup>()

        withTimeoutOrNull(OVERALL_SWEEP_BUDGET_MS) {
            coroutineScope {
                val directDeferred = async(ioPool) {
                    probeDirectNetworkHealth(sslFactory)
                }

                val cdnDeferreds = probeMatrix.map { (provider, sni, emptySni) ->
                    val samples = FrontingIpScanner.sampleIpsPer24(
                        cidrs = provider.priorityCidrs,
                        maxTargets = PER_CDN_CANDIDATES,
                    )
                    val scanConfig = FrontingScanConfig(
                        provider = provider,
                        cidrs = provider.priorityCidrs,
                        sniDomain = sni,
                        emptySni = emptySni,
                        meekFrontingHost = "",
                        maxTargets = PER_CDN_CANDIDATES,
                        timeoutMs = PROBE_TIMEOUT_MS,
                        concurrency = MAX_CONCURRENT_THREADS,
                    )
                    async(ioPool) {
                        val results = coroutineScope {
                            samples.map { (ip, cidr) ->
                                async(ioPool) {
                                    semaphore.withPermit {
                                        coroutineContext.ensureActive()
                                        FrontingIpScanner.probeFrontingIp(
                                            ip = ip,
                                            cidr = cidr,
                                            config = scanConfig,
                                            sslFactory = sslFactory,
                                        )
                                    }
                                }
                            }.awaitAll().filterNotNull()
                        }.sortedWith(
                            compareByDescending<ScannedIpResult> { it.isClusterMatch }
                                .thenBy { it.latencyMs },
                        )
                        CdnProbeGroup(
                            provider = provider,
                            sni = sni,
                            emptySni = emptySni,
                            hits = results,
                        )
                    }
                }

                directProbe = directDeferred.await()
                cdnGroups.addAll(cdnDeferreds.awaitAll().filter { it.hits.isNotEmpty() })
            }
        }

        return buildRankedStrategies(
            baseSettings = baseSettings,
            directProbe = directProbe,
            cdnGroups = cdnGroups,
        )
    }

    private fun buildRankedStrategies(
        baseSettings: PhoenixSettings,
        directProbe: DirectProbeResult,
        cdnGroups: List<CdnProbeGroup>,
    ): List<AutoModeStrategy> {
        val strategies = mutableListOf<AutoModeStrategy>()

        // Rank CDN groups by cluster match quality and lowest latency
        val rankedCdns = cdnGroups.sortedWith(
            compareByDescending<CdnProbeGroup> { it.clusterHits.size >= 2 }
                .thenByDescending { it.clusterHits.isNotEmpty() }
                .thenBy { it.bestLatencyMs },
        )

        // Native Psiphon Auto (multi-protocol OSSH + QUIC + MEEK + INPROXY) with parallel tunnel pool
        val nativeFastStrategy = AutoModeStrategy(
            name = "Smart Native Multi-Protocol",
            scoreMs = if (directProbe.reachable) directProbe.latencyMs else 1_200L,
            settings = baseSettings.copy(
                domainFrontingEnabled = false,
                ipFrontingEnabled = false,
                multiConnectionEnabled = true,
                multiConnectionCount = 3,
                tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                networkLatencyMultiplier = 1.5f,
                disableTimeouts = false,
            ),
        )

        // Build top CDN fronting strategies (using up to 4 fastest discovered clean IPs simultaneously)
        val cdnStrategies = rankedCdns.take(2).mapIndexed { idx, group ->
            val topIps = (if (group.clusterHits.isNotEmpty()) group.clusterHits else group.hits)
                .take(4)
                .map { it.ip }
            val poolCount = topIps.size.coerceIn(2, 4)
            AutoModeStrategy(
                name = "Smart ${group.provider.label}${if (group.emptySni) " (Empty SNI)" else ""} ${topIps.size}x IP",
                scoreMs = group.bestLatencyMs,
                settings = baseSettings.copy(
                    domainFrontingEnabled = true,
                    ipFrontingEnabled = true,
                    multiConnectionEnabled = topIps.size >= 2,
                    multiConnectionCount = poolCount,
                    frontingCdnProvider = group.provider,
                    frontingSniDomain = group.sni,
                    frontingEmptySni = group.emptySni,
                    frontingCleanIp = topIps.joinToString("\n"),
                    tunnelProtocolPreset = TunnelProtocolPreset.FRONTED_MEEK,
                    tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                    networkLatencyMultiplier = if (idx == 0) 1.5f else 2.0f,
                    disableTimeouts = false,
                ),
            )
        }

        // Decide primary order:
        // If a fast direct path exists (< 450ms), prefer Smart Native first (handles OSSH/QUIC/MEEK automatically),
        // then best CDN Fronting; otherwise if network appears restricted/slow, try the best discovered CDN Fronting
        // first, then Smart Native, then Resilient Deep-Bypass Fallback.
        if (directProbe.reachable && directProbe.latencyMs < 450L) {
            strategies.add(nativeFastStrategy)
            strategies.addAll(cdnStrategies)
        } else {
            if (cdnStrategies.isNotEmpty()) {
                strategies.add(cdnStrategies.first())
            }
            strategies.add(nativeFastStrategy)
            if (cdnStrategies.size > 1) {
                strategies.add(cdnStrategies[1])
            }
        }

        // Final resilient censorship-bypass fallback (high latency tolerance + no premature timeouts + all protocols)
        strategies.add(
            AutoModeStrategy(
                name = "Smart Resilient Adaptive",
                scoreMs = 2_500L,
                settings = baseSettings.copy(
                    domainFrontingEnabled = false,
                    ipFrontingEnabled = false,
                    multiConnectionEnabled = false,
                    tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                    tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                    networkLatencyMultiplier = 2.5f,
                    disableTimeouts = true,
                ),
            ),
        )

        return strategies.distinctBy { it.name }.take(3)
    }

    private fun probeDirectNetworkHealth(sslFactory: SSLSocketFactory): DirectProbeResult {
        val probes = listOf(
            "1.1.1.1" to "cloudflare.com",
            "8.8.8.8" to "dns.google",
        )
        var bestMs = Long.MAX_VALUE
        for ((ip, host) in probes) {
            var tcp: Socket? = null
            var ssl: SSLSocket? = null
            try {
                val start = System.currentTimeMillis()
                tcp = Socket()
                tcp.connect(InetSocketAddress(ip, 443), PROBE_TIMEOUT_MS)
                tcp.soTimeout = PROBE_TIMEOUT_MS
                ssl = sslFactory.createSocket(tcp, host, 443, true) as SSLSocket
                ssl.soTimeout = PROBE_TIMEOUT_MS
                val params = ssl.sslParameters
                params.serverNames = listOf(SNIHostName(host))
                ssl.sslParameters = params
                ssl.startHandshake()
                val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                if (elapsed < bestMs) bestMs = elapsed
            } catch (_: Exception) {
                // Ignore blocked/unreachable probe target
            } finally {
                runCatching { ssl?.close() }
                runCatching { tcp?.close() }
            }
        }
        return DirectProbeResult(
            reachable = bestMs != Long.MAX_VALUE,
            latencyMs = bestMs,
        )
    }
}
