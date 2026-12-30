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
import java.io.File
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
 * Extreme-concurrency, hardware- and FD-limit-aware Auto Mode discovery engine.
 * - Reads runtime process file-descriptor limits (/proc/self/limits) to safely drive
 *   512–1280 true concurrent low-priority daemon threads without ever hitting EMFILE.
 * - Uses completely isolated thread pools:
 *     * Pool A ("phoenix-cache-verify-*"): sub-second parallel validation of cached clean IPs.
 *     * Pool B ("phoenix-fresh-scout-*"): massive parallel Akamai sweep that can run concurrently
 *       while Pool A attempts cached reconnection so fallback happens in 0 ms!
 * - Filters out high-ping tail IPs and keeps the lowest-latency Akamai band across up to
 *   32 / 48 / 64 clean white IPs, feeding up to 10 / 16 / 24 parallel QUIC+SSH multiplexed tunnels
 *   with NetworkLatencyMultiplier = 1.0 so load spreads across every clean IP with minimum ping.
 */
object AutoModeOptimizer {

    private const val FALLBACK_PER_CDN_CANDIDATES = 64
    private const val PROBE_TIMEOUT_MS = 850
    private const val AKAMAI_SWEEP_BUDGET_MS = 1_350L
    private const val AKAMAI_EARLY_EXIT_MIN_MS = 450L
    private const val FALLBACK_SWEEP_BUDGET_MS = 1_350L
    private const val CACHE_VERIFY_TIMEOUT_MS = 600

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

    /**
     * Reads Android process soft RLIMIT_NOFILE ("Max open files") so we can maximize
     * concurrent socket threads safely without risking Too Many Open Files crashes.
     */
    private fun detectSafeSocketConcurrencyCeiling(): Int {
        val softLimit = runCatching {
            File("/proc/self/limits").useLines { lines ->
                lines.firstOrNull { it.startsWith("Max open files") }
                    ?.removePrefix("Max open files")
                    ?.trim()
                    ?.split(Regex("\\s+"))
                    ?.firstOrNull()
                    ?.toIntOrNull()
            }
        }.getOrNull() ?: 4_096
        // Reserve 384 FDs for ART, Binder, Compose, DataStore, and active Psiphon tunnels
        return (softLimit - 384).coerceIn(512, 2_048)
    }

    fun detectDeviceProfile(context: Context): DeviceCapabilityProfile {
        val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val totalRamMb = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            memInfo.totalMem / (1024L * 1024L)
        }.getOrDefault(4_096L).coerceAtLeast(1_024L)
        val fdCeiling = detectSafeSocketConcurrencyCeiling()

