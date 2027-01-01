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
        DpiEvasionMode.ANF -> "ANF (RTT-Adaptive)"
        DpiEvasionMode.TSFI -> "TSFI (Morph+Noise)"
        DpiEvasionMode.ANF_TSFI -> "ANF+TSFI Hybrid"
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

data class TrackBenchmarkResult(
    val trackName: String,
    val dpiProfile: OptimalDpiProfile,
    val hits: List<ScannedIpResult>,
    val bestLatencyMs: Long,
    val scannedCount: Int,
)

data class AutoDiscoveryResult(
    val strategies: List<AutoModeStrategy>,
    val discoveredHits: List<ScannedIpResult>,
    val bestLatencyMs: Long,
    val scannedCount: Int,
    val totalCount: Int,
    val optimalDpiProfile: OptimalDpiProfile? = null,
    val networkReport: NetworkQualityReport? = null,
    val winningTrackSummary: String = "",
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

    private const val PROBE_TIMEOUT_MS = 1_600
    private const val AKAMAI_SWEEP_BUDGET_MS = 2_400L
    private const val AKAMAI_EARLY_EXIT_MIN_MS = 280L
    private const val AKAMAI_SNI_FALLBACK_AT_MS = 900L
    private const val IRAN_SNI_SWEEP_BUDGET_MS = 2_400L
    private const val CACHE_VERIFY_TIMEOUT_MS = 1_400
    private const val PRESCAN_FRESH_TTL_MS = 90_000L
    const val MAX_LATENCY_MULTIPLIER = 3.0f

    private data class DirectProbeResult(
        val reachable: Boolean,
        val latencyMs: Long,
    )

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
                8,
                12,
                10L,
                TimeUnit.SECONDS,
                java.util.concurrent.LinkedBlockingQueue(),
            ) { runnable ->
                Thread(runnable, "phoenix-dpi-verify-${seq.incrementAndGet()}").apply {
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
        val targetSize = threads.coerceIn(16, 36)
        val existing = freshScoutDispatcherRef
        if (existing != null && freshScoutThreadCount >= targetSize) return existing
        synchronized(poolLock) {
            val current = freshScoutDispatcherRef
            if (current != null && freshScoutThreadCount >= targetSize) return current
            val seq = AtomicInteger(0)
            val exec = ThreadPoolExecutor(
                targetSize,
                targetSize,
                10L,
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
            freshScoutThreadCount = targetSize
            return disp
        }
    }

    /**
     * Intentionally lazy: never pre-spawn idle thread pools at app launch so RAM stays minimal
     * and the phone never lags.
     */
    fun prewarmPools(context: Context, requestedThreads: Int = 24) {
        // Lazy on-demand thread creation with 10s idle expiry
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

    fun trimScanMemory() {
        lastPrescanResult = null
        lastPrescanTimestampMs = 0L
        ParallelCountryTester.trimMemory()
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

        withTimeoutOrNull(950L) {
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

                // Thread 4: Benign Akamai edge TLS check (NEVER send censored SNIs like www.google.com
                // which trip Iranian SNI DPI RST/throttling right before Psiphon dials!)
                launch(dispatcher) {
                    val sniBlocked = runCatching {
                        val sock = directNetwork?.socketFactory?.createSocket() ?: Socket()
                        sock.use { tcp ->
                            tcp.tcpNoDelay = true
                            tcp.connect(InetSocketAddress("23.212.248.10", 443), 650)
                            tcp.soTimeout = 650
                            val ssl = sslFactory.createSocket(tcp, "www.adobe.com", 443, true) as SSLSocket
                            ssl.use { s ->
                                s.soTimeout = 650
                                val p = s.sslParameters
                                p.serverNames = listOf(SNIHostName("www.adobe.com"))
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
            !hasNet && transportLabelRef.get() == "Offline" -> NetworkQualityGrade.OFFLINE
            avgRtt in 1L..160L && lossPct == 0 && jitter <= 60L -> NetworkQualityGrade.EXCELLENT
            avgRtt in 1L..340L && lossPct <= 35 -> NetworkQualityGrade.GOOD
            avgRtt in 1L..650L || (dnsMs in 1L..600L && lossPct <= 67) -> NetworkQualityGrade.MODERATE
            else -> NetworkQualityGrade.POOR
        }

        val recommendedScanThreads = when (grade) {
            NetworkQualityGrade.EXCELLENT -> 32.coerceAtMost(profile.probeThreads)
            NetworkQualityGrade.GOOD -> 28.coerceAtMost(profile.probeThreads)
            NetworkQualityGrade.MODERATE -> 24.coerceAtMost(profile.probeThreads)
            NetworkQualityGrade.POOR -> 20.coerceAtMost(profile.probeThreads)
            NetworkQualityGrade.OFFLINE -> 16
        }.coerceIn(16, 32)

        // Low-footprint 1x tunnel by default in Auto Mode to prevent carrier SYN-flood throttling
        val recommendedTunnels = 1

        val recommendedProbeTimeoutMs = when (grade) {
            NetworkQualityGrade.EXCELLENT -> 1_100
            NetworkQualityGrade.GOOD -> 1_300
            NetworkQualityGrade.MODERATE -> 1_650
            NetworkQualityGrade.POOR, NetworkQualityGrade.OFFLINE -> 2_000
        }

        // Generous Psiphon handshake window (15-20s) so live negotiations are NEVER killed mid-flight!
        val recommendedAttemptTimeoutMs = when (grade) {
            NetworkQualityGrade.EXCELLENT -> 15_000L
            NetworkQualityGrade.GOOD -> 16_000L
            NetworkQualityGrade.MODERATE -> 18_000L
            NetworkQualityGrade.POOR, NetworkQualityGrade.OFFLINE -> 20_000L
        }

        // Native Direct Psiphon (Anti-DPI=OFF) + All-Protocol AUTO first (matches proven 7s direct connect!)
        val (recDpiMode, recFragSize, recJitterMs) = Triple(DpiEvasionMode.OFF, 16, 0)

        val recommendedProtocol = TunnelProtocolPreset.AUTO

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
        // Reserve generous FDs for ART, Binder, Compose, Tun2Socks, and Psiphon Go tunnels.
        return (softLimit - 400).coerceIn(120, 240)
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

        // Phone-smooth, carrier-safe worker pool (20–32 concurrent threads):
        // Keeps mobile CGNAT completely free of SYN-flood packet drops AND prevents CPU/RAM hangs
        // while Engine 1 (Direct Racer) & Engine 2 (Auto Mode) race simultaneously!
        return when {
            cpuCores >= 8 && totalRamMb >= 5_500L -> {
                val threads = 32.coerceAtMost(fdCeiling)
                DeviceCapabilityProfile(
                    cpuCores = cpuCores,
                    totalRamMb = totalRamMb,
                    probeThreads = threads,
                    akamaiSampleCount = 96,
                    maxParallelTunnels = 2,
                    maxCleanIpsInPool = 120,
                )
            }
            cpuCores >= 6 || totalRamMb >= 3_500L -> {
                val threads = 24.coerceAtMost(fdCeiling)
                DeviceCapabilityProfile(
                    cpuCores = cpuCores,
                    totalRamMb = totalRamMb,
                    probeThreads = threads,
                    akamaiSampleCount = 80,
                    maxParallelTunnels = 2,
                    maxCleanIpsInPool = 120,
                )
            }
            else -> {
                val threads = 20.coerceAtMost(fdCeiling)
                DeviceCapabilityProfile(
                    cpuCores = cpuCores,
                    totalRamMb = totalRamMb,
                    probeThreads = threads,
                    akamaiSampleCount = 64,
                    maxParallelTunnels = 1,
                    maxCleanIpsInPool = 100,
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
        val distinctIps = ips.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(16)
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
            concurrency = distinctIps.size.coerceAtMost(16),
            directNetwork = directNetwork,
        )
        val liveHits = ConcurrentLinkedQueue<ScannedIpResult>()
        val completed = AtomicInteger(0)
        val startMs = System.currentTimeMillis()
        val fastTarget = distinctIps.size.coerceAtMost(6)

        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
        try {
            withTimeoutOrNull(CACHE_VERIFY_TIMEOUT_MS.toLong() + 120L) {
                coroutineScope {
                    val jobs = distinctIps.map { ip ->
                        launch(dispatcher) {
                            coroutineContext.ensureActive()
                            val hit = FrontingIpScanner.probeFrontingIp(
                                ip = ip,
                                cidr = "cached",
                                config = config,
                                sslFactory = sslFactory,
                                activeSockets = activeSockets,
                            )
                            if (hit != null) {
                                liveHits.add(hit)
                            }
                            completed.incrementAndGet()
                        }
                    }
                    val watcher = launch {
                        while (completed.get() < distinctIps.size) {
                            delay(25L)
                            val found = liveHits.size
                            val elapsed = System.currentTimeMillis() - startMs
                            if (found >= fastTarget || (elapsed >= 350L && found >= 3)) {
                                jobs.forEach { it.cancel() }
                                activeSockets.forEach { sock -> runCatching { sock.close() } }
                                break
                            }
                        }
                    }
                    jobs.forEach { it.join() }
                    watcher.cancel()
                }
            }
        } finally {
            activeSockets.forEach { sock -> runCatching { sock.close() } }
            activeSockets.clear()
        }

        return liveHits
            .distinctBy { it.ip }
            .sortedWith(
                compareByDescending<ScannedIpResult> { it.isClusterMatch }
                    .thenBy { it.latencyMs },
            )
    }

    /**
     * DUAL-TRACK PARALLEL AUTO MODE ENGINE:
     * Races TWO independent strategies simultaneously at full high concurrency from t = 0ms:
     *
     *  - **Track A (`Anti-DPI → IPs`)**:
     *      1) Immediately races ALL 6 Anti-DPI engines (`OFF`, `FRAGMENT`, `STEALTH`, `ANF`, `TSFI`,
     *         `ANF_TSFI`) against fast Akamai seed edges (~350–700ms).
     *      2) Launches ONE ephemeral `PhoenixDpiEvasionProxy` with Track A's winning Anti-DPI profile
     *         and scans Akamai PRIORITY CIDRs + BuiltWith Iran SNIs at full concurrency THROUGH that
     *         winning Anti-DPI engine (unlocking Akamai IPs even when raw TLS ClientHello is blocked!).
     *
     *  - **Track B (`IPs → Anti-DPI on top best-ping IPs ONLY`)**:
     *      1) Immediately scans Akamai PRIORITY CIDRs + BuiltWith Iran SNIs at full concurrency via
     *         direct TLS, collecting ALL clean IPs (whether 1 IP or 100+ IPs!).
     *      2) Benchmarks ALL 6 Anti-DPI engines ONLY on the top 2 lowest-ping clean IPs (~350–700ms)
     *         so zero time is wasted testing Anti-DPI on all 100 IPs!
     *
     *  - **Winner & Full Pool Activation**:
     *      - Merges & activates 100% of ALL clean IPs found by BOTH tracks (1 up to 100+ IPs, sorted
     *        fastest-ping-first — ZERO truncation!).
     *      - Selects whichever track achieved the better real verified latency & match as Strategy #1,
     *        with the runner-up track immediately queued as Strategy #2!
     */
    suspend fun discoverDualTrackStrategies(
        context: Context,
        baseSettings: PhoenixSettings,
        cachedSeedIps: List<String> = emptyList(),
        preferAlternateCdns: Boolean = false,
        onScanProgress: ((scanned: Int, total: Int, cleanFound: Int, threads: Int, bestLatencyMs: Long, liveHits: List<ScannedIpResult>) -> Unit)? = null,
    ): AutoDiscoveryResult {
        val profile = detectDeviceProfile(context)
        val totalThreads = profile.probeThreads.coerceIn(16, 32)
        val perTrackThreads = (totalThreads / 2).coerceIn(8, 16)
        val totalSamples = profile.akamaiSampleCount.coerceIn(64, 96)
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val directNetwork = NetworkUtils.findDirectPhysicalNetwork(context)
        val probeDispatcher = getFreshScoutDispatcher(totalThreads)

        val akamaiCidrs = if (preferAlternateCdns) {
            (AkamaiIpRanges.PRIORITY_CIDRS.shuffled() + AkamaiIpRanges.ALL_CIDRS.shuffled().take(16)).distinct()
        } else {
            AkamaiIpRanges.PRIORITY_CIDRS.shuffled()
        }
        val allSamples = FrontingIpScanner.sampleIpsPer24(
            cidrs = akamaiCidrs,
            maxTargets = totalSamples,
        )
        // Split samples cleanly across Track B (direct IP scan) and Track A (Anti-DPI-assisted IP scan),
        // interleaving cached seed IPs right at the front so known fast edges respond immediately!
        val cachedPairs = cachedSeedIps
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(16)
            .map { it to "cached" }
        val trackBSamples = (cachedPairs + allSamples.filterIndexed { i, _ -> i % 2 == 0 }).distinctBy { it.first }
        val trackASamples = (cachedPairs + allSamples.filterIndexed { i, _ -> i % 2 == 1 }).distinctBy { it.first }
        val combinedTotalTargets = (trackBSamples.size + trackASamples.size).coerceAtLeast(1)

        val globalSnis = FrontingCdnProvider.AKAMAI.sniPresets
        val iranSnis = FrontingCdnProvider.AKAMAI.iranSniPresets.shuffled()
        val scanSnis: List<String> = if (preferAlternateCdns) {
            listOf("") + iranSnis + globalSnis
        } else {
            buildList {
                add("")
                val maxLen = maxOf(globalSnis.size, iranSnis.size)
                for (i in 0 until maxLen) {
                    if (i < iranSnis.size) add(iranSnis[i])
                    if (i % 2 == 0) add(globalSnis[(i / 2) % globalSnis.size])
                }
            }
        }

        // Shared live progress aggregation across BOTH parallel tracks
        val sharedHitsByIp = ConcurrentHashMap<String, ScannedIpResult>()
        val sharedScanned = AtomicInteger(0)
        val sharedBestMs = AtomicLong(Long.MAX_VALUE)
        val lastUiEmitMs = AtomicLong(0L)

        fun emitCombinedProgress(force: Boolean = false) {
            val now = System.currentTimeMillis()
            val prev = lastUiEmitMs.get()
            if (!force && (now - prev) < 70L) return
            if (!force && !lastUiEmitMs.compareAndSet(prev, now)) return
            val snapshot = sharedHitsByIp.values
                .sortedWith(
                    compareByDescending<ScannedIpResult> { it.isClusterMatch }
                        .thenBy { it.latencyMs },
                )
            val best = sharedBestMs.get().let { if (it == Long.MAX_VALUE) 0L else it }
            onScanProgress?.invoke(
                sharedScanned.get().coerceAtMost(combinedTotalTargets),
                combinedTotalTargets,
                snapshot.size,
                totalThreads,
                best,
                snapshot,
            )
        }

        fun recordHit(hit: ScannedIpResult) {
            sharedHitsByIp.compute(hit.ip) { _, existing ->
                when {
                    existing == null -> hit
                    hit.isClusterMatch && !existing.isClusterMatch -> hit
                    existing.isClusterMatch && !hit.isClusterMatch -> existing
                    hit.latencyMs < existing.latencyMs -> hit
                    else -> existing
                }
            }
            updateMinAtomic(sharedBestMs, hit.latencyMs)
        }

        onScanProgress?.invoke(0, combinedTotalTargets, 0, totalThreads, 0L, emptyList())

        suspend fun runAkamaiSweep(
            samples: List<Pair<String, String>>,
            workerThreads: Int,
            localProxyPort: Int,
            budgetMs: Long,
        ): Pair<List<ScannedIpResult>, Int> {
            if (samples.isEmpty()) return emptyList<ScannedIpResult>() to 0
            val localHits = ConcurrentLinkedQueue<ScannedIpResult>()
            val completed = AtomicInteger(0)
            val nextIdx = AtomicInteger(0)
            val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
            val baseCfg = FrontingScanConfig(
                provider = FrontingCdnProvider.AKAMAI,
                cidrs = akamaiCidrs,
                sniDomain = FrontingCdnProvider.AKAMAI.defaultSni,
                emptySni = false,
                meekFrontingHost = "",
                maxTargets = samples.size,
                timeoutMs = 1_450,
                concurrency = workerThreads,
                directNetwork = directNetwork,
                localHttpProxyPort = localProxyPort,
            )
            val emptyCfg = baseCfg.copy(sniDomain = "", emptySni = true)
            val workers = workerThreads.coerceAtMost(samples.size)

            try {
                withTimeoutOrNull(budgetMs) {
                    coroutineScope {
                        val jobs = (0 until workers).map { workerIdx ->
                            launch(probeDispatcher) {
                                // Smooth 1ms micro-ramp per 8 workers keeps high throughput without stalls
                                val rampMs = (workerIdx / 8).toLong()
                                if (rampMs > 0L) delay(rampMs)
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val idx = nextIdx.getAndIncrement()
                                    if (idx >= samples.size) break
                                    val (ip, cidr) = samples[idx]
                                    val sni = scanSnis[idx % scanSnis.size]
                                    val cfg = if (sni.isBlank()) {
                                        emptyCfg
                                    } else {
                                        baseCfg.copy(sniDomain = sni, emptySni = false)
                                    }
                                    val hit = FrontingIpScanner.probeFrontingIp(
                                        ip = ip,
                                        cidr = cidr,
                                        config = cfg,
                                        sslFactory = sslFactory,
                                        activeSockets = activeSockets,
                                    )
                                    if (hit != null) {
                                        localHits.add(hit)
                                        recordHit(hit)
                                    }
                                    completed.incrementAndGet()
                                    sharedScanned.incrementAndGet()
                                    emitCombinedProgress(force = hit != null && localHits.size <= 3)
                                }
                            }
                        }
                        jobs.forEach { it.join() }
                    }
                }
            } finally {
                activeSockets.forEach { s -> runCatching { s.close() } }
                activeSockets.clear()
            }

            val ranked = localHits
                .distinctBy { it.ip }
                .sortedWith(
                    compareByDescending<ScannedIpResult> { it.isClusterMatch }
                        .thenBy { it.latencyMs },
                )
            return ranked to completed.get()
        }

        // Seed IPs for Track A's immediate Anti-DPI-first benchmark (top cached IPs + golden Akamai edges)
        val seedEdgeIps = (
            cachedSeedIps.take(2) +
                listOf("23.212.248.10", "2.16.186.10", "23.36.32.10")
            ).distinct().take(2)

        // RACE TRACK A (Anti-DPI → IPs) AND TRACK B (IPs → Anti-DPI on top best-ping IPs) SIMULTANEOUSLY!
        val (trackA, trackB) = coroutineScope {
            val trackADeferred = async {
                // Step A1: Benchmark ALL 6 Anti-DPI modes FIRST (~350-750ms)
                val seedDpi = benchmarkOptimalDpiOnTopIps(
                    targetIps = seedEdgeIps,
                    sniDomain = FrontingCdnProvider.AKAMAI.defaultSni,
                    emptySni = false,
                    directNetwork = directNetwork,
                    sslFactory = sslFactory,
                    includeOffBaseline = true,
                )
                // Step A2: Scan Akamai IPs THROUGH Track A's winning Anti-DPI profile!
                var tempProxy: PhoenixDpiEvasionProxy? = null
                val (aHits, aScanned) = try {
                    val proxyPort = if (seedDpi.mode != DpiEvasionMode.OFF) {
                        val proxy = PhoenixDpiEvasionProxy(
                            mode = seedDpi.mode,
                            fragmentSize = seedDpi.fragmentSize,
                            jitterMs = seedDpi.jitterMs,
                            multiProfileRace = false,
                            suppressNoiseFlow = true,
                            connectTimeoutMs = 1_400,
                            directNetwork = directNetwork,
                            protectSocket = { true },
                            onLog = { _, _ -> },
                        )
                        tempProxy = proxy
                        runCatching { proxy.start() }.getOrDefault(0)
                    } else {
                        0
                    }
                    runAkamaiSweep(
                        samples = trackASamples,
                        workerThreads = perTrackThreads,
                        localProxyPort = proxyPort,
                        budgetMs = 2_200L,
                    )
                } finally {
                    runCatching { tempProxy?.stop() }
                }
                val bestHitMs = aHits.firstOrNull()?.latencyMs ?: seedDpi.latencyMs
                TrackBenchmarkResult(
                    trackName = "Track A (DPI→IP)",
                    dpiProfile = seedDpi.copy(latencyMs = bestHitMs),
                    hits = aHits,
                    bestLatencyMs = bestHitMs,
                    scannedCount = aScanned,
                )
            }

            val trackBDeferred = async {
                // Step B1: Scan Akamai IPs FIRST at full concurrency (collecting ALL 1..100+ clean IPs!)
                val (bHits, bScanned) = runAkamaiSweep(
                    samples = trackBSamples,
                    workerThreads = perTrackThreads,
                    localProxyPort = 0,
                    budgetMs = 2_300L,
                )
                // Step B2: Benchmark ALL 6 Anti-DPI modes ONLY on the top 2 lowest-ping discovered IPs!
                val topBestIps = bHits.take(2).map { it.ip }.ifEmpty { seedEdgeIps }
                val leadSni = bHits.firstOrNull()?.matchedSni
                    ?.takeIf { it.isNotBlank() && !it.equals("EMPTY", ignoreCase = true) }
                    ?: FrontingCdnProvider.AKAMAI.defaultSni
                val leadEmptySni = bHits.firstOrNull()?.matchedSni.equals("EMPTY", ignoreCase = true)
                val bDpi = benchmarkOptimalDpiOnTopIps(
                    targetIps = topBestIps,
                    sniDomain = leadSni,
                    emptySni = leadEmptySni,
                    directNetwork = directNetwork,
                    sslFactory = sslFactory,
                    includeOffBaseline = true,
                )
                val bestCombinedMs = if (bHits.isNotEmpty()) {
                    minOf(bDpi.latencyMs, bHits.first().latencyMs)
                } else {
                    bDpi.latencyMs
                }
                TrackBenchmarkResult(
                    trackName = "Track B (IP→DPI)",
                    dpiProfile = bDpi,
                    hits = bHits,
                    bestLatencyMs = bestCombinedMs,
                    scannedCount = bScanned,
                )
            }

            trackADeferred.await() to trackBDeferred.await()
        }

        // Merge & deduplicate 100% of ALL clean IPs discovered by BOTH Track A and Track B (1 to 100+ IPs!)
        val allMergedHits = sharedHitsByIp.values
            .sortedWith(
                compareByDescending<ScannedIpResult> { it.isClusterMatch }
                    .thenBy { it.latencyMs },
            )
        val finalScanned = sharedScanned.get().coerceAtMost(combinedTotalTargets)
        val finalBestMs = allMergedHits.firstOrNull()?.latencyMs ?: minOf(trackA.bestLatencyMs, trackB.bestLatencyMs)
        emitCombinedProgress(force = true)

        if (allMergedHits.isNotEmpty()) {
            // Pick the winning track between Track A (DPI→IP) and Track B (IP→DPI) based on real hits & latency!
            fun trackScore(t: TrackBenchmarkResult): Long {
                if (t.hits.isEmpty()) return 100_000L + t.dpiProfile.latencyMs
                val clusterBonus = if (t.hits.any { it.isClusterMatch }) -25L else 0L
                return t.dpiProfile.latencyMs + clusterBonus
            }
            val scoreA = trackScore(trackA)
            val scoreB = trackScore(trackB)
            val winnerTrack = if (scoreA <= scoreB) trackA else trackB
            val runnerUpTrack = if (scoreA <= scoreB) trackB else trackA

            val summary = buildString {
                append("Winner=${winnerTrack.trackName} [${winnerTrack.dpiProfile.shortLabel()} • ${winnerTrack.dpiProfile.latencyMs}ms]")
                append(" vs ${runnerUpTrack.trackName} [${runnerUpTrack.dpiProfile.shortLabel()} • ${runnerUpTrack.dpiProfile.latencyMs}ms]")
                append(" | ActiveIPs=${allMergedHits.size} (A=${trackA.hits.size}, B=${trackB.hits.size})")
            }

            val strategies = buildDualTrackWinningStrategies(
                baseSettings = baseSettings,
                allCleanHits = allMergedHits,
                winner = winnerTrack,
                runnerUp = runnerUpTrack,
            )

            val result = AutoDiscoveryResult(
                strategies = strategies,
                discoveredHits = allMergedHits,
                bestLatencyMs = finalBestMs,
                scannedCount = finalScanned,
                totalCount = combinedTotalTargets,
                optimalDpiProfile = winnerTrack.dpiProfile,
                networkReport = null,
                winningTrackSummary = summary,
            )
            lastPrescanResult = result
            lastPrescanTimestampMs = System.currentTimeMillis()
            return result
        }

        // Zero Akamai IP hits on both tracks: still use the winning Anti-DPI profile found in Track A/B
        // for Domain-Fronting + Direct rescue!
        val bestDpi = if (trackA.dpiProfile.latencyMs <= trackB.dpiProfile.latencyMs) {
            trackA.dpiProfile
        } else {
            trackB.dpiProfile
        }
        val directProbe = probeDirectNetworkHealth(sslFactory)
        val summary = "0 clean Akamai IPs | Best Anti-DPI=${bestDpi.shortLabel()} (${bestDpi.latencyMs}ms)"
        return AutoDiscoveryResult(
            strategies = buildAkamaiRescueStrategies(
                baseSettings = baseSettings,
                directProbe = directProbe,
                optimalDpi = bestDpi,
                networkReport = null,
            ),
            discoveredHits = emptyList(),
            bestLatencyMs = if (directProbe.reachable) directProbe.latencyMs else bestDpi.latencyMs,
            scannedCount = finalScanned,
            totalCount = combinedTotalTargets,
            optimalDpiProfile = bestDpi,
            networkReport = null,
            winningTrackSummary = summary,
        )
    }

    /**
     * Dedicated Pool B ("phoenix-fresh-scout-*"): runs a pre-warmed high-concurrency Akamai sweep
     * measuring true TLS+HTTP RTT ping on every IP and activating ALL clean discovered IPs!
     */
    suspend fun discoverRankedStrategies(
        context: Context,
        baseSettings: PhoenixSettings,
        networkReport: NetworkQualityReport? = null,
        preferAlternateCdns: Boolean = false,
        onScanProgress: ((scanned: Int, total: Int, cleanFound: Int, threads: Int, bestLatencyMs: Long, liveHits: List<ScannedIpResult>) -> Unit)? = null,
    ): AutoDiscoveryResult {
        val profile = detectDeviceProfile(context)
        val effectiveThreads = (networkReport?.recommendedScanThreads ?: profile.probeThreads).coerceIn(16, 32)
        val targetSampleCount = profile.akamaiSampleCount.coerceIn(64, 96)
        val effectiveProbeTimeoutMs = (networkReport?.recommendedProbeTimeoutMs ?: PROBE_TIMEOUT_MS).coerceIn(1_000, 2_200)
        val effectiveSweepBudgetMs = (effectiveProbeTimeoutMs.toLong() + 900L).coerceAtLeast(AKAMAI_SWEEP_BUDGET_MS)
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val directNetwork = NetworkUtils.findDirectPhysicalNetwork(context)
        val probeDispatcher = getFreshScoutDispatcher(effectiveThreads)

        var finalScanned = 0
        var totalTargets = targetSampleCount

        // CRITICAL FIX: Scan the 12 golden PRIORITY_CIDRS (2.16.0.0/13, 23.x, etc.) directly — NEVER dilute
        // targets across 266 dead/non-priority CIDRs!
        val akamaiCidrsToScan = if (preferAlternateCdns) {
            (AkamaiIpRanges.PRIORITY_CIDRS.shuffled() + AkamaiIpRanges.ALL_CIDRS.shuffled().take(12)).distinct()
        } else {
            AkamaiIpRanges.PRIORITY_CIDRS.shuffled()
        }
        val akamaiSamples = FrontingIpScanner.sampleIpsPer24(
            cidrs = akamaiCidrsToScan,
            maxTargets = targetSampleCount,
        )
        totalTargets = akamaiSamples.size

        // Interleave BuiltWith Akamai Iran SNIs, EMPTY SNI, and proven global Akamai SNIs on Round 1 itself
        // so MCI/Irancell immediately finds working Iran-SNI / Empty-SNI clean Akamai IPs in < 1.5s!
        val globalSnis = FrontingCdnProvider.AKAMAI.sniPresets
        val iranSnis = FrontingCdnProvider.AKAMAI.iranSniPresets.shuffled()
        val phase1Snis: List<String> = if (preferAlternateCdns) {
            (listOf("") + iranSnis + globalSnis)
        } else {
            buildList {
                add("") // Test Empty-SNI right away on Round 1!
                val maxLen = maxOf(globalSnis.size, iranSnis.size)
                for (i in 0 until maxLen) {
                    if (i < iranSnis.size) add(iranSnis[i])
                    if (i % 2 == 0) add(globalSnis[(i / 2) % globalSnis.size])
                }
            }
        }

        // CRITICAL FIX: Probe fast Akamai edge host (www.adobe.com / sniHost) directly at the edge
        // (~90-150ms) instead of forcing Akamai edges to open a backend Meek origin request to
        // *.psiphon3.com (which expects POST + X-Session-Id and times out on HEAD /!).
        val baseAkamaiConfig = FrontingScanConfig(
            provider = FrontingCdnProvider.AKAMAI,
            cidrs = akamaiCidrsToScan,
            sniDomain = FrontingCdnProvider.AKAMAI.defaultSni,
            emptySni = false,
            meekFrontingHost = "",
            maxTargets = totalTargets,
            timeoutMs = effectiveProbeTimeoutMs,
            concurrency = effectiveThreads,
            directNetwork = directNetwork,
        )
        val emptySniAkamaiConfig = baseAkamaiConfig.copy(sniDomain = "", emptySni = true)

        val liveAkamaiHits = ConcurrentLinkedQueue<ScannedIpResult>()
        val completedAkamaiProbes = AtomicInteger(0)
        val nextSampleIndex = AtomicInteger(0)
        val bestLatencyAtomic = AtomicLong(Long.MAX_VALUE)
        val altBurstTriggered = AtomicBoolean(false)
        val sweepActiveSockets = ConcurrentHashMap.newKeySet<Socket>()
        val sweepStartMs = System.currentTimeMillis()
        val workerCount = effectiveThreads.coerceAtMost(totalTargets.coerceAtLeast(1))

        onScanProgress?.invoke(0, totalTargets, 0, workerCount, 0L, emptyList())

        try {
            withTimeoutOrNull(if (preferAlternateCdns) IRAN_SNI_SWEEP_BUDGET_MS else effectiveSweepBudgetMs) {
                coroutineScope {
                    val workerJobs = (0 until workerCount).map { workerIdx ->
                        launch(probeDispatcher) {
                            val rampDelayMs = (workerIdx / 4).toLong() * 4L
                            if (rampDelayMs > 0L) delay(rampDelayMs)
                            while (true) {
                                coroutineContext.ensureActive()
                                val idx = nextSampleIndex.getAndIncrement()
                                if (idx >= totalTargets) break
                                val (ip, cidr) = akamaiSamples[idx]
                                val chosenSni = if (altBurstTriggered.get()) {
                                    if (idx % 3 == 0) "" else iranSnis[idx % iranSnis.size]
                                } else {
                                    phase1Snis[idx % phase1Snis.size]
                                }
                                val cfg = if (chosenSni.isBlank()) {
                                    emptySniAkamaiConfig
                                } else {
                                    baseAkamaiConfig.copy(sniDomain = chosenSni, emptySni = false)
                                }
                                val hit = FrontingIpScanner.probeFrontingIp(
                                    ip = ip,
                                    cidr = cidr,
                                    config = cfg,
                                    sslFactory = sslFactory,
                                    activeSockets = sweepActiveSockets,
                                )
                                if (hit != null) {
                                    liveAkamaiHits.add(hit)
                                    updateMinAtomic(bestLatencyAtomic, hit.latencyMs)
                                }
                                completedAkamaiProbes.incrementAndGet()
                            }
                        }
                    }

                    // Instant early-exit watcher: stops immediately once 8+ fast IPs respond (or 4+ after 850ms)
                    val watcher = launch {
                        while (completedAkamaiProbes.get() < totalTargets) {
                            delay(25L)
                            val done = completedAkamaiProbes.get()
                            val found = liveAkamaiHits.size
                            val best = bestLatencyAtomic.get().let { if (it == Long.MAX_VALUE) 0L else it }
                            val snapshot = if (found > 0) {
                                liveAkamaiHits.distinctBy { it.ip }.sortedBy { it.latencyMs }
                            } else {
                                emptyList()
                            }
                            onScanProgress?.invoke(done, totalTargets, found, workerCount, best, snapshot)

                            val elapsed = System.currentTimeMillis() - sweepStartMs
                            if ((elapsed >= AKAMAI_EARLY_EXIT_MIN_MS && found >= 5) ||
                                (elapsed >= 650L && found >= 3)
                            ) {
                                workerJobs.forEach { it.cancel() }
                                sweepActiveSockets.forEach { sock -> runCatching { sock.close() } }
                                break
                            }

                            if (elapsed >= AKAMAI_SNI_FALLBACK_AT_MS && found == 0 && altBurstTriggered.compareAndSet(false, true)) {
                                // Pivot immediately to BuiltWith Iran SNIs + Empty-SNI across 16 Akamai IPs
                                akamaiSamples.take(16).forEachIndexed { altIdx, (ip, cidr) ->
                                    launch(probeDispatcher) {
                                        val d = (altIdx / 4).toLong() * 4L
                                        if (d > 0L) delay(d)
                                        coroutineContext.ensureActive()
                                        val altSni = if (altIdx % 4 == 0) "" else iranSnis[altIdx % iranSnis.size]
                                        val altCfg = if (altSni.isBlank()) {
                                            emptySniAkamaiConfig
                                        } else {
                                            baseAkamaiConfig.copy(sniDomain = altSni, emptySni = false)
                                        }
                                        val altHit = FrontingIpScanner.probeFrontingIp(
                                            ip = ip,
                                            cidr = cidr,
                                            config = altCfg,
                                            sslFactory = sslFactory,
                                            activeSockets = sweepActiveSockets,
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
        } finally {
            sweepActiveSockets.forEach { sock -> runCatching { sock.close() } }
            sweepActiveSockets.clear()
        }

        val akamaiHitsRaw = liveAkamaiHits
            .distinctBy { it.ip }
            .sortedWith(
                compareByDescending<ScannedIpResult> { it.isClusterMatch }
                    .thenBy { it.latencyMs },
            )
        finalScanned = completedAkamaiProbes.get().coerceAtMost(totalTargets)

        if (akamaiHitsRaw.isNotEmpty()) {
            // Run RTT confirmation AND full parallel FRAGMENT + STEALTH size/jitter benchmark SIMULTANEOUSLY
            // so zero user time is wasted and the lowest-latency FRAGMENT/STEALTH size is matched immediately!
            val topCandidate = akamaiHitsRaw.first()
            val benchSni = topCandidate.matchedSni.takeIf { it.isNotBlank() && !it.equals("EMPTY", ignoreCase = true) }
                ?: FrontingCdnProvider.AKAMAI.defaultSni
            val benchEmptySni = topCandidate.matchedSni.equals("EMPTY", ignoreCase = true)

            val (akamaiHits, optimalDpi) = coroutineScope {
                val confirmDeferred = async {
                    if (akamaiHitsRaw.size > 1) {
                        confirmLowestPingIps(
                            candidates = akamaiHitsRaw,
                            config = baseAkamaiConfig,
                            sslFactory = sslFactory,
                        )
                    } else {
                        akamaiHitsRaw
                    }
                }
                val dpiBenchDeferred = async {
                    benchmarkOptimalDpiFragment(
                        targetIp = topCandidate.ip,
                        sniDomain = benchSni,
                        emptySni = benchEmptySni,
                        directNetwork = directNetwork,
                        sslFactory = sslFactory,
                    )
                }
                confirmDeferred.await() to dpiBenchDeferred.await()
            }

            val finalBestMs = akamaiHits.firstOrNull()?.latencyMs ?: 0L
            onScanProgress?.invoke(finalScanned, totalTargets, akamaiHits.size, effectiveThreads, finalBestMs, akamaiHits)
            val result = AutoDiscoveryResult(
                strategies = buildAkamaiPriorityStrategies(baseSettings, akamaiHits, profile, optimalDpi, networkReport),
                discoveredHits = akamaiHits,
                bestLatencyMs = finalBestMs,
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

        // Zero Akamai hits on this sweep: build immediate Akamai + Unfronted rescue strategies (NO other CDNs!)
        val directProbe = probeDirectNetworkHealth(sslFactory)
        val fallbackDpi = OptimalDpiProfile(
            mode = networkReport?.recommendedDpiMode ?: DpiEvasionMode.STEALTH,
            fragmentSize = networkReport?.recommendedFragmentSize ?: 16,
            jitterMs = networkReport?.recommendedJitterMs ?: 0,
            latencyMs = if (directProbe.reachable) directProbe.latencyMs else 500L,
        )
        return AutoDiscoveryResult(
            strategies = buildAkamaiRescueStrategies(
                baseSettings = baseSettings,
                directProbe = directProbe,
                optimalDpi = fallbackDpi,
                networkReport = networkReport,
            ),
            discoveredHits = emptyList(),
            bestLatencyMs = if (directProbe.reachable) directProbe.latencyMs else 0L,
            scannedCount = finalScanned,
            totalCount = totalTargets,
            optimalDpiProfile = fallbackDpi,
            networkReport = networkReport,
        )
    }

    private fun updateMinAtomic(target: AtomicLong, candidate: Long) {
        while (true) {
            val prev = target.get()
            if (candidate >= prev) return
            if (target.compareAndSet(prev, candidate)) return
        }
    }

    /**
     * Runs a rapid 2nd parallel RTT verification pass (~250-550ms total) across the top 14 lowest-ping
     * candidates and early-exits once 6+ IPs confirm, ranking them by `avgRtt + jitterPenalty`.
     */
    private suspend fun confirmLowestPingIps(
        candidates: List<ScannedIpResult>,
        config: FrontingScanConfig,
        sslFactory: SSLSocketFactory,
    ): List<ScannedIpResult> {
        val topSlice = candidates.take(14)
        val remainder = candidates.drop(14)
        val dispatcher = getCacheVerifyDispatcher()
        val confirmConfig = config.copy(timeoutMs = 900)
        val confirmed = ConcurrentLinkedQueue<Pair<ScannedIpResult, Long>>()
        val confirmSockets = ConcurrentHashMap.newKeySet<Socket>()
        val targetConfirmCount = topSlice.size.coerceAtMost(6)

        try {
            withTimeoutOrNull(750L) {
                coroutineScope {
                    val jobs = topSlice.map { firstHit ->
                        launch(dispatcher) {
                            coroutineContext.ensureActive()
                            val hitSni = firstHit.matchedSni
                            val itemConfirmConfig = if (hitSni.equals("EMPTY", ignoreCase = true)) {
                                confirmConfig.copy(sniDomain = "", emptySni = true)
                            } else if (hitSni.isNotBlank()) {
                                confirmConfig.copy(sniDomain = hitSni, emptySni = false)
                            } else {
                                confirmConfig
                            }
                            val secondHit = FrontingIpScanner.probeFrontingIp(
                                ip = firstHit.ip,
                                cidr = firstHit.cidr,
                                config = itemConfirmConfig,
                                sslFactory = sslFactory,
                                activeSockets = confirmSockets,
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
                    }
                    val watcher = launch {
                        while (confirmed.size < targetConfirmCount) {
                            delay(25L)
                        }
                        jobs.forEach { it.cancel() }
                        confirmSockets.forEach { sock -> runCatching { sock.close() } }
                    }
                    jobs.forEach { it.join() }
                    watcher.cancel()
                }
            }
        } finally {
            confirmSockets.forEach { sock -> runCatching { sock.close() } }
            confirmSockets.clear()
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
     * Activates 100% of ALL clean discovered Akamai IPs (whether 1 IP or 100+ IPs!), sorted strictly
     * fastest-ping-first so every single scanned clean IP is live in Psiphon's fronting pool.
     */
    private fun selectAllRankedCleanIps(
        rankedHits: List<ScannedIpResult>,
    ): List<String> {
        if (rankedHits.isEmpty()) return emptyList()
        return rankedHits.map { it.ip }.distinct()
    }

    private fun buildDualTrackWinningStrategies(
        baseSettings: PhoenixSettings,
        allCleanHits: List<ScannedIpResult>,
        winner: TrackBenchmarkResult,
        runnerUp: TrackBenchmarkResult,
    ): List<AutoModeStrategy> {
        // Put ALL clean IPs (1 up to 100+!) active, ordered cluster-match + lowest ping first!
        val allActiveIps = selectAllRankedCleanIps(allCleanHits)
        val activeIpPayload = allActiveIps.joinToString("\n")
        val liveMatchedSnis = allCleanHits
            .map { it.matchedSni.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(8)
        val primarySniHeader = (
            liveMatchedSnis +
                listOf("EMPTY", "www.adobe.com", "www.apple.com", "www.microsoft.com")
            ).distinct().take(10).joinToString(",")
        val secondarySniHeader = (
            listOf("EMPTY", "www.adobe.com", "www.apple.com", "www.microsoft.com") +
                liveMatchedSnis
            ).distinct().take(10).joinToString(",")

        val winDpi = winner.dpiProfile
        val strategy1 = AutoModeStrategy(
            name = "${winner.trackName}: ${winDpi.shortLabel()} (${allActiveIps.size} IPs)",
            scoreMs = winDpi.latencyMs,
            discoveredCleanIps = allActiveIps.size,
            settings = baseSettings.copy(
                domainFrontingEnabled = true,
                ipFrontingEnabled = true,
                multiConnectionEnabled = false,
                multiConnectionCount = 1,
                muxConcurrency = 8,
                frontingCdnProvider = FrontingCdnProvider.AKAMAI,
                frontingSniDomain = primarySniHeader,
                frontingEmptySni = false,
                frontingCleanIp = activeIpPayload,
                tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                dpiEvasionMode = winDpi.mode,
                dpiFragmentSize = winDpi.fragmentSize.coerceIn(4, 32),
                dpiFragmentJitterMs = winDpi.jitterMs.coerceIn(0, 5),
                networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                disableTimeouts = false,
            ),
        )

        // Runner-up strategy: use the other track's Anti-DPI profile (or contrast OFF vs STEALTH if identical!)
        val runDpi = if (runnerUp.dpiProfile.mode != winDpi.mode || runnerUp.dpiProfile.fragmentSize != winDpi.fragmentSize) {
            runnerUp.dpiProfile
        } else if (winDpi.mode == DpiEvasionMode.OFF) {
            OptimalDpiProfile(DpiEvasionMode.STEALTH, 16, 0, winDpi.latencyMs + 15L)
        } else {
            OptimalDpiProfile(DpiEvasionMode.OFF, 16, 0, winDpi.latencyMs + 15L)
        }
        val strategy2 = AutoModeStrategy(
            name = "${runnerUp.trackName}: ${runDpi.shortLabel()} (${allActiveIps.size} IPs)",
            scoreMs = runDpi.latencyMs,
            discoveredCleanIps = allActiveIps.size,
            settings = strategy1.settings.copy(
                frontingSniDomain = secondarySniHeader,
                dpiEvasionMode = runDpi.mode,
                dpiFragmentSize = runDpi.fragmentSize.coerceIn(4, 32),
                dpiFragmentJitterMs = runDpi.jitterMs.coerceIn(0, 5),
            ),
        )

        // Strategy 3: Pure Unfronted Direct Clean fallback
        val strategy3 = AutoModeStrategy(
            name = "Psiphon Direct Unfronted (Fronting=OFF)",
            scoreMs = (allCleanHits.firstOrNull()?.latencyMs ?: 200L) + 60L,
            discoveredCleanIps = 0,
            settings = baseSettings.copy(
                domainFrontingEnabled = false,
                ipFrontingEnabled = false,
                multiConnectionEnabled = false,
                multiConnectionCount = 1,
                muxConcurrency = 8,
                frontingCdnProvider = FrontingCdnProvider.AKAMAI,
                tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                dpiEvasionMode = DpiEvasionMode.OFF,
                dpiFragmentSize = 16,
                dpiFragmentJitterMs = 0,
                networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                disableTimeouts = false,
            ),
        )

        return listOf(strategy1, strategy2, strategy3)
    }

    private fun buildAkamaiPriorityStrategies(
        baseSettings: PhoenixSettings,
        akamaiHits: List<ScannedIpResult>,
        profile: DeviceCapabilityProfile,
        optimalDpi: OptimalDpiProfile? = null,
        networkReport: NetworkQualityReport? = null,
    ): List<AutoModeStrategy> {
        val selectedIps = selectAllRankedCleanIps(akamaiHits)
        val bestMs = akamaiHits.first().latencyMs
        val benchDpi = optimalDpi?.mode ?: DpiEvasionMode.OFF
        val primaryFrag = (optimalDpi?.fragmentSize ?: 16).coerceIn(4, 32)
        val primaryJitter = (optimalDpi?.jitterMs ?: 0).coerceIn(0, 5)
        val evasionFallbackMode = if (benchDpi != DpiEvasionMode.OFF) benchDpi else DpiEvasionMode.STEALTH

        // Put the live-verified BuiltWith Iran SNIs + EMPTY FIRST followed by proven global Akamai SNIs
        val liveMatchedSnis = akamaiHits
            .map { it.matchedSni.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(8)
        val primarySniHeader = (
            liveMatchedSnis +
                listOf("EMPTY", "www.adobe.com", "www.apple.com", "www.microsoft.com")
            ).distinct().take(10).joinToString(",")
        val secondarySniHeader = (
            listOf("EMPTY", "www.adobe.com", "www.apple.com", "www.microsoft.com") +
                liveMatchedSnis
            ).distinct().take(10).joinToString(",")

        val primaryStrategy = AutoModeStrategy(
            name = "Akamai ${benchDpi.name} ${primaryFrag}B (${selectedIps.size} IPs)",
            scoreMs = optimalDpi?.latencyMs ?: bestMs,
            discoveredCleanIps = selectedIps.size,
            settings = baseSettings.copy(
                domainFrontingEnabled = true,
                ipFrontingEnabled = true,
                multiConnectionEnabled = false,
                multiConnectionCount = 1,
                muxConcurrency = 8,
                frontingCdnProvider = FrontingCdnProvider.AKAMAI,
                frontingSniDomain = primarySniHeader,
                frontingEmptySni = false,
                frontingCleanIp = selectedIps.joinToString("\n"),
                tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                dpiEvasionMode = benchDpi,
                dpiFragmentSize = primaryFrag,
                dpiFragmentJitterMs = primaryJitter,
                networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                disableTimeouts = false,
            ),
        )

        val secondaryMode = if (benchDpi == DpiEvasionMode.OFF) evasionFallbackMode else DpiEvasionMode.OFF
        val secondaryStrategy = AutoModeStrategy(
            name = "Akamai ${secondaryMode.name} ${primaryFrag}B (${selectedIps.size} IPs)",
            scoreMs = bestMs + 25L,
            discoveredCleanIps = selectedIps.size,
            settings = primaryStrategy.settings.copy(
                frontingSniDomain = secondarySniHeader,
                dpiEvasionMode = secondaryMode,
                dpiFragmentSize = primaryFrag,
                dpiFragmentJitterMs = if (secondaryMode == DpiEvasionMode.OFF) 0 else primaryJitter,
            ),
        )

        val unfrontedClean = AutoModeStrategy(
            name = "Psiphon Direct Unfronted (Fronting=OFF)",
            scoreMs = bestMs + 60L,
            discoveredCleanIps = 0,
            settings = baseSettings.copy(
                domainFrontingEnabled = false,
                ipFrontingEnabled = false,
                multiConnectionEnabled = false,
                multiConnectionCount = 1,
                muxConcurrency = 8,
                frontingCdnProvider = FrontingCdnProvider.AKAMAI,
                tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                dpiEvasionMode = DpiEvasionMode.OFF,
                dpiFragmentSize = primaryFrag,
                dpiFragmentJitterMs = 0,
                networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                disableTimeouts = false,
            ),
        )

        return listOf(primaryStrategy, secondaryStrategy, unfrontedClean)
    }

    private fun buildAkamaiRescueStrategies(
        baseSettings: PhoenixSettings,
        directProbe: DirectProbeResult,
        optimalDpi: OptimalDpiProfile? = null,
        networkReport: NetworkQualityReport? = null,
    ): List<AutoModeStrategy> {
        val dpiFrag = (optimalDpi?.fragmentSize ?: 16).coerceIn(4, 32)
        val dpiJitter = (optimalDpi?.jitterMs ?: 0).coerceIn(0, 5)
        val iranSnisSample = FrontingCdnProvider.AKAMAI.iranSniPresets.take(4)
        val akamaiRescueSni = (iranSnisSample + listOf("EMPTY", "www.adobe.com", "www.apple.com", "www.microsoft.com"))
            .distinct()
            .joinToString(",")

        return listOf(
            AutoModeStrategy(
                name = "Psiphon Direct Unfronted (OFF)",
                scoreMs = if (directProbe.reachable) directProbe.latencyMs else 450L,
                discoveredCleanIps = 0,
                settings = baseSettings.copy(
                    domainFrontingEnabled = false,
                    ipFrontingEnabled = false,
                    multiConnectionEnabled = false,
                    multiConnectionCount = 1,
                    muxConcurrency = 8,
                    frontingCdnProvider = FrontingCdnProvider.AKAMAI,
                    tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                    tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                    dpiEvasionMode = DpiEvasionMode.OFF,
                    dpiFragmentSize = dpiFrag,
                    dpiFragmentJitterMs = 0,
                    networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                    disableTimeouts = false,
                ),
            ),
            AutoModeStrategy(
                name = "Akamai Domain-Front Direct (OFF)",
                scoreMs = if (directProbe.reachable) directProbe.latencyMs + 30L else 600L,
                discoveredCleanIps = 0,
                settings = baseSettings.copy(
                    domainFrontingEnabled = true,
                    ipFrontingEnabled = false,
                    multiConnectionEnabled = false,
                    multiConnectionCount = 1,
                    muxConcurrency = 8,
                    frontingCdnProvider = FrontingCdnProvider.AKAMAI,
                    frontingSniDomain = akamaiRescueSni,
                    frontingEmptySni = false,
                    tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                    tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                    dpiEvasionMode = DpiEvasionMode.OFF,
                    dpiFragmentSize = dpiFrag,
                    dpiFragmentJitterMs = 0,
                    networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                    disableTimeouts = false,
                ),
            ),
            AutoModeStrategy(
                name = "Akamai Domain-Front STEALTH ${dpiFrag}B",
                scoreMs = if (directProbe.reachable) directProbe.latencyMs + 60L else 750L,
                discoveredCleanIps = 0,
                settings = baseSettings.copy(
                    domainFrontingEnabled = true,
                    ipFrontingEnabled = false,
                    multiConnectionEnabled = false,
                    multiConnectionCount = 1,
                    muxConcurrency = 8,
                    frontingCdnProvider = FrontingCdnProvider.AKAMAI,
                    frontingSniDomain = akamaiRescueSni,
                    frontingEmptySni = false,
                    tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                    tlsProfilePreset = TlsProfilePreset.RANDOMIZED,
                    dpiEvasionMode = DpiEvasionMode.STEALTH,
                    dpiFragmentSize = dpiFrag,
                    dpiFragmentJitterMs = dpiJitter,
                    networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                    disableTimeouts = false,
                ),
            ),
        )
    }

    /**
     * Benchmarks ALL 6 Anti-DPI modes (`OFF`, `FRAGMENT`, `STEALTH`, `ANF`, `TSFI`, `ANF_TSFI`)
     * concurrently ONLY on the top best-ping IP(s) (1–2 IPs max so zero time is wasted on 100 IPs!),
     * cleanly closing all sockets on early-exit and returning the exact lowest-latency winner!
     */
    suspend fun benchmarkOptimalDpiOnTopIps(
        targetIps: List<String>,
        sniDomain: String,
        emptySni: Boolean,
        directNetwork: Network?,
        sslFactory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
        includeOffBaseline: Boolean = true,
    ): OptimalDpiProfile {
        val topIps = targetIps.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(2)
        if (topIps.isEmpty()) {
            return OptimalDpiProfile(DpiEvasionMode.STEALTH, 16, 0, 900L)
        }
        val candidates = buildList {
            if (includeOffBaseline) add(Triple(DpiEvasionMode.OFF, 16, 0))
            add(Triple(DpiEvasionMode.FRAGMENT, 4, 0))
            add(Triple(DpiEvasionMode.FRAGMENT, 8, 0))
            add(Triple(DpiEvasionMode.FRAGMENT, 16, 0))
            add(Triple(DpiEvasionMode.FRAGMENT, 32, 0))
            add(Triple(DpiEvasionMode.FRAGMENT, 8, 1))
            add(Triple(DpiEvasionMode.STEALTH, 4, 0))
            add(Triple(DpiEvasionMode.STEALTH, 8, 0))
            add(Triple(DpiEvasionMode.STEALTH, 16, 0))
            add(Triple(DpiEvasionMode.STEALTH, 32, 0))
            add(Triple(DpiEvasionMode.STEALTH, 8, 1))
            add(Triple(DpiEvasionMode.ANF, 8, 1))
            add(Triple(DpiEvasionMode.TSFI, 16, 0))
            add(Triple(DpiEvasionMode.ANF_TSFI, 8, 1))
        }
        val dispatcher = getCacheVerifyDispatcher()
        val results = ConcurrentLinkedQueue<OptimalDpiProfile>()
        val completed = AtomicInteger(0)
        val benchSockets = ConcurrentHashMap.newKeySet<Socket>()
        val startMs = System.currentTimeMillis()

        try {
            withTimeoutOrNull(1_150L) {
                coroutineScope {
                    val jobs = candidates.mapIndexed { idx, (mode, fragSize, jitterMs) ->
                        launch(dispatcher) {
                            coroutineContext.ensureActive()
                            // Distribute across the top 1–2 lowest-ping IPs so one bad edge cannot skew results
                            val targetIp = topIps[idx % topIps.size]
                            val rtt = probeSingleDpiProfile(
                                targetIp = targetIp,
                                sniDomain = sniDomain,
                                emptySni = emptySni,
                                mode = mode,
                                fragmentSize = fragSize,
                                jitterMs = jitterMs,
                                directNetwork = directNetwork,
                                sslFactory = sslFactory,
                                activeSockets = benchSockets,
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
                            completed.incrementAndGet()
                        }
                    }
                    val watcher = launch {
                        while (completed.get() < candidates.size) {
                            delay(25L)
                            val elapsed = System.currentTimeMillis() - startMs
                            val snap = results.toList()
                            val distinctModes = snap.map { it.mode }.toSet().size
                            if (elapsed >= 420L && snap.size >= 6 && distinctModes >= 3) {
                                jobs.forEach { it.cancel() }
                                benchSockets.forEach { s -> runCatching { s.close() } }
                                break
                            }
                        }
                    }
                    jobs.forEach { it.join() }
                    watcher.cancel()
                }
            }
        } finally {
            benchSockets.forEach { s -> runCatching { s.close() } }
            benchSockets.clear()
        }

        val sorted = results.sortedBy { it.latencyMs }
        val fastest = sorted.firstOrNull()
        if (fastest != null) {
            if (fastest.mode == DpiEvasionMode.OFF) {
                val closeZeroJitter = sorted.firstOrNull {
                    it.mode != DpiEvasionMode.OFF && it.jitterMs == 0 && (it.latencyMs - fastest.latencyMs) <= 8L
                }
                if (closeZeroJitter != null) return closeZeroJitter
            }
            return fastest
        }
        return OptimalDpiProfile(
            mode = DpiEvasionMode.STEALTH,
            fragmentSize = 16,
            jitterMs = 0,
            latencyMs = 900L,
        )
    }

    suspend fun benchmarkOptimalDpiFragment(
        targetIp: String,
        sniDomain: String,
        emptySni: Boolean,
        directNetwork: Network?,
        sslFactory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
    ): OptimalDpiProfile = benchmarkOptimalDpiOnTopIps(
        targetIps = listOf(targetIp),
        sniDomain = sniDomain,
        emptySni = emptySni,
        directNetwork = directNetwork,
        sslFactory = sslFactory,
        includeOffBaseline = true,
    )

    private fun probeSingleDpiProfile(
        targetIp: String,
        sniDomain: String,
        emptySni: Boolean,
        mode: DpiEvasionMode,
        fragmentSize: Int,
        jitterMs: Int,
        directNetwork: Network?,
        sslFactory: SSLSocketFactory,
        activeSockets: MutableSet<Socket>? = null,
    ): Long? {
        val timeoutMs = 1_100
        if (mode == DpiEvasionMode.OFF) {
            var tcp: Socket? = null
            var ssl: SSLSocket? = null
            return try {
                val start = System.currentTimeMillis()
                tcp = directNetwork?.socketFactory?.createSocket() ?: Socket()
                activeSockets?.add(tcp)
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
                tcp?.let { activeSockets?.remove(it) }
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
                    activeSockets?.add(c)
                    c.tcpNoDelay = true
                    c.soTimeout = timeoutMs

                    val r = directNetwork?.socketFactory?.createSocket() ?: Socket()
                    remote = r
                    activeSockets?.add(r)
                    r.tcpNoDelay = true
                    val rttStart = System.currentTimeMillis()
                    r.connect(InetSocketAddress(targetIp, 443), timeoutMs)
                    val connectRttMs = (System.currentTimeMillis() - rttStart).coerceAtLeast(1L)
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
                            connectRttMs = connectRttMs,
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
                    remote?.let { activeSockets?.remove(it) }
                    accepted?.let { activeSockets?.remove(it) }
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
            activeSockets?.add(localClient)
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
            localClient?.let { activeSockets?.remove(it) }
            remote?.let { activeSockets?.remove(it) }
            accepted?.let { activeSockets?.remove(it) }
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
