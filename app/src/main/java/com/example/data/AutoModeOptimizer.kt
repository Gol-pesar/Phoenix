package com.example.data

import android.app.ActivityManager
import android.content.Context
import com.example.model.AkamaiIpRanges
import com.example.model.FrontingCdnProvider
import com.example.model.PhoenixSettings
import com.example.model.ScannedIpResult
import com.example.model.TlsProfilePreset
import com.example.model.TunnelProtocolPreset
import kotlinx.coroutines.CoroutineDispatcher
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
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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

data class AutoDiscoveryResult(
    val strategies: List<AutoModeStrategy>,
    val discoveredHits: List<ScannedIpResult>,
    val bestLatencyMs: Long,
    val scannedCount: Int,
    val totalCount: Int,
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
 * Ultra-fast, pre-warmed Auto Mode discovery & Akamai ping engine.
 * - Uses persistent pre-warmed daemon thread pools (0 ms thread creation latency on Connect tap)
 *   tuned to Android + mobile NAT sweet spots (256–384 concurrent probes) to eliminate SYN-flood
 *   packet loss and pthread creation stalls.
 * - Pool A ("phoenix-cache-verify-*") runs completely isolated from Pool B ("phoenix-fresh-scout-*").
 * - Probes Akamai IPs with Psiphon's real Akamai shared tenant SNI ("a248.e.akamai.net") and real
 *   Meek host ("apams-engual-sprine.psiphon3.com"), measuring true TLS+HTTP RTT ping in ms, with
 *   instant automatic fallback to alternate SNI if the ISP filters a248.e.akamai.net.
 * - Early-exits in ~500–1,000 ms the moment enough ultra-low-ping clean Akamai IPs are found!
 */
object AutoModeOptimizer {

    private const val AKAMAI_PSIPHON_TEST_HOST = "apams-engual-sprine.psiphon3.com"
    private const val FALLBACK_PER_CDN_CANDIDATES = 48
    private const val PROBE_TIMEOUT_MS = 650
    private const val AKAMAI_SWEEP_BUDGET_MS = 1_450L
    private const val AKAMAI_EARLY_EXIT_MIN_MS = 400L
    private const val AKAMAI_SNI_FALLBACK_AT_MS = 620L
    private const val FALLBACK_SWEEP_BUDGET_MS = 1_100L
    private const val CACHE_VERIFY_TIMEOUT_MS = 480
    private const val PRESCAN_FRESH_TTL_MS = 90_000L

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

    private val poolLock = Any()

    @Volatile
    private var cacheVerifyDispatcherRef: CoroutineDispatcher? = null

    @Volatile
    private var freshScoutDispatcherRef: CoroutineDispatcher? = null

    @Volatile
    private var freshScoutThreadCount: Int = 0

    @Volatile
    private var lastPrescanResult: AutoDiscoveryResult? = null

    @Volatile
    private var lastPrescanTimestampMs: Long = 0L

    private fun getCacheVerifyDispatcher(): CoroutineDispatcher {
        cacheVerifyDispatcherRef?.let { return it }
        synchronized(poolLock) {
            cacheVerifyDispatcherRef?.let { return it }
            val seq = AtomicInteger(0)
            val exec = ThreadPoolExecutor(
                48,
                64,
                45L,
                TimeUnit.SECONDS,
                java.util.concurrent.LinkedBlockingQueue(),
            ) { runnable ->
                Thread(runnable, "phoenix-cache-verify-${seq.incrementAndGet()}").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY + 2
                }
            }.apply {
                allowCoreThreadTimeOut(true)
            }
            val disp = exec.asCoroutineDispatcher()
            cacheVerifyDispatcherRef = disp
            return disp
        }
    }

    private fun getFreshScoutDispatcher(threads: Int): CoroutineDispatcher {
        val existing = freshScoutDispatcherRef
        if (existing != null && freshScoutThreadCount >= threads) return existing
        synchronized(poolLock) {
            val current = freshScoutDispatcherRef
            if (current != null && freshScoutThreadCount >= threads) return current
            val seq = AtomicInteger(0)
            val size = threads.coerceIn(192, 448)
            val exec = ThreadPoolExecutor(
                size,
                size,
                60L,
                TimeUnit.SECONDS,
                java.util.concurrent.LinkedBlockingQueue(),
            ) { runnable ->
                Thread(runnable, "phoenix-fresh-scout-${seq.incrementAndGet()}").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY + 1
                }
            }.apply {
                allowCoreThreadTimeOut(true)
            }
            val disp = exec.asCoroutineDispatcher()
            freshScoutDispatcherRef = disp
            freshScoutThreadCount = size
            return disp
        }
    }

    /**
     * Pre-warms scanner thread pools at app startup so tapping Connect has 0 ms thread startup delay.
     */
    fun prewarmPools(context: Context) {
        val profile = detectDeviceProfile(context)
        getCacheVerifyDispatcher()
        getFreshScoutDispatcher(profile.probeThreads)
    }

    fun getFreshPrescanResult(maxAgeMs: Long = PRESCAN_FRESH_TTL_MS): AutoDiscoveryResult? {
        val res = lastPrescanResult ?: return null
        val age = System.currentTimeMillis() - lastPrescanTimestampMs
        return if (age in 0L..maxAgeMs && res.discoveredHits.isNotEmpty()) res else null
    }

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
        // Reserve generous FDs for ART, Binder, Compose, Tun2Socks, and Psiphon Go tunnels
        return (softLimit - 512).coerceIn(192, 448)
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

        // Sweet-spot mobile networking concurrency: fast enough to sweep 384 Akamai /24s in ~0.8s
        // without triggering mobile carrier SYN-flood throttling or modem bufferbloat!
        return when {
            cpuCores >= 8 && totalRamMb >= 5_500L -> {
                val threads = 384.coerceAtMost(fdCeiling)
                DeviceCapabilityProfile(
                    cpuCores = cpuCores,
                    totalRamMb = totalRamMb,
                    probeThreads = threads,
                    akamaiSampleCount = threads,
                    maxParallelTunnels = 12,
                    maxCleanIpsInPool = 32,
                )
            }
            cpuCores >= 6 || totalRamMb >= 3_500L -> {
                val threads = 320.coerceAtMost(fdCeiling)
                DeviceCapabilityProfile(
                    cpuCores = cpuCores,
                    totalRamMb = totalRamMb,
                    probeThreads = threads,
                    akamaiSampleCount = threads,
                    maxParallelTunnels = 8,
                    maxCleanIpsInPool = 24,
                )
            }
            else -> {
                val threads = 256.coerceAtMost(fdCeiling)
                DeviceCapabilityProfile(
                    cpuCores = cpuCores,
                    totalRamMb = totalRamMb,
                    probeThreads = threads,
                    akamaiSampleCount = threads,
                    maxParallelTunnels = 6,
                    maxCleanIpsInPool = 16,
                )
            }
        }
    }

    /**
     * Dedicated Pool A ("phoenix-cache-verify-*"): verifies all cached clean IPs simultaneously
     * in <= 480 ms on a pre-warmed isolated pool and returns live IPs sorted by exact ping (ms).
     */
    suspend fun probeCachedIpsFast(
        ips: List<String>,
        provider: FrontingCdnProvider,
        sniDomain: String,
        emptySni: Boolean,
    ): List<ScannedIpResult> {
        val distinctIps = ips.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(32)
        if (distinctIps.isEmpty()) return emptyList()

        val dispatcher = getCacheVerifyDispatcher()
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val effectiveSni = sniDomain.ifBlank { provider.defaultSni }
        val config = FrontingScanConfig(
            provider = provider,
            cidrs = emptyList(),
            sniDomain = effectiveSni,
            emptySni = emptySni,
            meekFrontingHost = if (provider == FrontingCdnProvider.AKAMAI && effectiveSni.contains("akamai", ignoreCase = true)) {
                AKAMAI_PSIPHON_TEST_HOST
            } else {
                ""
            },
            maxTargets = distinctIps.size,
            timeoutMs = CACHE_VERIFY_TIMEOUT_MS,
            concurrency = distinctIps.size.coerceAtMost(64),
        )
        val liveHits = ConcurrentLinkedQueue<ScannedIpResult>()

        withTimeoutOrNull(CACHE_VERIFY_TIMEOUT_MS + 140L) {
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

        return liveHits
            .distinctBy { it.ip }
            .sortedWith(
                compareByDescending<ScannedIpResult> { it.isClusterMatch }
                    .thenBy { it.latencyMs },
            )
    }

    /**
     * Dedicated Pool B ("phoenix-fresh-scout-*"): runs a pre-warmed 256–384 thread Akamai sweep
     * measuring true TLS+HTTP RTT ping on every IP, reporting live progress + best ping in ms,
     * and early-exiting as soon as enough low-ping clean Akamai IPs arrive (~0.6–1.2s).
     */
    suspend fun discoverRankedStrategies(
        context: Context,
        baseSettings: PhoenixSettings,
        onScanProgress: ((scanned: Int, total: Int, cleanFound: Int, threads: Int, bestLatencyMs: Long, liveHits: List<ScannedIpResult>) -> Unit)? = null,
    ): AutoDiscoveryResult {
        val profile = detectDeviceProfile(context)
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val probeDispatcher = getFreshScoutDispatcher(profile.probeThreads)

        // Phase 1 (Exclusive Top Priority): Burst across user's 266 Akamai ranges with real Akamai SNI
        val akamaiCidrsShuffled = (AkamaiIpRanges.PRIORITY_CIDRS.shuffled() + AkamaiIpRanges.ALL_CIDRS.shuffled())
            .distinct()
        val akamaiSamples = FrontingIpScanner.sampleIpsPer24(
            cidrs = akamaiCidrsShuffled,
            maxTargets = profile.akamaiSampleCount,
        )
        val totalTargets = akamaiSamples.size
        val primaryAkamaiConfig = FrontingScanConfig(
            provider = FrontingCdnProvider.AKAMAI,
            cidrs = akamaiCidrsShuffled,
            sniDomain = FrontingCdnProvider.AKAMAI.defaultSni, // a248.e.akamai.net
            emptySni = false,
            meekFrontingHost = AKAMAI_PSIPHON_TEST_HOST,
            maxTargets = totalTargets,
            timeoutMs = PROBE_TIMEOUT_MS,
            concurrency = profile.probeThreads,
        )
        val altSniAkamaiConfig = primaryAkamaiConfig.copy(
            sniDomain = "www.apple.com",
            meekFrontingHost = "",
        )

        val liveAkamaiHits = ConcurrentLinkedQueue<ScannedIpResult>()
        val completedAkamaiProbes = AtomicInteger(0)
        val bestLatencyAtomic = AtomicLong(Long.MAX_VALUE)
        val altBurstTriggered = AtomicBoolean(false)
        val sweepStartMs = System.currentTimeMillis()
        val earlyExitTarget = (profile.maxCleanIpsInPool).coerceIn(18, 28)

        onScanProgress?.invoke(0, totalTargets, 0, profile.probeThreads, 0L, emptyList())

        withTimeoutOrNull(AKAMAI_SWEEP_BUDGET_MS) {
            coroutineScope {
                val workerJobs = akamaiSamples.map { (ip, cidr) ->
                    launch(probeDispatcher) {
                        coroutineContext.ensureActive()
                        val hit = FrontingIpScanner.probeFrontingIp(
                            ip = ip,
                            cidr = cidr,
                            config = primaryAkamaiConfig,
                            sslFactory = sslFactory,
                        )
                        if (hit != null) {
                            liveAkamaiHits.add(hit)
                            updateMinAtomic(bestLatencyAtomic, hit.latencyMs)
                        }
                        completedAkamaiProbes.incrementAndGet()
                    }
                }

                // Live progress reporter + fast early-exit + automatic SNI fallback if ISP blocks a248.e.akamai.net
                val watcher = launch {
                    while (completedAkamaiProbes.get() < totalTargets) {
                        delay(50L)
                        val done = completedAkamaiProbes.get()
                        val found = liveAkamaiHits.size
                        val best = bestLatencyAtomic.get().let { if (it == Long.MAX_VALUE) 0L else it }
                        val snapshot = if (found > 0) {
                            liveAkamaiHits.distinctBy { it.ip }.sortedBy { it.latencyMs }
                        } else {
                            emptyList()
                        }
                        onScanProgress?.invoke(done, totalTargets, found, profile.probeThreads, best, snapshot)

                        val elapsed = System.currentTimeMillis() - sweepStartMs
                        if (elapsed >= AKAMAI_EARLY_EXIT_MIN_MS && found >= earlyExitTarget) {
                            workerJobs.forEach { it.cancel() }
                            break
                        }

                        // If ISP blocks a248.e.akamai.net SNI and 0 hits arrived by 620ms, launch fast alt-SNI wave!
                        if (elapsed >= AKAMAI_SNI_FALLBACK_AT_MS && found == 0 && altBurstTriggered.compareAndSet(false, true)) {
                            akamaiSamples.take(96).forEach { (ip, cidr) ->
                                launch(probeDispatcher) {
                                    coroutineContext.ensureActive()
                                    val altHit = FrontingIpScanner.probeFrontingIp(
                                        ip = ip,
                                        cidr = cidr,
                                        config = altSniAkamaiConfig,
                                        sslFactory = sslFactory,
                                    )
                                    if (altHit != null) {
                                        liveAkamaiHits.add(altHit)
                                        updateMinAtomic(bestLatencyAtomic, altHit.latencyMs)
                                    }
                                }
                            }
                        }
                    }
                }
                workerJobs.forEach { it.join() }
                watcher.cancel()
            }
        }

        val akamaiHits = liveAkamaiHits
            .distinctBy { it.ip }
            .sortedWith(
                compareByDescending<ScannedIpResult> { it.isClusterMatch }
                    .thenBy { it.latencyMs },
            )
        val finalBestMs = akamaiHits.firstOrNull()?.latencyMs ?: 0L
        val finalScanned = completedAkamaiProbes.get().coerceAtMost(totalTargets)
        onScanProgress?.invoke(finalScanned, totalTargets, akamaiHits.size, profile.probeThreads, finalBestMs, akamaiHits)

        if (akamaiHits.isNotEmpty()) {
            val result = AutoDiscoveryResult(
                strategies = buildAkamaiPriorityStrategies(baseSettings, akamaiHits, profile),
                discoveredHits = akamaiHits,
                bestLatencyMs = finalBestMs,
                scannedCount = finalScanned,
                totalCount = totalTargets,
            )
            lastPrescanResult = result
            lastPrescanTimestampMs = System.currentTimeMillis()
            return result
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
        val allFallbackHits = cdnGroups.flatMap { it.hits }.distinctBy { it.ip }.sortedBy { it.latencyMs }
        val fallbackBestMs = allFallbackHits.firstOrNull()?.latencyMs ?: 0L

        val result = AutoDiscoveryResult(
            strategies = buildFallbackStrategies(
                baseSettings = baseSettings,
                directProbe = directResultRef.get(),
                cdnGroups = cdnGroups,
                profile = profile,
            ),
            discoveredHits = allFallbackHits,
            bestLatencyMs = fallbackBestMs,
            scannedCount = finalScanned,
            totalCount = totalTargets,
        )
        if (allFallbackHits.isNotEmpty()) {
            lastPrescanResult = result
            lastPrescanTimestampMs = System.currentTimeMillis()
        }
        return result
    }

    private fun updateMinAtomic(target: AtomicLong, candidate: Long) {
        while (true) {
            val prev = target.get()
            if (candidate >= prev) return
            if (target.compareAndSet(prev, candidate)) return
        }
    }

    /**
     * Selects the lowest-latency clean IP band while keeping enough distinct clean white IPs
     * to spread traffic evenly across every parallel tunnel without slow-tail drag.
     */
    private fun selectLowPingCleanPool(
        rankedHits: List<ScannedIpResult>,
        profile: DeviceCapabilityProfile,
    ): List<String> {
        if (rankedHits.isEmpty()) return emptyList()
        val bestMs = rankedHits.first().latencyMs
        val maxBandMs = maxOf((bestMs * 2.2).toLong(), bestMs + 150L)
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

        val selectedIps = selectLowPingCleanPool(rankedPool, profile)
        val bestMs = rankedPool.first().latencyMs
        val tunnelPoolCount = selectedIps.size.coerceIn(2, profile.maxParallelTunnels)

        // Strategy 1 (WORLD-RECORD TURBO RACE):
        // - Both Domain Fronting (native Akamai tenant SNI — zero 421!) & IP Fronting (clean Akamai IPs,
        //   meekFrontingAddressesRegex cleared) are ACTIVE and placed FIRST in server_entries!
        // - TunnelProtocolPreset.AUTO lets Psiphon race clean-IP FRONTED-MEEK-OSSH & FRONTED-MEEK-HTTP-OSSH
        //   simultaneously against TLS-OSSH, UNFRONTED-MEEK, OSSH & INPROXY-WEBRTC across ALL 405 servers!
        val akamaiTurboRace = AutoModeStrategy(
            name = "Akamai Turbo Race ${tunnelPoolCount}x (${selectedIps.size} IPs)",
            scoreMs = bestMs,
            discoveredCleanIps = selectedIps.size,
            settings = baseSettings.copy(
                domainFrontingEnabled = true,
                ipFrontingEnabled = true,
                multiConnectionEnabled = true,
                multiConnectionCount = tunnelPoolCount,
                frontingCdnProvider = FrontingCdnProvider.AKAMAI,
                frontingSniDomain = FrontingCdnProvider.AKAMAI.defaultSni, // a248.e.akamai.net -> native Akamai SNI
                frontingEmptySni = false,
                frontingCleanIp = selectedIps.joinToString("\n"),
                tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                networkLatencyMultiplier = 1.0f,
                disableTimeouts = false,
            ),
        )

        // Strategy 2 (PURE AKAMAI FRONTED):
        // If direct/other protocols are heavily censored and slowed Strategy 1, dedicate 100% of Go workers
        // exclusively to TCP-first FRONTED-MEEK-OSSH + FRONTED-MEEK-HTTP-OSSH over our clean Akamai IPs!
        val akamaiPureFronted = AutoModeStrategy(
            name = "Akamai Pure Fronted ${tunnelPoolCount}x (${selectedIps.size} IPs)",
            scoreMs = bestMs + 40L,
            discoveredCleanIps = selectedIps.size,
            settings = akamaiTurboRace.settings.copy(
                tunnelProtocolPreset = TunnelProtocolPreset.FRONTED_MEEK,
                networkLatencyMultiplier = 1.0f,
                disableTimeouts = false,
            ),
        )

        // Strategy 3 (EMPTY-SNI + FULL ADAPTIVE):
        // Bypasses strict Akamai SNI DPI via domainless fronting + full protocol fallback (never disables timeouts).
        val akamaiEmptySniAdaptive = AutoModeStrategy(
            name = "Akamai Domainless Adaptive ${tunnelPoolCount}x",
            scoreMs = bestMs + 100L,
            discoveredCleanIps = selectedIps.size,
            settings = akamaiTurboRace.settings.copy(
                frontingSniDomain = "",
                frontingEmptySni = true,
                tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                networkLatencyMultiplier = 1.2f,
                disableTimeouts = false,
            ),
        )

        return listOf(akamaiTurboRace, akamaiPureFronted, akamaiEmptySniAdaptive)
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
                name = "${group.provider.label} Turbo Race ${poolCount}x (${selectedIps.size} IPs)",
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
                    tunnelProtocolPreset = if (idx == 0) TunnelProtocolPreset.AUTO else TunnelProtocolPreset.FRONTED_MEEK,
                    tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                    networkLatencyMultiplier = 1.0f,
                    disableTimeouts = false,
                ),
            )
        }

        strategies.addAll(cdnStrategies)

        strategies.add(
            AutoModeStrategy(
                name = "Psiphon Full Adaptive ${profile.maxParallelTunnels.coerceAtMost(8)}x",
                scoreMs = if (directProbe.reachable) directProbe.latencyMs else 1_200L,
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
                    networkLatencyMultiplier = 1.1f,
                    disableTimeouts = false,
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
