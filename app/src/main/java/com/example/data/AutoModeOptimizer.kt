package com.example.data

import android.app.ActivityManager
import android.content.Context
import com.example.model.AkamaiIpRanges
import com.example.model.FrontingCdnProvider
import com.example.model.PhoenixSettings
import com.example.model.ScannedIpResult
import com.example.model.TlsProfilePreset
import com.example.model.TunnelProtocolPreset
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class AutoModeStrategy(
    val name: String,
    val settings: PhoenixSettings,
    val scoreMs: Long,
    val discoveredCleanIps: Int = 0,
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
 * - Spawns 256–512 true concurrent background daemon threads (low OS priority so UI stays 100% fluid)
 *   scaled to device CPU cores and RAM so Akamai IP probing finishes in ~1.2–2.8 seconds.
 * - Streams every discovered clean IP live into a thread-safe queue (never discarding hits on timeout)
 *   and exits early as soon as enough fast clean IPs are collected.
 * - Provides sub-second parallel liveness validation of cached clean IPs so cached reconnect either
 *   connects immediately with verified live IPs or fails fast into a fresh 512-thread Akamai scan.
 * - Always enables BOTH Domain Fronting + IP Fronting and Multi-Connection scaled to the maximum
 *   number of discovered clean IPs supported by the device (up to 6 / 12 / 16 parallel tunnels).
 */
object AutoModeOptimizer {

    private const val FALLBACK_PER_CDN_CANDIDATES = 32
    private const val PROBE_TIMEOUT_MS = 1_650
    private const val AKAMAI_SWEEP_BUDGET_MS = 2_900L
    private const val AKAMAI_EARLY_EXIT_MIN_MS = 1_150L
    private const val FALLBACK_SWEEP_BUDGET_MS = 2_500L
    private const val CACHE_VERIFY_TIMEOUT_MS = 1_050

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
                probeThreads = 512,
                akamaiSampleCount = 512,
                maxParallelTunnels = 16,
                maxCleanIpsInPool = 32,
            )
            cpuCores >= 6 || totalRamMb >= 3_500L -> DeviceCapabilityProfile(
                cpuCores = cpuCores,
                totalRamMb = totalRamMb,
                probeThreads = 384,
                akamaiSampleCount = 384,
                maxParallelTunnels = 12,
                maxCleanIpsInPool = 24,
            )
            else -> DeviceCapabilityProfile(
                cpuCores = cpuCores,
                totalRamMb = totalRamMb,
                probeThreads = 256,
                akamaiSampleCount = 256,
                maxParallelTunnels = 6,
                maxCleanIpsInPool = 16,
            )
        }
    }

    /**
     * Verifies all cached clean IPs simultaneously in parallel (~300–1050ms total) and returns
     * the live responsive ones sorted by current lowest latency.
     */
    suspend fun probeCachedIpsFast(
        ips: List<String>,
        provider: FrontingCdnProvider,
        sniDomain: String,
        emptySni: Boolean,
    ): List<ScannedIpResult> {
        val distinctIps = ips.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (distinctIps.isEmpty()) return emptyList()

        val workerCount = distinctIps.size.coerceIn(1, 64)
        val executor = Executors.newFixedThreadPool(workerCount) { runnable ->
            Thread(runnable, "phoenix-cache-probe").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY + 1
            }
        }
        val dispatcher = executor.asCoroutineDispatcher()
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val config = FrontingScanConfig(
            provider = provider,
            cidrs = emptyList(),
            sniDomain = sniDomain.ifBlank { provider.defaultSni },
            emptySni = emptySni,
            meekFrontingHost = "",
            maxTargets = distinctIps.size,
            timeoutMs = CACHE_VERIFY_TIMEOUT_MS,
            concurrency = workerCount,
        )
        val liveHits = ConcurrentLinkedQueue<ScannedIpResult>()

        try {
            withTimeoutOrNull(CACHE_VERIFY_TIMEOUT_MS + 250L) {
                coroutineScope {
                    distinctIps.forEach { ip ->
                        launch(dispatcher) {
                            coroutineContext.ensureActive()
                            val hit = FrontingIpScanner.probeFrontingIp(
                                ip = ip,
                                cidr = "cached",
                                config = config,
                                sslFactory = sslFactory,
                            )
                            if (hit != null) {
                                liveHits.add(hit)
                            }
                        }
                    }
                }
            }
        } finally {
            runCatching { dispatcher.close() }
            runCatching { executor.shutdownNow() }
        }

        return liveHits
            .distinctBy { it.ip }
            .sortedWith(
                compareByDescending<ScannedIpResult> { it.isClusterMatch }
                    .thenBy { it.latencyMs },
            )
    }

    suspend fun discoverRankedStrategies(
        context: Context,
        baseSettings: PhoenixSettings,
        onScanProgress: ((scanned: Int, total: Int, cleanFound: Int, threads: Int) -> Unit)? = null,
    ): List<AutoModeStrategy> {
        val profile = detectDeviceProfile(context)
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory

        val executor = Executors.newFixedThreadPool(profile.probeThreads) { runnable ->
            Thread(runnable, "phoenix-auto-probe").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY + 1
            }
        }
        val probeDispatcher = executor.asCoroutineDispatcher()

        try {
            // Phase 1 (Exclusive Top Priority): Massive 256–512 thread parallel burst across user's 266 Akamai IP ranges
            val akamaiCidrsShuffled = (AkamaiIpRanges.PRIORITY_CIDRS + AkamaiIpRanges.ALL_CIDRS.shuffled())
                .distinct()
            val akamaiSamples = FrontingIpScanner.sampleIpsPer24(
                cidrs = akamaiCidrsShuffled,
                maxTargets = profile.akamaiSampleCount,
            )
            val totalTargets = akamaiSamples.size
            val akamaiConfig = FrontingScanConfig(
                provider = FrontingCdnProvider.AKAMAI,
                cidrs = akamaiCidrsShuffled,
                sniDomain = FrontingCdnProvider.AKAMAI.defaultSni,
                emptySni = false,
                meekFrontingHost = "",
                maxTargets = totalTargets,
                timeoutMs = PROBE_TIMEOUT_MS,
                concurrency = profile.probeThreads,
            )

            onScanProgress?.invoke(0, totalTargets, 0, profile.probeThreads)

            val liveAkamaiHits = ConcurrentLinkedQueue<ScannedIpResult>()
            val completedAkamaiProbes = AtomicInteger(0)
            val sweepStartMs = System.currentTimeMillis()
            val earlyExitTarget = (profile.maxCleanIpsInPool * 2).coerceAtLeast(24)

            withTimeoutOrNull(AKAMAI_SWEEP_BUDGET_MS) {
                coroutineScope {
                    val workerJobs = akamaiSamples.map { (ip, cidr) ->
                        launch(probeDispatcher) {
                            coroutineContext.ensureActive()
                            val hit = FrontingIpScanner.probeFrontingIp(
                                ip = ip,
                                cidr = cidr,
                                config = akamaiConfig,
                                sslFactory = sslFactory,
                            )
                            if (hit != null) {
                                liveAkamaiHits.add(hit)
                            }
                            completedAkamaiProbes.incrementAndGet()
                        }
                    }

                    // Live progress reporter + fast early-exit watcher (100ms cadence, zero UI stutter)
                    val watcher = launch {
                        while (completedAkamaiProbes.get() < totalTargets) {
                            delay(100L)
                            val done = completedAkamaiProbes.get()
                            val found = liveAkamaiHits.size
                            onScanProgress?.invoke(done, totalTargets, found, profile.probeThreads)

                            val elapsed = System.currentTimeMillis() - sweepStartMs
                            if (elapsed >= AKAMAI_EARLY_EXIT_MIN_MS && found >= earlyExitTarget) {
                                workerJobs.forEach { it.cancel() }
                                break
                            }
                        }
                    }
                    workerJobs.forEach { it.join() }
                    watcher.cancel()
                }
            }

            onScanProgress?.invoke(
                completedAkamaiProbes.get().coerceAtMost(totalTargets),
                totalTargets,
                liveAkamaiHits.size,
                profile.probeThreads,
            )

            val akamaiHits = liveAkamaiHits
                .distinctBy { it.ip }
                .sortedWith(
                    compareByDescending<ScannedIpResult> { it.isClusterMatch }
                        .thenBy { it.latencyMs },
                )

            if (akamaiHits.isNotEmpty()) {
                return buildAkamaiPriorityStrategies(baseSettings, akamaiHits, profile)
            }

            // Phase 2 (Fallback only if Akamai yielded zero reachable IPs):
            val fallbackMatrix = listOf(
                Triple(FrontingCdnProvider.FASTLY, FrontingCdnProvider.FASTLY.defaultSni, false),
                Triple(FrontingCdnProvider.FASTLY, "", true),
                Triple(FrontingCdnProvider.AZURE, FrontingCdnProvider.AZURE.defaultSni, false),
                Triple(FrontingCdnProvider.CLOUDFRONT, FrontingCdnProvider.CLOUDFRONT.defaultSni, false),
                Triple(FrontingCdnProvider.GOOGLE_CDN, FrontingCdnProvider.GOOGLE_CDN.defaultSni, false),
            )

            val directResultRef = AtomicReference(DirectProbeResult(reachable = false, latencyMs = Long.MAX_VALUE))
            val groupHitQueues = ConcurrentHashMap<Int, ConcurrentLinkedQueue<ScannedIpResult>>()
            fallbackMatrix.indices.forEach { idx ->
                groupHitQueues[idx] = ConcurrentLinkedQueue()
            }

            withTimeoutOrNull(FALLBACK_SWEEP_BUDGET_MS) {
                coroutineScope {
                    launch(probeDispatcher) {
                        directResultRef.set(probeDirectNetworkHealth(sslFactory))
                    }

                    fallbackMatrix.forEachIndexed { idx, (provider, sni, emptySni) ->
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
                        val queue = groupHitQueues.getValue(idx)
                        samples.forEach { (ip, cidr) ->
                            launch(probeDispatcher) {
                                coroutineContext.ensureActive()
                                val hit = FrontingIpScanner.probeFrontingIp(
                                    ip = ip,
                                    cidr = cidr,
                                    config = scanConfig,
                                    sslFactory = sslFactory,
                                )
                                if (hit != null) {
                                    queue.add(hit)
                                }
                            }
                        }
                    }
                }
            }

            val cdnGroups = fallbackMatrix.mapIndexedNotNull { idx, (provider, sni, emptySni) ->
                val hits = groupHitQueues[idx]
                    ?.distinctBy { it.ip }
                    ?.sortedWith(
                        compareByDescending<ScannedIpResult> { it.isClusterMatch }
                            .thenBy { it.latencyMs },
                    )
                    .orEmpty()
                if (hits.isEmpty()) null
                else CdnProbeGroup(
                    provider = provider,
                    sni = sni,
                    emptySni = emptySni,
                    hits = hits,
                )
            }

            return buildFallbackStrategies(
                baseSettings = baseSettings,
                directProbe = directResultRef.get(),
                cdnGroups = cdnGroups,
                profile = profile,
            )
        } finally {
            runCatching { probeDispatcher.close() }
            runCatching { executor.shutdownNow() }
        }
    }

    private fun buildAkamaiPriorityStrategies(
        baseSettings: PhoenixSettings,
        akamaiHits: List<ScannedIpResult>,
        profile: DeviceCapabilityProfile,
    ): List<AutoModeStrategy> {
        val clusterHits = akamaiHits.filter { it.isClusterMatch }
        val rankedPool = if (clusterHits.isNotEmpty()) clusterHits else akamaiHits

        // Use maximum discovered clean Akamai IPs scaled directly to device hardware capacity
        val selectedIps = rankedPool.take(profile.maxCleanIpsInPool).map { it.ip }
        val bestMs = rankedPool.first().latencyMs
        val tunnelPoolCount = selectedIps.size.coerceIn(2, profile.maxParallelTunnels)

        val akamaiPrimary = AutoModeStrategy(
            name = "Akamai Dual-Front ${tunnelPoolCount}x (${selectedIps.size} IPs)",
            scoreMs = bestMs,
            discoveredCleanIps = selectedIps.size,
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

        val altSniPresets = FrontingCdnProvider.AKAMAI.sniPresets
            .filter { it != FrontingCdnProvider.AKAMAI.defaultSni }
        val altSni1 = altSniPresets.getOrNull(0) ?: "www.adobe.com"
        val altSni2 = altSniPresets.getOrNull(1) ?: "www.microsoft.com"

        val akamaiAltSni1 = AutoModeStrategy(
            name = "Akamai Dual-Front ($altSni1) ${tunnelPoolCount}x",
            scoreMs = bestMs + 120L,
            discoveredCleanIps = selectedIps.size,
            settings = akamaiPrimary.settings.copy(
                frontingSniDomain = altSni1,
                networkLatencyMultiplier = 1.8f,
            ),
        )

        val akamaiAltSni2 = AutoModeStrategy(
            name = "Akamai Dual-Front ($altSni2) ${tunnelPoolCount}x",
            scoreMs = bestMs + 220L,
            discoveredCleanIps = selectedIps.size,
            settings = akamaiPrimary.settings.copy(
                frontingSniDomain = altSni2,
                networkLatencyMultiplier = 2.2f,
                disableTimeouts = true,
            ),
        )

        return listOf(akamaiPrimary, akamaiAltSni1, akamaiAltSni2)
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
                discoveredCleanIps = selectedIps.size,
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

        strategies.addAll(cdnStrategies)

        strategies.add(
            AutoModeStrategy(
                name = "Akamai Dual-Front Adaptive ${profile.maxParallelTunnels.coerceAtMost(8)}x",
                scoreMs = if (directProbe.reachable) directProbe.latencyMs else 2_000L,
                discoveredCleanIps = 0,
                settings = baseSettings.copy(
                    domainFrontingEnabled = true,
                    ipFrontingEnabled = true,
                    multiConnectionEnabled = true,
                    multiConnectionCount = profile.maxParallelTunnels.coerceAtMost(8),
                    frontingCdnProvider = FrontingCdnProvider.AKAMAI,
                    frontingSniDomain = FrontingCdnProvider.AKAMAI.defaultSni,
                    frontingEmptySni = false,
                    tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                    tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                    networkLatencyMultiplier = 2.2f,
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
