package com.example.data

import com.example.model.AkamaiIpRanges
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
 * Prioritizes Akamai clean IPs strictly from the custom Akamai CIDR list first;
 * falls back seamlessly to other CDNs and native adaptive Psiphon protocols if needed.
 */
object AutoModeOptimizer {

    private const val MAX_CONCURRENT_THREADS = 32
    private const val AKAMAI_CANDIDATES = 32
    private const val FALLBACK_PER_CDN_CANDIDATES = 8
    private const val PROBE_TIMEOUT_MS = 1_750
    private const val AKAMAI_SWEEP_BUDGET_MS = 2_800L
    private const val FALLBACK_SWEEP_BUDGET_MS = 3_200L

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

        // Phase 1 (Top Priority): High-concurrency sweep exclusively across user's Akamai IP ranges
        val akamaiCidrsShuffled = (AkamaiIpRanges.PRIORITY_CIDRS + AkamaiIpRanges.ALL_CIDRS.shuffled())
            .distinct()
        val akamaiSamples = FrontingIpScanner.sampleIpsPer24(
            cidrs = akamaiCidrsShuffled,
            maxTargets = AKAMAI_CANDIDATES,
        )
        val akamaiConfig = FrontingScanConfig(
            provider = FrontingCdnProvider.AKAMAI,
            cidrs = akamaiCidrsShuffled,
            sniDomain = FrontingCdnProvider.AKAMAI.defaultSni,
            emptySni = false,
            meekFrontingHost = "",
            maxTargets = AKAMAI_CANDIDATES,
            timeoutMs = PROBE_TIMEOUT_MS,
            concurrency = MAX_CONCURRENT_THREADS,
        )

        val akamaiHits = mutableListOf<ScannedIpResult>()
        withTimeoutOrNull(AKAMAI_SWEEP_BUDGET_MS) {
            coroutineScope {
                val results = akamaiSamples.map { (ip, cidr) ->
                    async(ioPool) {
                        semaphore.withPermit {
                            coroutineContext.ensureActive()
                            FrontingIpScanner.probeFrontingIp(
                                ip = ip,
                                cidr = cidr,
                                config = akamaiConfig,
                                sslFactory = sslFactory,
                            )
                        }
                    }
                }.awaitAll().filterNotNull()
                akamaiHits.addAll(
                    results.sortedWith(
                        compareByDescending<ScannedIpResult> { it.isClusterMatch }
                            .thenBy { it.latencyMs },
                    ),
                )
            }
        }

        // If Akamai returned clean reachable IPs, prioritize Akamai immediately as Strategy #1!
        if (akamaiHits.isNotEmpty()) {
            return buildAkamaiPriorityStrategies(baseSettings, akamaiHits)
        }

        // Phase 2 (Fallback only if Akamai yielded zero reachable IPs):
        // Probe remaining CDN providers + direct network health in parallel.
        val fallbackMatrix = listOf(
            Triple(FrontingCdnProvider.FASTLY, FrontingCdnProvider.FASTLY.defaultSni, false),
            Triple(FrontingCdnProvider.FASTLY, "", true),
            Triple(FrontingCdnProvider.AZURE, FrontingCdnProvider.AZURE.defaultSni, false),
            Triple(FrontingCdnProvider.CLOUDFRONT, FrontingCdnProvider.CLOUDFRONT.defaultSni, false),
            Triple(FrontingCdnProvider.GOOGLE_CDN, FrontingCdnProvider.GOOGLE_CDN.defaultSni, false),
        )

        var directProbe = DirectProbeResult(reachable = false, latencyMs = Long.MAX_VALUE)
        val cdnGroups = mutableListOf<CdnProbeGroup>()

        withTimeoutOrNull(FALLBACK_SWEEP_BUDGET_MS) {
            coroutineScope {
                val directDeferred = async(ioPool) {
                    probeDirectNetworkHealth(sslFactory)
                }

                val cdnDeferreds = fallbackMatrix.map { (provider, sni, emptySni) ->
                    val samples = FrontingIpScanner.sampleIpsPer24(
                        cidrs = provider.priorityCidrs,
                        maxTargets = FALLBACK_PER_CDN_CANDIDATES,
                    )
                    val scanConfig = FrontingScanConfig(
                        provider = provider,
                        cidrs = provider.priorityCidrs,
                        sniDomain = sni,
                        emptySni = emptySni,
                        meekFrontingHost = "",
                        maxTargets = FALLBACK_PER_CDN_CANDIDATES,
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

        return buildFallbackStrategies(
            baseSettings = baseSettings,
            directProbe = directProbe,
            cdnGroups = cdnGroups,
        )
    }

    private fun buildAkamaiPriorityStrategies(
        baseSettings: PhoenixSettings,
        akamaiHits: List<ScannedIpResult>,
    ): List<AutoModeStrategy> {
        val clusterHits = akamaiHits.filter { it.isClusterMatch }
        val rankedPool = if (clusterHits.isNotEmpty()) clusterHits else akamaiHits
        val topIps = rankedPool.take(4).map { it.ip }
        val bestMs = rankedPool.first().latencyMs
        val poolCount = topIps.size.coerceIn(2, 4)

        val akamaiPrimary = AutoModeStrategy(
            name = "Akamai Priority ${topIps.size}x IP",
            scoreMs = bestMs,
            settings = baseSettings.copy(
                domainFrontingEnabled = true,
                ipFrontingEnabled = true,
                multiConnectionEnabled = topIps.size >= 2,
                multiConnectionCount = poolCount,
                frontingCdnProvider = FrontingCdnProvider.AKAMAI,
                frontingSniDomain = FrontingCdnProvider.AKAMAI.defaultSni,
                frontingEmptySni = false,
                frontingCleanIp = topIps.joinToString("\n"),
                tunnelProtocolPreset = TunnelProtocolPreset.FRONTED_MEEK,
                tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                networkLatencyMultiplier = 1.5f,
                disableTimeouts = false,
            ),
        )

        val nativeBackup = AutoModeStrategy(
            name = "Smart Native Multi-Protocol",
            scoreMs = bestMs + 300L,
            settings = baseSettings.copy(
                domainFrontingEnabled = false,
                ipFrontingEnabled = false,
                multiConnectionEnabled = true,
                multiConnectionCount = 3,
                tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                networkLatencyMultiplier = 1.8f,
                disableTimeouts = false,
            ),
        )

        val resilientBackup = AutoModeStrategy(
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
        )

        return listOf(akamaiPrimary, nativeBackup, resilientBackup)
    }

    private fun buildFallbackStrategies(
        baseSettings: PhoenixSettings,
        directProbe: DirectProbeResult,
        cdnGroups: List<CdnProbeGroup>,
    ): List<AutoModeStrategy> {
        val strategies = mutableListOf<AutoModeStrategy>()

        val rankedCdns = cdnGroups.sortedWith(
            compareByDescending<CdnProbeGroup> { it.clusterHits.size >= 2 }
                .thenByDescending { it.clusterHits.isNotEmpty() }
                .thenBy { it.bestLatencyMs },
        )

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
