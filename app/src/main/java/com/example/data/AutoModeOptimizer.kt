package com.example.data

import android.app.ActivityManager
import android.content.Context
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

data class DeviceCapabilityProfile(
    val cpuCores: Int,
    val totalRamMb: Long,
    val probeThreads: Int,
    val akamaiSampleCount: Int,
    val maxParallelTunnels: Int,
    val maxCleanIpsInPool: Int,
)

/**
 * Ultra-high-concurrency hardware-aware Auto Mode discovery engine.
 * - Scales thread pool (64–128 concurrent threads) and Multi-Connection tunnel pool (4–8 parallel tunnels)
 *   according to the device's CPU cores and RAM.
 * - Always enables BOTH Domain Fronting + IP Fronting and Multi-Connection across the maximum
 *   number of discovered clean IPs supported by the device.
 * - Prioritizes testing the user's exclusive Akamai IP ranges first with massive parallelism so
 *   discovery finishes in ~1.2–1.9 seconds without making the user wait.
 */
object AutoModeOptimizer {

    private const val FALLBACK_PER_CDN_CANDIDATES = 16
    private const val PROBE_TIMEOUT_MS = 1_150
    private const val AKAMAI_SWEEP_BUDGET_MS = 1_950L
    private const val FALLBACK_SWEEP_BUDGET_MS = 2_400L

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

    fun detectDeviceProfile(context: Context): DeviceCapabilityProfile {
        val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val totalRamMb = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            memInfo.totalMem / (1024L * 1024L)
        }.getOrDefault(4_096L).coerceAtLeast(1_024L)

