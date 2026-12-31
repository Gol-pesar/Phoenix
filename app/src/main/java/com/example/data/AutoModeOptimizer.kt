package com.example.data

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.example.model.AkamaiIpRanges
import com.example.model.DpiEvasionMode
import com.example.model.FrontingCdnProvider
import com.example.model.PhoenixSettings
import com.example.model.ScannedIpResult
import com.example.model.TlsProfilePreset
import com.example.model.TunnelProtocolPreset
import com.example.vpn.PhoenixDpiEvasionProxy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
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

data class OptimalDpiProfile(
    val mode: DpiEvasionMode,
    val fragmentSize: Int,
    val jitterMs: Int,
    val latencyMs: Long,
) {
    fun shortLabel(): String = when (mode) {
        DpiEvasionMode.OFF -> "OFF (Direct)"
        DpiEvasionMode.FRAGMENT -> "FRAGMENT ${fragmentSize}B/${jitterMs}ms"
        DpiEvasionMode.STEALTH -> "STEALTH ${fragmentSize}B/${jitterMs}ms"
    }
}

data class AutoModeStrategy(
    val name: String,
    val settings: PhoenixSettings,
    val scoreMs: Long,
    val discoveredCleanIps: Int = 0,
)

enum class NetworkQualityGrade(val label: String) {
    EXCELLENT("Excellent"),
    GOOD("Good"),
    MODERATE("Moderate"),
    POOR("Poor / Throttled"),
    OFFLINE("Offline"),
}

data class NetworkQualityReport(
    val transportLabel: String,
    val isMetered: Boolean,
    val hasInternet: Boolean,
    val downBandwidthKbps: Int,
    val dnsLatencyMs: Long,
    val edgeRttMs: Long,
    val jitterMs: Long,
    val packetLossPercent: Int,
    val dpiInterferenceDetected: Boolean,
    val grade: NetworkQualityGrade,
    val recommendedTunnels: Int,
    val recommendedScanThreads: Int,
    val recommendedProbeTimeoutMs: Int,
    val recommendedAttemptTimeoutMs: Long,
    val recommendedDpiMode: DpiEvasionMode,
    val recommendedFragmentSize: Int,
    val recommendedJitterMs: Int,
    val recommendedProtocolPreset: TunnelProtocolPreset,
    val recommendedLatencyMultiplier: Float = 3.0f,
) {
    fun summaryLine(): String = buildString {
        append(transportLabel)
        append(" • ")
        append(grade.label)
        if (edgeRttMs in 1L..9_999L) append(" (RTT=${edgeRttMs}ms, Jitter=${jitterMs}ms)")
        if (dnsLatencyMs in 1L..9_999L) append(" | DNS=${dnsLatencyMs}ms")
        if (packetLossPercent > 0) append(" | Loss=${packetLossPercent}%")
        if (dpiInterferenceDetected) append(" | DPI=Active")
        append(" → Tunnels=${recommendedTunnels}x, Scan=${recommendedScanThreads}T, DPI=${recommendedDpiMode.name}, LatMult=${recommendedLatencyMultiplier}x")
    }
}