        return when {
            cpuCores >= 8 && totalRamMb >= 5_500L -> {
                val threads = 2_048.coerceAtMost(fdCeiling)
                DeviceCapabilityProfile(
                    cpuCores = cpuCores,
                    totalRamMb = totalRamMb,
                    probeThreads = threads,
                    akamaiSampleCount = threads,
                    maxParallelTunnels = 24,
                    maxCleanIpsInPool = 64,
                )
            }
            cpuCores >= 6 || totalRamMb >= 3_500L -> {
                val threads = 1_536.coerceAtMost(fdCeiling)
                DeviceCapabilityProfile(
                    cpuCores = cpuCores,
                    totalRamMb = totalRamMb,
                    probeThreads = threads,
                    akamaiSampleCount = threads,
                    maxParallelTunnels = 16,
                    maxCleanIpsInPool = 48,
                )
            }
            else -> {
                val threads = 1_024.coerceAtMost(fdCeiling)
                DeviceCapabilityProfile(
                    cpuCores = cpuCores,
                    totalRamMb = totalRamMb,
                    probeThreads = threads,
                    akamaiSampleCount = threads,
                    maxParallelTunnels = 12,
                    maxCleanIpsInPool = 32,
                )
            }
        }
    }

    /**
     * Dedicated Pool A ("phoenix-cache-verify-*"): verifies all cached clean IPs simultaneously
     * in <= 600 ms so cached reconnection runs completely isolated from fresh Akamai scouting.
     */
    suspend fun probeCachedIpsFast(
        ips: List<String>,
        provider: FrontingCdnProvider,
        sniDomain: String,
        emptySni: Boolean,
    ): List<ScannedIpResult> {
        val distinctIps = ips.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (distinctIps.isEmpty()) return emptyList()

        val workerCount = distinctIps.size.coerceIn(1, 256)
        val threadSeq = AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(workerCount) { runnable ->
            Thread(runnable, "phoenix-cache-verify-${threadSeq.incrementAndGet()}").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY + 2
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
            withTimeoutOrNull(CACHE_VERIFY_TIMEOUT_MS + 180L) {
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

    /**
     * Dedicated Pool B ("phoenix-fresh-scout-*"): runs a massive 512–1280 thread Akamai sweep
     * completely isolated from cached-route verification and Psiphon dialing.
     */
    suspend fun discoverRankedStrategies(
        context: Context,
        baseSettings: PhoenixSettings,
        onScanProgress: ((scanned: Int, total: Int, cleanFound: Int, threads: Int) -> Unit)? = null,
    ): List<AutoModeStrategy> {
        val profile = detectDeviceProfile(context)
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory

        val threadSeq = AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(profile.probeThreads) { runnable ->
            Thread(runnable, "phoenix-fresh-scout-${threadSeq.incrementAndGet()}").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY + 1
            }
        }
        val probeDispatcher = executor.asCoroutineDispatcher()

        try {
            // Phase 1 (Exclusive Top Priority): Massive 512–1024+ thread parallel burst across user's 266 Akamai IP ranges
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
            val earlyExitTarget = (profile.maxCleanIpsInPool + 16).coerceAtLeast(48)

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

                    // Live progress reporter + fast early-exit watcher (50ms cadence, zero UI jank)
                    val watcher = launch {
                        while (completedAkamaiProbes.get() < totalTargets) {
                            delay(50L)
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

    /**
     * Selects the lowest-latency clean IP band while keeping enough distinct clean white IPs
     * to spread traffic evenly across every parallel multiplexed tunnel without slow-tail drag.
     */
    private fun selectLowPingCleanPool(
        rankedHits: List<ScannedIpResult>,
        profile: DeviceCapabilityProfile,
    ): List<String> {
        if (rankedHits.isEmpty()) return emptyList()
        val bestMs = rankedHits.first().latencyMs
        val maxBandMs = maxOf((bestMs * 2.4).toLong(), bestMs + 180L)
        val fastBand = rankedHits.filter { it.latencyMs <= maxBandMs }
        val chosen = if (fastBand.size >= profile.maxParallelTunnels) {
            fastBand
        } else {
            rankedHits
        }
        return chosen.take(profile.maxCleanIpsInPool).map { it.ip }
    }

    private fun buildAkamaiPriorityStrategies(
        baseSettings: PhoenixSettings,
        akamaiHits: List<ScannedIpResult>,
        profile: DeviceCapabilityProfile,
    ): List<AutoModeStrategy> {
        val clusterHits = akamaiHits.filter { it.isClusterMatch }
        val rankedPool = if (clusterHits.isNotEmpty()) clusterHits else akamaiHits

        // Distribute traffic across ALL clean low-ping Akamai white IPs (up to 32 / 48 / 64 IPs)
        val selectedIps = selectLowPingCleanPool(rankedPool, profile)
        val bestMs = rankedPool.first().latencyMs
        val tunnelPoolCount = selectedIps.size.coerceIn(2, profile.maxParallelTunnels)

        val akamaiPrimary = AutoModeStrategy(
            name = "Akamai MUX Dual-Front ${tunnelPoolCount}x (${selectedIps.size} IPs)",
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
                networkLatencyMultiplier = 1.0f,
                disableTimeouts = false,
            ),
        )

        val altSniPresets = FrontingCdnProvider.AKAMAI.sniPresets
            .filter { it != FrontingCdnProvider.AKAMAI.defaultSni }
        val altSni1 = altSniPresets.getOrNull(0) ?: "www.adobe.com"
        val altSni2 = altSniPresets.getOrNull(1) ?: "www.microsoft.com"

        val akamaiAltSni1 = AutoModeStrategy(
            name = "Akamai MUX ($altSni1) ${tunnelPoolCount}x",
            scoreMs = bestMs + 80L,
            discoveredCleanIps = selectedIps.size,
            settings = akamaiPrimary.settings.copy(
                frontingSniDomain = altSni1,
                networkLatencyMultiplier = 1.2f,
            ),
        )

        val akamaiAltSni2 = AutoModeStrategy(
            name = "Akamai MUX ($altSni2) ${tunnelPoolCount}x",
            scoreMs = bestMs + 160L,
            discoveredCleanIps = selectedIps.size,
            settings = akamaiPrimary.settings.copy(
                frontingSniDomain = altSni2,
                networkLatencyMultiplier = 1.8f,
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
            val ranked = if (group.clusterHits.isNotEmpty()) group.clusterHits else group.hits
            val selectedIps = selectLowPingCleanPool(ranked, profile)
            val poolCount = selectedIps.size.coerceIn(2, profile.maxParallelTunnels)
            AutoModeStrategy(
                name = "${group.provider.label} MUX Dual-Front ${poolCount}x (${selectedIps.size} IPs)",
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
                    networkLatencyMultiplier = if (idx == 0) 1.0f else 1.4f,
                    disableTimeouts = false,
                ),
            )
        }

        strategies.addAll(cdnStrategies)

        strategies.add(
            AutoModeStrategy(
                name = "Akamai MUX Adaptive ${profile.maxParallelTunnels.coerceAtMost(12)}x",
                scoreMs = if (directProbe.reachable) directProbe.latencyMs else 1_600L,
                discoveredCleanIps = 0,
                settings = baseSettings.copy(
                    domainFrontingEnabled = true,
                    ipFrontingEnabled = true,
                    multiConnectionEnabled = true,
                    multiConnectionCount = profile.maxParallelTunnels.coerceAtMost(12),
                    frontingCdnProvider = FrontingCdnProvider.AKAMAI,
                    frontingSniDomain = FrontingCdnProvider.AKAMAI.defaultSni,
                    frontingEmptySni = false,
                    tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                    tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                    networkLatencyMultiplier = 1.6f,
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
                tcp.tcpNoDelay = true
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