        return when {
            cpuCores >= 8 && totalRamMb >= 5_500L -> DeviceCapabilityProfile(
                cpuCores = cpuCores,
                totalRamMb = totalRamMb,
                probeThreads = 128,
                akamaiSampleCount = 128,
                maxParallelTunnels = 8,
                maxCleanIpsInPool = 16,
            )
            cpuCores >= 6 || totalRamMb >= 3_500L -> DeviceCapabilityProfile(
                cpuCores = cpuCores,
                totalRamMb = totalRamMb,
                probeThreads = 96,
                akamaiSampleCount = 96,
                maxParallelTunnels = 6,
                maxCleanIpsInPool = 12,
            )
            else -> DeviceCapabilityProfile(
                cpuCores = cpuCores,
                totalRamMb = totalRamMb,
                probeThreads = 64,
                akamaiSampleCount = 64,
                maxParallelTunnels = 4,
                maxCleanIpsInPool = 8,
            )
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun discoverRankedStrategies(
        context: Context,
        baseSettings: PhoenixSettings,
    ): List<AutoModeStrategy> {
        val profile = detectDeviceProfile(context)
        val ioPool = Dispatchers.IO.limitedParallelism(profile.probeThreads)
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val semaphore = Semaphore(profile.probeThreads)

        // Phase 1 (Top Priority): Massive parallel burst exclusively across user's Akamai IP ranges
        val akamaiCidrsShuffled = (AkamaiIpRanges.PRIORITY_CIDRS + AkamaiIpRanges.ALL_CIDRS.shuffled())
            .distinct()
        val akamaiSamples = FrontingIpScanner.sampleIpsPer24(
            cidrs = akamaiCidrsShuffled,
            maxTargets = profile.akamaiSampleCount,
        )
        val akamaiConfig = FrontingScanConfig(
            provider = FrontingCdnProvider.AKAMAI,
            cidrs = akamaiCidrsShuffled,
            sniDomain = FrontingCdnProvider.AKAMAI.defaultSni,
            emptySni = false,
            meekFrontingHost = "",
            maxTargets = profile.akamaiSampleCount,
            timeoutMs = PROBE_TIMEOUT_MS,
            concurrency = profile.probeThreads,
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

        // If Akamai returned clean reachable IPs, prioritize Akamai immediately with BOTH Frontings + Max Multi-Conn!
        if (akamaiHits.isNotEmpty()) {
            return buildAkamaiPriorityStrategies(baseSettings, akamaiHits, profile)
        }

        // Phase 2 (Fallback only if Akamai yielded zero reachable IPs):
        // Massive parallel sweep across remaining CDN providers + direct network health.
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
                        concurrency = profile.probeThreads,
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
            profile = profile,
        )
    }

    private fun buildAkamaiPriorityStrategies(
        baseSettings: PhoenixSettings,
        akamaiHits: List<ScannedIpResult>,
        profile: DeviceCapabilityProfile,
    ): List<AutoModeStrategy> {
        val clusterHits = akamaiHits.filter { it.isClusterMatch }
        val rankedPool = if (clusterHits.isNotEmpty()) clusterHits else akamaiHits

        // Use maximum discovered clean Akamai IPs scaled cleanly to device hardware capacity
        val selectedIps = rankedPool.take(profile.maxCleanIpsInPool).map { it.ip }
        val bestMs = rankedPool.first().latencyMs
        val tunnelPoolCount = selectedIps.size.coerceIn(2, profile.maxParallelTunnels)

        val akamaiPrimary = AutoModeStrategy(
            name = "Akamai Dual-Front ${tunnelPoolCount}x (${selectedIps.size} IPs)",
            scoreMs = bestMs,
            settings = baseSettings.copy(
                domainFrontingEnabled = true,
                ipFrontingEnabled = true,
                multiConnectionEnabled = true,
                multiConnectionCount = tunnelPoolCount,
                frontingCdnProvider = FrontingCdnProvider.AKAMAI,
                frontingSniDomain = FrontingCdnProvider.AKAMAI.defaultSni,
                frontingEmptySni = false,
                frontingCleanIp = selectedIps.joinToString("\n"),
                tunnelProtocolPreset = TunnelProtocolPreset.FRONTED_MEEK,
                tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                networkLatencyMultiplier = 1.5f,
                disableTimeouts = false,
            ),
        )

        val altSni = FrontingCdnProvider.AKAMAI.sniPresets
            .firstOrNull { it != FrontingCdnProvider.AKAMAI.defaultSni }
            ?: "www.microsoft.com"

        val akamaiAltSni = AutoModeStrategy(
            name = "Akamai Alt-SNI ${tunnelPoolCount}x (${selectedIps.size} IPs)",
            scoreMs = bestMs + 150L,
            settings = akamaiPrimary.settings.copy(
                frontingSniDomain = altSni,
                networkLatencyMultiplier = 2.0f,
            ),
        )

        val nativeBackup = AutoModeStrategy(
            name = "Smart Adaptive Multi-Conn ${profile.maxParallelTunnels.coerceAtMost(4)}x",
            scoreMs = 2_200L,
            settings = baseSettings.copy(
                domainFrontingEnabled = false,
                ipFrontingEnabled = false,
                multiConnectionEnabled = true,
                multiConnectionCount = profile.maxParallelTunnels.coerceAtMost(4),
                tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                networkLatencyMultiplier = 2.2f,
                disableTimeouts = true,
            ),
        )

        return listOf(akamaiPrimary, akamaiAltSni, nativeBackup)
    }

    private fun buildFallbackStrategies(
        baseSettings: PhoenixSettings,
        directProbe: DirectProbeResult,
        cdnGroups: List<CdnProbeGroup>,
        profile: DeviceCapabilityProfile,
    ): List<AutoModeStrategy> {
        val strategies = mutableListOf<AutoModeStrategy>()

        val rankedCdns = cdnGroups.sortedWith(
            compareByDescending<CdnProbeGroup> { it.clusterHits.size >= 2 }
                .thenByDescending { it.clusterHits.isNotEmpty() }
                .thenBy { it.bestLatencyMs },
        )

        val cdnStrategies = rankedCdns.take(2).mapIndexed { idx, group ->
            val selectedIps = (if (group.clusterHits.isNotEmpty()) group.clusterHits else group.hits)
                .take(profile.maxCleanIpsInPool)
                .map { it.ip }
            val poolCount = selectedIps.size.coerceIn(2, profile.maxParallelTunnels)
            AutoModeStrategy(
                name = "${group.provider.label} Dual-Front ${poolCount}x (${selectedIps.size} IPs)",
                scoreMs = group.bestLatencyMs,
                settings = baseSettings.copy(
                    domainFrontingEnabled = true,
                    ipFrontingEnabled = true,
                    multiConnectionEnabled = true,
                    multiConnectionCount = poolCount,
                    frontingCdnProvider = group.provider,
                    frontingSniDomain = group.sni,
                    frontingEmptySni = group.emptySni,
                    frontingCleanIp = selectedIps.joinToString("\n"),
                    tunnelProtocolPreset = TunnelProtocolPreset.FRONTED_MEEK,
                    tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                    networkLatencyMultiplier = if (idx == 0) 1.5f else 2.0f,
                    disableTimeouts = false,
                ),
            )
        }

        val nativeMultiStrategy = AutoModeStrategy(
            name = "Smart Native Multi-Conn ${profile.maxParallelTunnels.coerceAtMost(4)}x",
            scoreMs = if (directProbe.reachable) directProbe.latencyMs else 1_400L,
            settings = baseSettings.copy(
                domainFrontingEnabled = false,
                ipFrontingEnabled = false,
                multiConnectionEnabled = true,
                multiConnectionCount = profile.maxParallelTunnels.coerceAtMost(4),
                tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                networkLatencyMultiplier = 1.8f,
                disableTimeouts = false,
            ),
        )

        if (cdnStrategies.isNotEmpty()) {
            strategies.add(cdnStrategies.first())
        }
        strategies.add(nativeMultiStrategy)
        if (cdnStrategies.size > 1) {
            strategies.add(cdnStrategies[1])
        }

        strategies.add(
            AutoModeStrategy(
                name = "Smart Resilient Adaptive",
                scoreMs = 2_500L,
                settings = baseSettings.copy(
                    domainFrontingEnabled = false,
                    ipFrontingEnabled = false,
                    multiConnectionEnabled = true,
                    multiConnectionCount = 2,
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