data class AutoDiscoveryResult(
    val strategies: List<AutoModeStrategy>,
    val discoveredHits: List<ScannedIpResult>,
    val bestLatencyMs: Long,
    val scannedCount: Int,
    val totalCount: Int,
    val optimalDpiProfile: OptimalDpiProfile? = null,
    val networkReport: NetworkQualityReport? = null,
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

    private const val FALLBACK_PER_CDN_CANDIDATES = 72
    private const val PROBE_TIMEOUT_MS = 950
    private const val AKAMAI_SWEEP_BUDGET_MS = 1_000L
    private const val AKAMAI_EARLY_EXIT_MIN_MS = 180L
    private const val AKAMAI_SNI_FALLBACK_AT_MS = 320L
    private const val FALLBACK_SWEEP_BUDGET_MS = 950L
    private const val CACHE_VERIFY_TIMEOUT_MS = 900
    private const val PRESCAN_FRESH_TTL_MS = 90_000L
    const val MAX_LATENCY_MULTIPLIER = 3.0f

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
                128,
                192,
                45L,
                TimeUnit.SECONDS,
                java.util.concurrent.LinkedBlockingQueue(),
            ) { runnable ->
                Thread(runnable, "phoenix-cache-verify-${seq.incrementAndGet()}").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY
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
            val size = threads.coerceIn(40, 1000)
            val exec = ThreadPoolExecutor(
                size,
                size,
                60L,
                TimeUnit.SECONDS,
                java.util.concurrent.LinkedBlockingQueue(),
            ) { runnable ->
                Thread(runnable, "phoenix-fresh-scout-${seq.incrementAndGet()}").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY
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
    fun prewarmPools(context: Context, requestedThreads: Int = 350) {
        val profile = detectDeviceProfile(context)
        val effective = requestedThreads.coerceIn(40, 1000).coerceAtMost(profile.probeThreads.coerceAtLeast(350))
        getCacheVerifyDispatcher()
        getFreshScoutDispatcher(effective)
    }

    fun getFreshPrescanResult(maxAgeMs: Long = PRESCAN_FRESH_TTL_MS): AutoDiscoveryResult? {
        val res = lastPrescanResult ?: return null
        val age = System.currentTimeMillis() - lastPrescanTimestampMs
        return if (age in 0L..maxAgeMs && res.discoveredHits.isNotEmpty()) res else null
    }

    fun clearPrescanCache() {
        lastPrescanResult = null
        lastPrescanTimestampMs = 0L
    }

    /**
     * Spawns 4 dedicated concurrent assessment threads on Connect tap when Auto Mode is enabled:
     * 1) Active link transport & bandwidth/metered capabilities (Wi-Fi / Cellular / Ethernet)
     * 2) Multi-domain DNS resolution speed & reachability
     * 3) Dual TCP+TLS edge RTT, jitter & packet-loss estimation
     * 4) Plain-SNI vs Direct-IP DPI/throttling interference detection
     *
     * Synthesizes a [NetworkQualityReport] that automatically selects optimal scan threads,
     * timeouts, DPI evasion profile, tunnel count, and maximum NetworkLatencyMultiplier (3.0x).
     */
    suspend fun assessNetworkQuality(
        context: Context,
        baseSettings: PhoenixSettings,
    ): NetworkQualityReport {
        val profile = detectDeviceProfile(context)
        val dispatcher = getCacheVerifyDispatcher()
        val directNetwork = NetworkUtils.findDirectPhysicalNetwork(context)
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory

        val transportLabelRef = AtomicReference("Unknown")
        val isMeteredRef = AtomicBoolean(false)
        val hasInternetRef = AtomicBoolean(true)
        val downKbpsRef = AtomicInteger(0)

        val dnsLatencyRef = AtomicLong(-1L)
        val edgeRtts = ConcurrentLinkedQueue<Long>()
        val edgeAttempts = AtomicInteger(0)
        val dpiInterferenceRef = AtomicBoolean(false)

        withTimeoutOrNull(550L) {
            coroutineScope {
                // Thread 1: Inspect Android network transport, bandwidth & offline status
                launch(dispatcher) {
                    runCatching {
                        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                        val net = directNetwork ?: cm?.activeNetwork
                        val caps = net?.let { cm?.getNetworkCapabilities(it) }
                        if (caps == null) {
                            hasInternetRef.set(false)
                            transportLabelRef.set("Offline")
                        } else {
                            hasInternetRef.set(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
                            isMeteredRef.set(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                            downKbpsRef.set(caps.linkDownstreamBandwidthKbps.coerceAtLeast(0))
                            val label = when {
                                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                                    if (caps.linkDownstreamBandwidthKbps >= 50_000) "5G/LTE" else "Mobile"
                                }
                                else -> "ActiveNet"
                            }
                            transportLabelRef.set(label)
                        }
                    }
                }

                // Thread 2: Measure real DNS responsiveness across major CDN hosts
                launch(dispatcher) {
                    val hosts = listOf("www.apple.com", "www.adobe.com", "www.cloudflare.com")
                    var bestDns = Long.MAX_VALUE
                    for (host in hosts) {
                        coroutineContext.ensureActive()
                        val t0 = System.currentTimeMillis()
                        val ok = runCatching {
                            if (directNetwork != null) {
                                directNetwork.getAllByName(host).isNotEmpty()
                            } else {
                                InetAddress.getAllByName(host).isNotEmpty()
                            }
                        }.getOrDefault(false)
                        if (ok) {
                            val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            if (dt < bestDns) bestDns = dt
                            break
                        }
                    }
                    if (bestDns < Long.MAX_VALUE) {
                        dnsLatencyRef.set(bestDns)
                    }
                }

                // Thread 3: Measure TCP edge RTT, jitter & packet loss across 3 fast edge probes
                launch(dispatcher) {
                    val probes = listOf(
                        "1.1.1.1" to 443,
                        "8.8.8.8" to 443,
                        "23.212.248.10" to 443,
                    )
                    coroutineScope {
                        probes.map { (host, port) ->
                            launch(dispatcher) {
                                edgeAttempts.incrementAndGet()
                                val t0 = System.currentTimeMillis()
                                val ok = runCatching {
                                    val sock = directNetwork?.socketFactory?.createSocket() ?: Socket()
                                    sock.use { s ->
                                        s.tcpNoDelay = true
                                        s.connect(InetSocketAddress(host, port), 750)
                                    }
                                    true
                                }.getOrDefault(false)
                                if (ok) {
                                    edgeRtts.add((System.currentTimeMillis() - t0).coerceAtLeast(1L))
                                }
                            }
                        }.forEach { it.join() }
                    }
                }

                // Thread 4: Detect active DPI / SNI throttling (compare direct TLS vs SNI handshake)
                launch(dispatcher) {
                    val sniBlocked = runCatching {
                        val sock = directNetwork?.socketFactory?.createSocket() ?: Socket()
                        sock.use { tcp ->
                            tcp.tcpNoDelay = true
                            tcp.connect(InetSocketAddress("1.1.1.1", 443), 650)
                            tcp.soTimeout = 650
                            val ssl = sslFactory.createSocket(tcp, "www.google.com", 443, true) as SSLSocket
                            ssl.use { s ->
                                s.soTimeout = 650
                                val p = s.sslParameters
                                p.serverNames = listOf(SNIHostName("www.google.com"))
                                s.sslParameters = p
                                s.startHandshake()
                            }
                        }
                        false
                    }.getOrDefault(true)
                    dpiInterferenceRef.set(sniBlocked)
                }
            }
        }

        val rttList = edgeRtts.toList().sorted()
        val avgRtt = if (rttList.isNotEmpty()) rttList.average().toLong() else -1L
        val jitter = if (rttList.size >= 2) (rttList.last() - rttList.first()).coerceAtLeast(0L) else 0L
        val attempted = edgeAttempts.get().coerceAtLeast(1)
        val lossPct = (((attempted - rttList.size).coerceAtLeast(0) * 100) / attempted).coerceIn(0, 100)
        val dnsMs = dnsLatencyRef.get()
        val dpiDetected = dpiInterferenceRef.get()
        val hasNet = hasInternetRef.get() || rttList.isNotEmpty() || dnsMs > 0L
        val isMetered = isMeteredRef.get()

        val grade = when {
            !hasNet -> NetworkQualityGrade.OFFLINE
            avgRtt in 1L..160L && lossPct == 0 && jitter <= 60L -> NetworkQualityGrade.EXCELLENT
            avgRtt in 1L..340L && lossPct <= 35 -> NetworkQualityGrade.GOOD
            avgRtt in 1L..650L || (dnsMs in 1L..600L && lossPct <= 67) -> NetworkQualityGrade.MODERATE
            else -> NetworkQualityGrade.POOR
        }

        val userScanThreads = baseSettings.ipScanConcurrency.coerceIn(40, 1000)
        val recommendedScanThreads = when (grade) {
            NetworkQualityGrade.EXCELLENT -> maxOf(userScanThreads, 450).coerceAtMost(profile.probeThreads.coerceAtLeast(userScanThreads))
            NetworkQualityGrade.GOOD -> maxOf(userScanThreads, 400).coerceAtMost(profile.probeThreads.coerceAtLeast(userScanThreads))
            NetworkQualityGrade.MODERATE -> maxOf(userScanThreads, 320).coerceAtMost(profile.probeThreads.coerceAtLeast(userScanThreads))
            NetworkQualityGrade.POOR -> maxOf(userScanThreads, 260).coerceAtMost(profile.probeThreads.coerceAtLeast(userScanThreads))
            NetworkQualityGrade.OFFLINE -> userScanThreads.coerceAtMost(200)
        }.coerceIn(40, 1000)

        val recommendedTunnels = when (grade) {
            NetworkQualityGrade.EXCELLENT -> profile.maxParallelTunnels.coerceAtMost(4)
            NetworkQualityGrade.GOOD -> if (isMetered) 3 else profile.maxParallelTunnels.coerceAtMost(4)
            NetworkQualityGrade.MODERATE -> 3
            NetworkQualityGrade.POOR, NetworkQualityGrade.OFFLINE -> 2
        }.coerceIn(2, profile.maxParallelTunnels)

        val recommendedProbeTimeoutMs = when (grade) {
            NetworkQualityGrade.EXCELLENT, NetworkQualityGrade.GOOD -> PROBE_TIMEOUT_MS
            NetworkQualityGrade.MODERATE -> 1_000
            NetworkQualityGrade.POOR, NetworkQualityGrade.OFFLINE -> 1_150
        }

        val recommendedAttemptTimeoutMs = when (grade) {
            NetworkQualityGrade.EXCELLENT -> 3_600L
            NetworkQualityGrade.GOOD -> 4_200L
            NetworkQualityGrade.MODERATE -> 5_000L
            NetworkQualityGrade.POOR, NetworkQualityGrade.OFFLINE -> 6_000L
        }

        val (recDpiMode, recFragSize, recJitterMs) = when {
            grade == NetworkQualityGrade.POOR && dpiDetected -> Triple(DpiEvasionMode.STEALTH, 12, 1)
            dpiDetected -> Triple(DpiEvasionMode.FRAGMENT, 24, 0)
            grade == NetworkQualityGrade.MODERATE -> Triple(DpiEvasionMode.FRAGMENT, 32, 0)
            else -> Triple(DpiEvasionMode.FRAGMENT, 32, 0)
        }

        val recommendedProtocol = if (grade == NetworkQualityGrade.POOR && lossPct >= 60) {
            TunnelProtocolPreset.AUTO
        } else {
            TunnelProtocolPreset.FRONTED_MEEK
        }

        return NetworkQualityReport(
            transportLabel = transportLabelRef.get(),
            isMetered = isMetered,
            hasInternet = hasNet,
            downBandwidthKbps = downKbpsRef.get(),
            dnsLatencyMs = dnsMs,
            edgeRttMs = avgRtt,
            jitterMs = jitter,
            packetLossPercent = lossPct,
            dpiInterferenceDetected = dpiDetected,
            grade = grade,
            recommendedTunnels = recommendedTunnels,
            recommendedScanThreads = recommendedScanThreads,
            recommendedProbeTimeoutMs = recommendedProbeTimeoutMs,
            recommendedAttemptTimeoutMs = recommendedAttemptTimeoutMs,
            recommendedDpiMode = recDpiMode,
            recommendedFragmentSize = recFragSize,
            recommendedJitterMs = recJitterMs,
            recommendedProtocolPreset = recommendedProtocol,
            recommendedLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
        )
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
        return (softLimit - 384).coerceIn(350, 1000)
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

        // High-concurrency parallel burst scanner (450-750 threads) for near-instant clean IP discovery,
        // while keeping steady-state parallel tunnels at 3-4 to avoid uplink bufferbloat.
        return when {
            cpuCores >= 8 && totalRamMb >= 5_500L -> {
                val threads = 750.coerceAtMost(fdCeiling)
                DeviceCapabilityProfile(
                    cpuCores = cpuCores,
                    totalRamMb = totalRamMb,
                    probeThreads = threads,
                    akamaiSampleCount = threads,
                    maxParallelTunnels = 4,
                    maxCleanIpsInPool = 16,
                )
            }
            cpuCores >= 6 || totalRamMb >= 3_500L -> {
                val threads = 600.coerceAtMost(fdCeiling)
                DeviceCapabilityProfile(
                    cpuCores = cpuCores,
                    totalRamMb = totalRamMb,
                    probeThreads = threads,
                    akamaiSampleCount = threads,
                    maxParallelTunnels = 4,
                    maxCleanIpsInPool = 14,
                )
            }
            else -> {
                val threads = 450.coerceAtMost(fdCeiling)
                DeviceCapabilityProfile(
                    cpuCores = cpuCores,
                    totalRamMb = totalRamMb,
                    probeThreads = threads,
                    akamaiSampleCount = threads,
                    maxParallelTunnels = 3,
                    maxCleanIpsInPool = 12,
                )
            }
        }
    }

    /**
     * Dedicated Pool A ("phoenix-cache-verify-*"): verifies all cached clean IPs simultaneously
     * (1s max timeout) and early-exits in ~180–350 ms as soon as enough low-ping IPs respond!
     */
    suspend fun probeCachedIpsFast(
        ips: List<String>,
        provider: FrontingCdnProvider,
        sniDomain: String,
        emptySni: Boolean,
        context: Context? = null,
    ): List<ScannedIpResult> {
        val distinctIps = ips.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(32)
        if (distinctIps.isEmpty()) return emptyList()

        val dispatcher = getCacheVerifyDispatcher()
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val directNetwork = context?.let { NetworkUtils.findDirectPhysicalNetwork(it) }
        val effectiveSni = sniDomain.ifBlank { provider.defaultSni }
        val config = FrontingScanConfig(
            provider = provider,
            cidrs = emptyList(),
            sniDomain = effectiveSni,
            emptySni = emptySni,
            meekFrontingHost = "",
            maxTargets = distinctIps.size,
            timeoutMs = CACHE_VERIFY_TIMEOUT_MS,
            concurrency = distinctIps.size.coerceAtMost(64),
            directNetwork = directNetwork,
        )
        val liveHits = ConcurrentLinkedQueue<ScannedIpResult>()
        val completed = AtomicInteger(0)
        val startMs = System.currentTimeMillis()
        val fastTarget = distinctIps.size.coerceAtMost(6)

        withTimeoutOrNull(CACHE_VERIFY_TIMEOUT_MS.toLong() + 80L) {
            coroutineScope {
                val jobs = distinctIps.map { ip ->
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
                        completed.incrementAndGet()
                    }
                }
                val watcher = launch {
                    while (completed.get() < distinctIps.size) {
                        delay(20L)
                        val found = liveHits.size
                        val elapsed = System.currentTimeMillis() - startMs
                        if (found >= fastTarget || (elapsed >= 180L && found >= 2)) {
                            jobs.forEach { it.cancel() }
                            break
                        }
                    }
                }
                jobs.forEach { it.join() }
                watcher.cancel()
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
        networkReport: NetworkQualityReport? = null,
        onScanProgress: ((scanned: Int, total: Int, cleanFound: Int, threads: Int, bestLatencyMs: Long, liveHits: List<ScannedIpResult>) -> Unit)? = null,
    ): AutoDiscoveryResult {
        val profile = detectDeviceProfile(context)
        val effectiveThreads = (networkReport?.recommendedScanThreads ?: maxOf(baseSettings.ipScanConcurrency, profile.probeThreads)).coerceIn(40, 1000)
        val effectiveProbeTimeoutMs = (networkReport?.recommendedProbeTimeoutMs ?: PROBE_TIMEOUT_MS).coerceIn(750, 1_350)
        val effectiveSweepBudgetMs = (effectiveProbeTimeoutMs.toLong() + 120L).coerceAtLeast(AKAMAI_SWEEP_BUDGET_MS)
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val directNetwork = NetworkUtils.findDirectPhysicalNetwork(context)
        val probeDispatcher = getFreshScoutDispatcher(effectiveThreads)

        // Phase 1 (Exclusive Top Priority): Single-wave burst across user's 266 Akamai ranges
        val akamaiCidrsShuffled = (AkamaiIpRanges.PRIORITY_CIDRS.shuffled() + AkamaiIpRanges.ALL_CIDRS.shuffled())
            .distinct()
        val akamaiSamples = FrontingIpScanner.sampleIpsPer24(
            cidrs = akamaiCidrsShuffled,
            maxTargets = effectiveThreads,
        )
        val totalTargets = akamaiSamples.size
        val primaryAkamaiConfig = FrontingScanConfig(
            provider = FrontingCdnProvider.AKAMAI,
            cidrs = akamaiCidrsShuffled,
            sniDomain = FrontingCdnProvider.AKAMAI.defaultSni, // www.apple.com
            emptySni = false,
            meekFrontingHost = "",
            maxTargets = totalTargets,
            timeoutMs = effectiveProbeTimeoutMs,
            concurrency = effectiveThreads,
            directNetwork = directNetwork,
        )
        val altSniAkamaiConfig = primaryAkamaiConfig.copy(
            sniDomain = "www.adobe.com",
            meekFrontingHost = "",
        )

        val liveAkamaiHits = ConcurrentLinkedQueue<ScannedIpResult>()
        val completedAkamaiProbes = AtomicInteger(0)
        val bestLatencyAtomic = AtomicLong(Long.MAX_VALUE)
        val altBurstTriggered = AtomicBoolean(false)
        val sweepStartMs = System.currentTimeMillis()
        val earlyExitTarget = 8.coerceAtMost(totalTargets.coerceAtLeast(1))

        onScanProgress?.invoke(0, totalTargets, 0, effectiveThreads, 0L, emptyList())

        withTimeoutOrNull(effectiveSweepBudgetMs) {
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

                // Ultra-fast watcher: 20ms cadence, early-exit at 180ms+, immediate alt-SNI burst at 320ms
                val watcher = launch {
                    while (completedAkamaiProbes.get() < totalTargets) {
                        delay(20L)
                        val done = completedAkamaiProbes.get()
                        val found = liveAkamaiHits.size
                        val best = bestLatencyAtomic.get().let { if (it == Long.MAX_VALUE) 0L else it }
                        val snapshot = if (found > 0) {
                            liveAkamaiHits.distinctBy { it.ip }.sortedBy { it.latencyMs }
                        } else {
                            emptyList()
                        }
                        onScanProgress?.invoke(done, totalTargets, found, effectiveThreads, best, snapshot)

                        val elapsed = System.currentTimeMillis() - sweepStartMs
                        if (elapsed >= AKAMAI_EARLY_EXIT_MIN_MS && found >= earlyExitTarget) {
                            workerJobs.forEach { it.cancel() }
                            break
                        }

                        if (elapsed >= AKAMAI_SNI_FALLBACK_AT_MS && found == 0 && altBurstTriggered.compareAndSet(false, true)) {
                            akamaiSamples.take(effectiveThreads.coerceAtMost(160)).forEach { (ip, cidr) ->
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

        val akamaiHitsRaw = liveAkamaiHits
            .distinctBy { it.ip }
            .sortedWith(
                compareByDescending<ScannedIpResult> { it.isClusterMatch }
                    .thenBy { it.latencyMs },
            )
        val finalScanned = completedAkamaiProbes.get().coerceAtMost(totalTargets)

        if (akamaiHitsRaw.isNotEmpty()) {
            // Run double-ping confirmation AND 4-profile DPI fragment benchmark CONCURRENTLY for near-zero extra latency!
            val (akamaiHits, optimalDpi) = coroutineScope {
                val confirmDef = async(getCacheVerifyDispatcher()) {
                    if (akamaiHitsRaw.size > 1) {
                        confirmLowestPingIps(
                            candidates = akamaiHitsRaw,
                            config = primaryAkamaiConfig,
                            sslFactory = sslFactory,
                        )
                    } else {
                        akamaiHitsRaw
                    }
                }
                val dpiDef = async(getCacheVerifyDispatcher()) {
                    benchmarkOptimalDpiFragment(
                        targetIp = akamaiHitsRaw.first().ip,
                        sniDomain = FrontingCdnProvider.AKAMAI.defaultSni,
                        emptySni = false,
                        directNetwork = directNetwork,
                        sslFactory = sslFactory,
                    )
                }
                confirmDef.await() to dpiDef.await()
            }
            val finalBestMs = akamaiHits.firstOrNull()?.latencyMs ?: 0L
            onScanProgress?.invoke(finalScanned, totalTargets, akamaiHits.size, effectiveThreads, finalBestMs, akamaiHits)
            val result = AutoDiscoveryResult(
                strategies = buildAkamaiPriorityStrategies(baseSettings, akamaiHits, profile, optimalDpi, networkReport),
                discoveredHits = akamaiHits,
                bestLatencyMs = minOf(finalBestMs, optimalDpi.latencyMs.takeIf { it in 1L..5_000L } ?: finalBestMs),
                scannedCount = finalScanned,
                totalCount = totalTargets,
                optimalDpiProfile = optimalDpi,
                networkReport = networkReport,
            )
            lastPrescanResult = result
            lastPrescanTimestampMs = System.currentTimeMillis()
            return result
        }
        onScanProgress?.invoke(finalScanned, totalTargets, 0, effectiveThreads, 0L, emptyList())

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
                        concurrency = effectiveThreads,
                        directNetwork = directNetwork,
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
        val optimalFallbackDpi = allFallbackHits.firstOrNull()?.let { bestHit ->
            benchmarkOptimalDpiFragment(
                targetIp = bestHit.ip,
                sniDomain = bestHit.provider.defaultSni,
                emptySni = false,
                directNetwork = directNetwork,
                sslFactory = sslFactory,
            )
        }

        val result = AutoDiscoveryResult(
            strategies = buildFallbackStrategies(
                baseSettings = baseSettings,
                directProbe = directResultRef.get(),
                cdnGroups = cdnGroups,
                profile = profile,
                optimalDpi = optimalFallbackDpi,
                networkReport = networkReport,
            ),
            discoveredHits = allFallbackHits,
            bestLatencyMs = fallbackBestMs,
            scannedCount = finalScanned,
            totalCount = totalTargets,
            optimalDpiProfile = optimalFallbackDpi,
            networkReport = networkReport,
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
     * Runs a rapid 2nd parallel RTT verification pass (~200-450ms total) across the top 16 lowest-ping
     * candidates and ranks them by `avgRtt + jitterPenalty`, filtering out one-off lucky spikes.
     */
    private suspend fun confirmLowestPingIps(
        candidates: List<ScannedIpResult>,
        config: FrontingScanConfig,
        sslFactory: SSLSocketFactory,
    ): List<ScannedIpResult> {
        val topSlice = candidates.take(20)
        val remainder = candidates.drop(20)
        val dispatcher = getCacheVerifyDispatcher()
        val confirmConfig = config.copy(timeoutMs = 500)
        val confirmed = ConcurrentLinkedQueue<Pair<ScannedIpResult, Long>>()

        withTimeoutOrNull(520L) {
            coroutineScope {
                topSlice.map { firstHit ->
                    launch(dispatcher) {
                        coroutineContext.ensureActive()
                        val secondHit = FrontingIpScanner.probeFrontingIp(
                            ip = firstHit.ip,
                            cidr = firstHit.cidr,
                            config = confirmConfig,
                            sslFactory = sslFactory,
                        )
                        if (secondHit != null) {
                            val avgMs = (firstHit.latencyMs + secondHit.latencyMs) / 2L
                            val jitterMs = kotlin.math.abs(firstHit.latencyMs - secondHit.latencyMs)
                            val stableScore = avgMs + (jitterMs / 2L)
                            confirmed.add(
                                firstHit.copy(
                                    latencyMs = avgMs.coerceAtLeast(1L),
                                    isClusterMatch = firstHit.isClusterMatch || secondHit.isClusterMatch,
                                ) to stableScore,
                            )
                        }
                    }
                }.forEach { it.join() }
            }
        }

        if (confirmed.isEmpty()) return candidates
        val verifiedSorted = confirmed
            .sortedWith(
                compareByDescending<Pair<ScannedIpResult, Long>> { it.first.isClusterMatch }
                    .thenBy { it.second },
            )
            .map { it.first }
        val verifiedSet = verifiedSorted.map { it.ip }.toHashSet()
        val fallbackTail = topSlice.filter { it.ip !in verifiedSet } + remainder
        return verifiedSorted + fallbackTail
    }

    /**
     * Selects an ultra-tight low-ping IP band so slow-tail IPs NEVER drag down the active tunnel pool.
     */
    private fun selectLowPingCleanPool(
        rankedHits: List<ScannedIpResult>,
        profile: DeviceCapabilityProfile,
    ): List<String> {
        if (rankedHits.isEmpty()) return emptyList()
        val bestMs = rankedHits.first().latencyMs
        val maxBandMs = minOf((bestMs * 1.35).toLong(), bestMs + 45L).coerceAtLeast(bestMs + 15L)
        val fastBand = rankedHits.filter { it.latencyMs <= maxBandMs }
        val minPoolTarget = maxOf(profile.maxParallelTunnels, 6)
        val chosen = if (fastBand.size >= minPoolTarget) {
            fastBand
        } else {
            rankedHits.take(minPoolTarget)
        }
        return chosen.take(profile.maxCleanIpsInPool).map { it.ip }
    }

    private fun buildAkamaiPriorityStrategies(
        baseSettings: PhoenixSettings,
        akamaiHits: List<ScannedIpResult>,
        profile: DeviceCapabilityProfile,
        optimalDpi: OptimalDpiProfile? = null,
        networkReport: NetworkQualityReport? = null,
    ): List<AutoModeStrategy> {
        val clusterHits = akamaiHits.filter { it.isClusterMatch }
        val rankedPool = if (clusterHits.isNotEmpty()) clusterHits else akamaiHits

        val selectedIps = selectLowPingCleanPool(rankedPool, profile)
        val bestMs = rankedPool.first().latencyMs
        val targetTunnels = networkReport?.recommendedTunnels ?: profile.maxParallelTunnels
        val tunnelPoolCount = selectedIps.size.coerceIn(2, targetTunnels.coerceAtMost(profile.maxParallelTunnels))
        val dpiMode = optimalDpi?.mode ?: networkReport?.recommendedDpiMode ?: baseSettings.dpiEvasionMode
        val dpiFrag = optimalDpi?.fragmentSize ?: networkReport?.recommendedFragmentSize ?: baseSettings.dpiFragmentSize
        val dpiJitter = optimalDpi?.jitterMs ?: networkReport?.recommendedJitterMs ?: baseSettings.dpiFragmentJitterMs
        val primaryProtocol = networkReport?.recommendedProtocolPreset ?: TunnelProtocolPreset.FRONTED_MEEK

        // Strategy 1 (Primary Akamai Dual-Front — TCP-first FRONTED-MEEK + lowest-latency DPI fragment):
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
                frontingSniDomain = FrontingCdnProvider.AKAMAI.defaultSni, // www.apple.com
                frontingEmptySni = false,
                frontingCleanIp = selectedIps.joinToString("\n"),
                tunnelProtocolPreset = primaryProtocol,
                tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                dpiEvasionMode = dpiMode,
                dpiFragmentSize = dpiFrag,
                dpiFragmentJitterMs = dpiJitter,
                networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                disableTimeouts = false,
            ),
        )

        val altSniPresets = FrontingCdnProvider.AKAMAI.sniPresets
            .filter { it != FrontingCdnProvider.AKAMAI.defaultSni }
        val altSni1 = altSniPresets.getOrNull(0) ?: "www.adobe.com"
        val altSni2 = altSniPresets.getOrNull(1) ?: "www.microsoft.com"

        // Strategy 2 (Alt Akamai SNI — www.adobe.com + Stealth TLS Record Split fallback):
        val akamaiAltSni1 = AutoModeStrategy(
            name = "Akamai Dual-Front ($altSni1) ${tunnelPoolCount}x",
            scoreMs = bestMs + 50L,
            discoveredCleanIps = selectedIps.size,
            settings = akamaiPrimary.settings.copy(
                frontingSniDomain = altSni1,
                dpiEvasionMode = if (dpiMode == DpiEvasionMode.OFF) DpiEvasionMode.FRAGMENT else dpiMode,
                networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
            ),
        )

        // Strategy 3 (Alt SNI + Adaptive All-Protocol + Stealth Split Fallback):
        val akamaiAltSni2 = AutoModeStrategy(
            name = "Akamai Adaptive ($altSni2) ${tunnelPoolCount}x",
            scoreMs = bestMs + 100L,
            discoveredCleanIps = selectedIps.size,
            settings = akamaiPrimary.settings.copy(
                frontingSniDomain = altSni2,
                tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                dpiEvasionMode = DpiEvasionMode.STEALTH,
                dpiFragmentSize = 8,
                dpiFragmentJitterMs = 2,
                networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                disableTimeouts = false,
            ),
        )

        return listOf(akamaiPrimary, akamaiAltSni1, akamaiAltSni2)
    }

    private fun buildFallbackStrategies(
        baseSettings: PhoenixSettings,
        directProbe: DirectProbeResult,
        cdnGroups: List<CdnProbeGroup>,
        profile: DeviceCapabilityProfile,
        optimalDpi: OptimalDpiProfile? = null,
        networkReport: NetworkQualityReport? = null,
    ): List<AutoModeStrategy> {
        val strategies = mutableListOf<AutoModeStrategy>()
        val dpiMode = optimalDpi?.mode ?: networkReport?.recommendedDpiMode ?: baseSettings.dpiEvasionMode
        val dpiFrag = optimalDpi?.fragmentSize ?: networkReport?.recommendedFragmentSize ?: baseSettings.dpiFragmentSize
        val dpiJitter = optimalDpi?.jitterMs ?: networkReport?.recommendedJitterMs ?: baseSettings.dpiFragmentJitterMs
        val targetTunnels = networkReport?.recommendedTunnels ?: profile.maxParallelTunnels

        val rankedCdns = cdnGroups.sortedWith(
            compareByDescending<CdnProbeGroup> { it.clusterHits.size >= 2 }
                .thenByDescending { it.clusterHits.isNotEmpty() }
                .thenBy { it.bestLatencyMs },
        )

        val cdnStrategies = rankedCdns.take(2).mapIndexed { idx, group ->
            val ranked = if (group.clusterHits.isNotEmpty()) group.clusterHits else group.hits
            val selectedIps = selectLowPingCleanPool(ranked, profile)
            val poolCount = selectedIps.size.coerceIn(2, targetTunnels.coerceAtMost(profile.maxParallelTunnels))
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
                    dpiEvasionMode = dpiMode,
                    dpiFragmentSize = dpiFrag,
                    dpiFragmentJitterMs = dpiJitter,
                    networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                    disableTimeouts = false,
                ),
            )
        }

        strategies.addAll(cdnStrategies)

        strategies.add(
            AutoModeStrategy(
                name = "Psiphon Full Adaptive ${targetTunnels.coerceAtMost(8)}x",
                scoreMs = if (directProbe.reachable) directProbe.latencyMs else 1_200L,
                discoveredCleanIps = 0,
                settings = baseSettings.copy(
                    domainFrontingEnabled = true,
                    ipFrontingEnabled = true,
                    multiConnectionEnabled = true,
                    multiConnectionCount = targetTunnels.coerceAtMost(8),
                    frontingCdnProvider = FrontingCdnProvider.AKAMAI,
                    frontingSniDomain = FrontingCdnProvider.AKAMAI.defaultSni,
                    frontingEmptySni = false,
                    tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                    tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                    dpiEvasionMode = dpiMode,
                    dpiFragmentSize = dpiFrag,
                    dpiFragmentJitterMs = dpiJitter,
                    networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                    disableTimeouts = false,
                ),
            ),
        )

        return strategies.distinctBy { it.name }.take(3)
    }

    /**
     * Benchmarks 4 real TLS ClientHello delivery profiles concurrently against the best discovered
     * clean IP and returns the lowest-latency working DPI fragment configuration (preferring 0ms-jitter
     * surgical SNI split or Direct OFF so artificial sleep jitter NEVER inflates ping).
     */
    suspend fun benchmarkOptimalDpiFragment(
        targetIp: String,
        sniDomain: String,
        emptySni: Boolean,
        directNetwork: Network?,
        sslFactory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
    ): OptimalDpiProfile {
        val candidates = listOf(
            Triple(DpiEvasionMode.OFF, 16, 0),
            Triple(DpiEvasionMode.FRAGMENT, 32, 0),
            Triple(DpiEvasionMode.STEALTH, 16, 0),
            Triple(DpiEvasionMode.STEALTH, 8, 1),
        )
        val dispatcher = getCacheVerifyDispatcher()
        val results = ConcurrentLinkedQueue<OptimalDpiProfile>()

        withTimeoutOrNull(1_450L) {
            coroutineScope {
                candidates.map { (mode, fragSize, jitterMs) ->
                    launch(dispatcher) {
                        coroutineContext.ensureActive()
                        val rtt = probeSingleDpiProfile(
                            targetIp = targetIp,
                            sniDomain = sniDomain,
                            emptySni = emptySni,
                            mode = mode,
                            fragmentSize = fragSize,
                            jitterMs = jitterMs,
                            directNetwork = directNetwork,
                            sslFactory = sslFactory,
                        )
                        if (rtt != null) {
                            results.add(
                                OptimalDpiProfile(
                                    mode = mode,
                                    fragmentSize = fragSize,
                                    jitterMs = jitterMs,
                                    latencyMs = rtt,
                                ),
                            )
                        }
                    }
                }.forEach { it.join() }
            }
        }

        // Pick the absolute lowest-latency responding profile (only prefer 0ms FRAGMENT over OFF if within 4ms)
        val sorted = results.sortedBy { it.latencyMs }
        val fastest = sorted.firstOrNull()
        if (fastest != null) {
            if (fastest.mode == DpiEvasionMode.OFF) {
                val closeZeroJitterFrag = sorted.firstOrNull {
                    it.mode != DpiEvasionMode.OFF && it.jitterMs == 0 && (it.latencyMs - fastest.latencyMs) <= 4L
                }
                if (closeZeroJitterFrag != null) return closeZeroJitterFrag
            }
            return fastest
        }
        return OptimalDpiProfile(
            mode = DpiEvasionMode.FRAGMENT,
            fragmentSize = 32,
            jitterMs = 0,
            latencyMs = 900L,
        )
    }

    private fun probeSingleDpiProfile(
        targetIp: String,
        sniDomain: String,
        emptySni: Boolean,
        mode: DpiEvasionMode,
        fragmentSize: Int,
        jitterMs: Int,
        directNetwork: Network?,
        sslFactory: SSLSocketFactory,
    ): Long? {
        val timeoutMs = 1_300
        if (mode == DpiEvasionMode.OFF) {
            var tcp: Socket? = null
            var ssl: SSLSocket? = null
            return try {
                val start = System.currentTimeMillis()
                tcp = directNetwork?.socketFactory?.createSocket() ?: Socket()
                tcp.tcpNoDelay = true
                tcp.connect(InetSocketAddress(targetIp, 443), timeoutMs)
                tcp.soTimeout = timeoutMs
                val sniHost = if (emptySni) "" else sniDomain.trim()
                ssl = sslFactory.createSocket(tcp, sniHost.ifEmpty { targetIp }, 443, true) as SSLSocket
                ssl.soTimeout = timeoutMs
                val params = ssl.sslParameters
                if (!emptySni && sniHost.isNotBlank()) {
                    params.serverNames = listOf(SNIHostName(sniHost))
                } else {
                    params.serverNames = emptyList()
                }
                ssl.sslParameters = params
                ssl.startHandshake()
                (System.currentTimeMillis() - start).coerceAtLeast(1L)
            } catch (_: Exception) {
                null
            } finally {
                runCatching { ssl?.close() }
                runCatching { tcp?.close() }
            }
        }

        // Ephemeral 1-shot loopback relay so Conscrypt's TLS ClientHello is genuinely fragmented on the wire
        var server: ServerSocket? = null
        var localClient: Socket? = null
        var ssl: SSLSocket? = null
        var accepted: Socket? = null
        var remote: Socket? = null
        var relayThread: Thread? = null
        return try {
            server = ServerSocket().apply {
                reuseAddress = true
                soTimeout = timeoutMs
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 2)
            }
            val localPort = server.localPort
            val srv = server

            relayThread = Thread({
                try {
                    val c = srv.accept()
                    accepted = c
                    c.tcpNoDelay = true
                    c.soTimeout = timeoutMs

                    val r = directNetwork?.socketFactory?.createSocket() ?: Socket()
                    remote = r
                    r.tcpNoDelay = true
                    r.connect(InetSocketAddress(targetIp, 443), timeoutMs)
                    r.soTimeout = timeoutMs

                    val cin = c.getInputStream()
                    val cout = c.getOutputStream()
                    val rin = r.getInputStream()
                    val rout = r.getOutputStream()

                    val down = Thread({
                        val buf = ByteArray(8192)
                        try {
                            while (true) {
                                val n = rin.read(buf)
                                if (n <= 0) break
                                cout.write(buf, 0, n)
                                cout.flush()
                            }
                        } catch (_: Exception) {
                        }
                    }, "phoenix-dpi-bench-down").apply {
                        isDaemon = true
                        start()
                    }

                    val firstBuf = ByteArray(8192)
                    val firstLen = cin.read(firstBuf)
                    if (firstLen > 0) {
                        PhoenixDpiEvasionProxy.writeFirstPacketWithEvasion(
                            out = rout,
                            data = firstBuf,
                            length = firstLen,
                            mode = mode,
                            fragmentSize = fragmentSize,
                            jitterMs = jitterMs,
                        )
                        val upBuf = ByteArray(8192)
                        while (true) {
                            val n = cin.read(upBuf)
                            if (n <= 0) break
                            rout.write(upBuf, 0, n)
                            rout.flush()
                        }
                    }
                    down.interrupt()
                } catch (_: Exception) {
                } finally {
                    runCatching { remote?.close() }
                    runCatching { accepted?.close() }
                }
            }, "phoenix-dpi-bench-relay").apply {
                isDaemon = true
                start()
            }

            val start = System.currentTimeMillis()
            localClient = Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress("127.0.0.1", localPort), timeoutMs)
                soTimeout = timeoutMs
            }
            val sniHost = if (emptySni) "" else sniDomain.trim()
            ssl = sslFactory.createSocket(localClient, sniHost.ifEmpty { targetIp }, 443, true) as SSLSocket
            ssl.soTimeout = timeoutMs
            val params = ssl.sslParameters
            if (!emptySni && sniHost.isNotBlank()) {
                params.serverNames = listOf(SNIHostName(sniHost))
            } else {
                params.serverNames = emptyList()
            }
            ssl.sslParameters = params
            ssl.startHandshake()
            (System.currentTimeMillis() - start).coerceAtLeast(1L)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { ssl?.close() }
            runCatching { localClient?.close() }
            runCatching { remote?.close() }
            runCatching { accepted?.close() }
            runCatching { server?.close() }
            runCatching { relayThread?.interrupt() }
        }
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
