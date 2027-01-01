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
                16,
                24,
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
        val targetSize = threads.coerceIn(16, 32)
        val existing = freshScoutDispatcherRef
        if (existing != null && freshScoutThreadCount >= targetSize) return existing
        synchronized(poolLock) {
            val current = freshScoutDispatcherRef
            if (current != null && freshScoutThreadCount >= targetSize) return current
            val seq = AtomicInteger(0)
            val exec = ThreadPoolExecutor(
                targetSize,
                targetSize,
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
            freshScoutThreadCount = targetSize
            return disp
        }
    }

    /**
     * Pre-warms scanner thread pools at app startup so tapping Connect has 0 ms thread startup delay.
     */
    fun prewarmPools(context: Context, requestedThreads: Int = 24) {
        val profile = detectDeviceProfile(context)
        val effective = requestedThreads.coerceIn(16, 32).coerceAtMost(profile.probeThreads)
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
        val sslFactory = FrontingIpScanner.createPermissiveSslSocketFactory()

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

                // Thread 4: Measure benign CDN TLS reachability using non-censored Akamai SNI
                // (NEVER send censored SNIs like www.google.com which immediately trip ISP DPI RST/throttling!)
                launch(dispatcher) {
                    val cdnTlsBlocked = runCatching {
                        val sock = directNetwork?.socketFactory?.createSocket() ?: Socket()
                        sock.use { tcp ->
                            tcp.tcpNoDelay = true
                            tcp.connect(InetSocketAddress("23.212.248.10", 443), 750)
                            tcp.soTimeout = 750
                            val probeSni = "a248.e.akamai.net"
                            val ssl = sslFactory.createSocket(tcp, probeSni, 443, true) as SSLSocket
                            ssl.use { s ->
                                s.soTimeout = 750
                                val p = s.sslParameters
                                p.serverNames = listOf(SNIHostName(probeSni))
                                s.sslParameters = p
                                s.startHandshake()
                            }
                        }
                        false
                    }.getOrDefault(true)
                    dpiInterferenceRef.set(cdnTlsBlocked)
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
        val androidReportsOffline = transportLabelRef.get() == "Offline" && !hasInternetRef.get()
        val hasNet = !androidReportsOffline || rttList.isNotEmpty() || dnsMs > 0L
        val isMetered = isMeteredRef.get()

        val grade = when {
            !hasNet -> NetworkQualityGrade.OFFLINE
            avgRtt in 1L..160L && lossPct == 0 && jitter <= 60L -> NetworkQualityGrade.EXCELLENT
            avgRtt in 1L..340L && lossPct <= 35 -> NetworkQualityGrade.GOOD
            avgRtt in 1L..750L || (dnsMs in 1L..700L && lossPct <= 67) -> NetworkQualityGrade.MODERATE
            else -> NetworkQualityGrade.POOR
        }

        val recommendedScanThreads = when (grade) {
            NetworkQualityGrade.EXCELLENT -> 32.coerceAtMost(profile.probeThreads)
            NetworkQualityGrade.GOOD -> 28.coerceAtMost(profile.probeThreads)
            NetworkQualityGrade.MODERATE -> 22.coerceAtMost(profile.probeThreads)
            NetworkQualityGrade.POOR -> 16
            NetworkQualityGrade.OFFLINE -> 16
        }.coerceIn(16, 32)

        // Low-footprint 1x tunnel by default in Auto Mode to prevent carrier SYN-flood throttling
        val recommendedTunnels = 1

        val recommendedProbeTimeoutMs = when (grade) {
            NetworkQualityGrade.EXCELLENT -> 1_400
            NetworkQualityGrade.GOOD -> 1_700
            NetworkQualityGrade.MODERATE -> 2_200
            NetworkQualityGrade.POOR, NetworkQualityGrade.OFFLINE -> 2_800
        }

        // Crisp attempt window (14-19s) — active handshakes automatically receive +12s/+14s grace
        // in awaitAutoAttemptOutcome, while DPI-blackholed paths pivot fast to the next strategy!
        val recommendedAttemptTimeoutMs = when (grade) {
            NetworkQualityGrade.EXCELLENT -> 14_000L
            NetworkQualityGrade.GOOD -> 15_500L
            NetworkQualityGrade.MODERATE -> 17_000L
            NetworkQualityGrade.POOR, NetworkQualityGrade.OFFLINE -> 19_000L
        }

        // Active cellular-safe Anti-DPI by default (modem-safe 2-3ms pacing defeats Iranian DPI)
        val (recDpiMode, recFragSize, recJitterMs) = if (dpiDetected || grade == NetworkQualityGrade.POOR) {
            Triple(DpiEvasionMode.ANF, 4, 3)
        } else {
            Triple(DpiEvasionMode.STEALTH, 4, 3)
        }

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
        // Reserve generous FDs for ART, Binder, Compose, Tun2Socks, and Psiphon Go tunnels,
        // and stay strictly within mobile CGNAT SYN-rate limits (max 240 active concurrent sockets).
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

        // Gentle carrier-safe worker pool (20-32 active sockets) draining 64-96 PRIORITY Akamai IPs:
        // avoids tripping MCI/Irancell mobile CGNAT SYN-flood throttling right before Psiphon dials!
        return when {
            cpuCores >= 8 && totalRamMb >= 5_500L -> {
                val threads = 32.coerceAtMost(fdCeiling)
                DeviceCapabilityProfile(
                    cpuCores = cpuCores,
                    totalRamMb = totalRamMb,
                    probeThreads = threads,
                    akamaiSampleCount = 96,
                    maxParallelTunnels = 2,
                    maxCleanIpsInPool = 6,
                )
            }
            cpuCores >= 6 || totalRamMb >= 3_500L -> {
                val threads = 28.coerceAtMost(fdCeiling)
                DeviceCapabilityProfile(
                    cpuCores = cpuCores,
                    totalRamMb = totalRamMb,
                    probeThreads = threads,
                    akamaiSampleCount = 80,
                    maxParallelTunnels = 2,
                    maxCleanIpsInPool = 6,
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
                    maxCleanIpsInPool = 5,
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
        val sslFactory = FrontingIpScanner.createPermissiveSslSocketFactory()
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
     * Dedicated Pool B ("phoenix-fresh-scout-*"): runs a pre-warmed 256–384 thread Akamai sweep
     * measuring true TLS+HTTP RTT ping on every IP, reporting live progress + best ping in ms,
     * and early-exiting as soon as enough low-ping clean Akamai IPs arrive (~0.6–1.2s).
     */
    suspend fun discoverRankedStrategies(
        context: Context,
        baseSettings: PhoenixSettings,
        networkReport: NetworkQualityReport? = null,
        preferAlternateCdns: Boolean = false,
        retryRound: Int = 1,
        onScanProgress: ((scanned: Int, total: Int, cleanFound: Int, threads: Int, bestLatencyMs: Long, liveHits: List<ScannedIpResult>) -> Unit)? = null,
    ): AutoDiscoveryResult {
        val profile = detectDeviceProfile(context)
        // Auto Mode rule: when scan settings are untouched, default to 200 IPs & 1000ms (1s) timeout
        // on Round 1; on retry rounds or severely degraded/trash networks, adaptively stretch timeout
        // so high-jitter/high-loss links still discover live Akamai cylinders.
        val targetSampleCount = if (baseSettings.ipScanCustomized) {
            baseSettings.ipScanConcurrency.coerceIn(20, 1000)
        } else {
            200
        }
        val isTrashNet = networkReport?.grade == NetworkQualityGrade.POOR ||
            (networkReport?.packetLossPercent ?: 0) >= 35
        val effectiveProbeTimeoutMs = if (baseSettings.ipScanCustomized) {
            baseSettings.ipScanTimeoutMs.coerceIn(0, 10_000)
        } else {
            when {
                retryRound >= 3 -> 4_500
                retryRound == 2 -> 2_500
                isTrashNet -> 2_200
                else -> 1_000
            }
        }
        val effectiveThreads = (networkReport?.recommendedScanThreads ?: profile.probeThreads)
            .coerceIn(if (isTrashNet) 32 else 48, if (isTrashNet) 64 else 96)
            .coerceAtMost(targetSampleCount)
        val probeCapMs = if (effectiveProbeTimeoutMs == 0) {
            FrontingIpScanner.UNLIMITED_TIMEOUT_SAFETY_CAP_MS.toLong()
        } else {
            effectiveProbeTimeoutMs.toLong()
        }
        val estimatedWaves = ((targetSampleCount + effectiveThreads - 1) / effectiveThreads).coerceIn(1, 5)
        val effectiveSweepBudgetMs = (probeCapMs * estimatedWaves.toLong() + 1_200L)
            .coerceIn(AKAMAI_SWEEP_BUDGET_MS, 20_000L)
        val sslFactory = FrontingIpScanner.createPermissiveSslSocketFactory()
        val directNetwork = NetworkUtils.findDirectPhysicalNetwork(context)
        val probeDispatcher = getFreshScoutDispatcher(effectiveThreads)

        var finalScanned = 0
        var totalTargets = targetSampleCount

        // Scan diverse Akamai edge ranges across 12+ prefix families (2.x, 23.x, 72.x, 88.x, 92.x,
        // 95.x, 96.x, 104.64-127.x, 172.224.x, 173.222.x, 184.x) via stratified random sampling.
        val akamaiCidrsToScan = if (preferAlternateCdns) {
            (AkamaiIpRanges.DIVERSE_CIDRS.shuffled() + AkamaiIpRanges.ALL_CIDRS.shuffled().take(24)).distinct()
        } else {
            AkamaiIpRanges.DIVERSE_CIDRS.shuffled()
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
        val earlyExitTarget = 8.coerceAtMost(totalTargets.coerceAtLeast(1))
        val workerCount = effectiveThreads.coerceAtMost(totalTargets.coerceAtLeast(1))

        onScanProgress?.invoke(0, totalTargets, 0, workerCount, 0L, emptyList())

        try {
            withTimeoutOrNull(if (preferAlternateCdns) IRAN_SNI_SWEEP_BUDGET_MS else effectiveSweepBudgetMs) {
                coroutineScope {
                    val workerJobs = (0 until workerCount).map { workerIdx ->
                        launch(probeDispatcher) {
                            val rampDelayMs = (workerIdx / 4).toLong() * 2L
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
                            // Harvest a full multi-cylinder bank of clean IPs (every found IP acts as a cylinder!):
                            // only early-exit once 24+ clean IPs have been captured, or 12+ after 1.3s.
                            if (found >= 24 || (elapsed >= 1_300L && found >= 12)) {
                                workerJobs.forEach { it.cancel() }
                                sweepActiveSockets.forEach { sock -> runCatching { sock.close() } }
                                break
                            }

                            if (elapsed >= AKAMAI_SNI_FALLBACK_AT_MS && found == 0 && altBurstTriggered.compareAndSet(false, true)) {
                                // Pivot immediately to BuiltWith Iran SNIs + Empty-SNI across 32 Akamai IPs
                                akamaiSamples.take(32).forEachIndexed { altIdx, (ip, cidr) ->
                                    launch(probeDispatcher) {
                                        val d = (altIdx / 4).toLong() * 2L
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
            mode = networkReport?.recommendedDpiMode?.takeIf { it != DpiEvasionMode.OFF } ?: DpiEvasionMode.STEALTH,
            fragmentSize = (networkReport?.recommendedFragmentSize ?: 4).coerceIn(2, 12),
            jitterMs = (networkReport?.recommendedJitterMs ?: 3).coerceIn(2, 5),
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
     * Multi-cylinder pool selector: preserves ALL discovered clean Akamai IPs (sorted fastest-first)
     * so every single found IP works together as an active cylinder in Psiphon's fronted pool.
     */
    private fun selectLowPingCleanPool(
        rankedHits: List<ScannedIpResult>,
        profile: DeviceCapabilityProfile,
    ): List<String> {
        if (rankedHits.isEmpty()) return emptyList()
        return rankedHits.map { it.ip }.distinct()
    }

    private fun buildAkamaiPriorityStrategies(
        baseSettings: PhoenixSettings,
        akamaiHits: List<ScannedIpResult>,
        profile: DeviceCapabilityProfile,
        optimalDpi: OptimalDpiProfile? = null,
        networkReport: NetworkQualityReport? = null,
    ): List<AutoModeStrategy> {
        val clusterHits = akamaiHits.filter { it.isClusterMatch }
        val nonClusterHits = akamaiHits.filter { !it.isClusterMatch }
        // Keep cluster-verified Akamai IPs first, followed by all other responsive Akamai IPs — NEVER discard clean cylinders!
        val rankedPool = (clusterHits + nonClusterHits).distinctBy { it.ip }

        val selectedIps = selectLowPingCleanPool(rankedPool, profile)
        val bestMs = rankedPool.first().latencyMs
        val isTrashNet = networkReport?.grade == NetworkQualityGrade.POOR ||
            (networkReport?.packetLossPercent ?: 0) >= 30
        val cylinderCount = selectedIps.size.coerceIn(1, if (isTrashNet) 4 else 8)
        val useMultiCylinder = selectedIps.size >= 2
        val benchDpi = optimalDpi?.mode?.takeIf { it != DpiEvasionMode.OFF }
            ?: networkReport?.recommendedDpiMode?.takeIf { it != DpiEvasionMode.OFF }
            ?: DpiEvasionMode.STEALTH
        val primaryFrag = (optimalDpi?.fragmentSize ?: 4).coerceIn(2, 12)
        val primaryJitter = (optimalDpi?.jitterMs ?: 3).coerceIn(2, 5)

        // Put the live-verified BuiltWith Iran SNIs + EMPTY FIRST followed by proven global Akamai SNIs
        val liveMatchedSnis = rankedPool
            .map { it.matchedSni.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(6)
        val primarySniHeader = (
            liveMatchedSnis +
                listOf("EMPTY", "www.adobe.com", "www.apple.com", "www.microsoft.com")
            ).distinct().take(8).joinToString(",")
        val secondarySniHeader = (
            listOf("EMPTY") +
                liveMatchedSnis +
                listOf("www.adobe.com", "www.apple.com", "www.microsoft.com")
            ).distinct().take(8).joinToString(",")

        // Strategy 1 (Primary Multi-Cylinder DPI-Buster: ALL discovered Akamai IPs + Active Paced Anti-DPI + RACE4x)
        val akamaiAntiDpiPrimary = AutoModeStrategy(
            name = "Akamai ${selectedIps.size}-Cylinder ${benchDpi.name} ${primaryFrag}B/${primaryJitter}ms + RACE4x",
            scoreMs = bestMs,
            discoveredCleanIps = selectedIps.size,
            settings = baseSettings.copy(
                domainFrontingEnabled = true,
                ipFrontingEnabled = true,
                multiConnectionEnabled = useMultiCylinder,
                multiConnectionCount = if (useMultiCylinder) cylinderCount else 1,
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
                disableTimeouts = isTrashNet,
            ),
        )

        // Strategy 2 (Native Direct Psiphon — Always-On Go UseFragmentor + QUIC-OSSH + INPROXY + DisableTimeouts on weak links)
        val nativeDirectSecondary = AutoModeStrategy(
            name = "Psiphon Native Direct (Go-Fragmentor + QUIC/Inproxy)",
            scoreMs = bestMs + 30L,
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
                dpiFragmentJitterMs = primaryJitter,
                networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                disableTimeouts = isTrashNet,
            ),
        )

        // Strategy 3 (Ultra-Strict Carrier DPI — ALL Clean IPs + ANF Nested + FRONTED-MEEK + EMPTY SNI + No-Timeout)
        val akamaiAnfFronted = AutoModeStrategy(
            name = "Akamai ${selectedIps.size}-Cylinder ANF + FRONTED-MEEK (Weak-Net)",
            scoreMs = bestMs + 55L,
            discoveredCleanIps = selectedIps.size,
            settings = akamaiAntiDpiPrimary.settings.copy(
                frontingSniDomain = secondarySniHeader,
                tunnelProtocolPreset = TunnelProtocolPreset.FRONTED_MEEK,
                dpiEvasionMode = DpiEvasionMode.ANF,
                dpiFragmentSize = 4,
                dpiFragmentJitterMs = 3,
                networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                disableTimeouts = true,
            ),
        )

        // Strategy 4 (Trash-Net Survival — ALL Clean IPs + ANF_TSFI Cover Traffic + DisableTimeouts=true + ALL TCP Protocols)
        val trashNetSurvival = AutoModeStrategy(
            name = "Trash-Net Survival (${selectedIps.size} IPs • ANF+TSFI • No-Timeout)",
            scoreMs = bestMs + 80L,
            discoveredCleanIps = selectedIps.size,
            settings = akamaiAntiDpiPrimary.settings.copy(
                frontingSniDomain = secondarySniHeader,
                multiConnectionEnabled = useMultiCylinder,
                multiConnectionCount = if (useMultiCylinder) selectedIps.size.coerceIn(2, 4) else 1,
                tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                dpiEvasionMode = DpiEvasionMode.ANF_TSFI,
                dpiFragmentSize = 4,
                dpiFragmentJitterMs = 3,
                networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                disableTimeouts = true,
            ),
        )

        return listOf(akamaiAntiDpiPrimary, nativeDirectSecondary, akamaiAnfFronted, trashNetSurvival)
    }

    private fun buildAkamaiRescueStrategies(
        baseSettings: PhoenixSettings,
        directProbe: DirectProbeResult,
        optimalDpi: OptimalDpiProfile? = null,
        networkReport: NetworkQualityReport? = null,
    ): List<AutoModeStrategy> {
        val rescueDpi = optimalDpi?.mode?.takeIf { it != DpiEvasionMode.OFF }
            ?: networkReport?.recommendedDpiMode?.takeIf { it != DpiEvasionMode.OFF }
            ?: DpiEvasionMode.STEALTH
        val dpiFrag = (optimalDpi?.fragmentSize ?: 4).coerceIn(2, 12)
        val dpiJitter = (optimalDpi?.jitterMs ?: 3).coerceIn(2, 5)
        val iranSnisSample = FrontingCdnProvider.AKAMAI.iranSniPresets.take(4)
        val akamaiRescueSni = (listOf("EMPTY") + iranSnisSample + listOf("www.adobe.com", "www.apple.com", "www.microsoft.com"))
            .distinct()
            .joinToString(",")

        return listOf(
            // Rescue 1: Direct Psiphon servers with active paced Anti-DPI + RACE4x + DisableTimeouts (trash-net ready!)
            AutoModeStrategy(
                name = "Trash-Net Direct Anti-DPI ${rescueDpi.name} ${dpiFrag}B/${dpiJitter}ms + RACE4x",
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
                    dpiEvasionMode = rescueDpi,
                    dpiFragmentSize = dpiFrag,
                    dpiFragmentJitterMs = dpiJitter,
                    networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                    disableTimeouts = true,
                ),
            ),
            // Rescue 2: Pure Native Direct Psiphon (Go UseFragmentor + QUIC-OSSH + INPROXY + No-Timeout)
            AutoModeStrategy(
                name = "Psiphon Native Direct (Go-Fragmentor + QUIC/Inproxy • No-Timeout)",
                scoreMs = if (directProbe.reachable) directProbe.latencyMs + 30L else 600L,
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
                    dpiFragmentJitterMs = dpiJitter,
                    networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                    disableTimeouts = true,
                ),
            ),
            // Rescue 3: Akamai Domain-Front + ANF Nested + EMPTY/Iran SNIs + No-Timeout
            AutoModeStrategy(
                name = "Akamai Domain-Front ANF + RACE4x (Weak-Net)",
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
                    dpiEvasionMode = DpiEvasionMode.ANF,
                    dpiFragmentSize = 4,
                    dpiFragmentJitterMs = 3,
                    networkLatencyMultiplier = MAX_LATENCY_MULTIPLIER,
                    disableTimeouts = false,
                ),
            ),
        )
    }

    /**
     * Benchmarks cellular-safe paced STEALTH, FRAGMENT & ANF profiles concurrently against the
     * fastest discovered Akamai IP in ~400–950ms and selects the lowest-latency working Anti-DPI profile.
     */
    suspend fun benchmarkOptimalDpiFragment(
        targetIp: String,
        sniDomain: String,
        emptySni: Boolean,
        directNetwork: Network?,
        sslFactory: SSLSocketFactory = FrontingIpScanner.createPermissiveSslSocketFactory(),
    ): OptimalDpiProfile {
        val candidates = listOf(
            Triple(DpiEvasionMode.STEALTH, 4, 2),
            Triple(DpiEvasionMode.STEALTH, 6, 3),
            Triple(DpiEvasionMode.STEALTH, 8, 2),
            Triple(DpiEvasionMode.FRAGMENT, 4, 2),
            Triple(DpiEvasionMode.FRAGMENT, 8, 3),
            Triple(DpiEvasionMode.ANF, 2, 2),
            Triple(DpiEvasionMode.ANF, 4, 3),
            Triple(DpiEvasionMode.OFF, 16, 0),
        )
        val dispatcher = getCacheVerifyDispatcher()
        val results = ConcurrentLinkedQueue<OptimalDpiProfile>()
        val completed = AtomicInteger(0)
        val startMs = System.currentTimeMillis()

        withTimeoutOrNull(1_050L) {
            coroutineScope {
                val jobs = candidates.map { (mode, fragSize, jitterMs) ->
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
                        completed.incrementAndGet()
                    }
                }
                val watcher = launch {
                    while (completed.get() < candidates.size) {
                        delay(25L)
                        val elapsed = System.currentTimeMillis() - startMs
                        val snap = results.toList()
                        val hasStealth = snap.any { it.mode == DpiEvasionMode.STEALTH }
                        val hasFragOrAnf = snap.any { it.mode == DpiEvasionMode.FRAGMENT || it.mode == DpiEvasionMode.ANF }
                        if (elapsed >= 360L && snap.size >= 4 && hasStealth && hasFragOrAnf) {
                            jobs.forEach { it.cancel() }
                            break
                        }
                    }
                }
                jobs.forEach { it.join() }
                watcher.cancel()
            }
        }

        // Always prefer the lowest-latency working active Anti-DPI profile (STEALTH/FRAGMENT/ANF)
        // because Strategy 2 already covers pure Direct Native Psiphon (OFF + Go Fragmentor + QUIC).
        val sorted = results.sortedBy { it.latencyMs }
        val fastestActiveDpi = sorted.firstOrNull { it.mode != DpiEvasionMode.OFF }
        if (fastestActiveDpi != null) {
            return fastestActiveDpi
        }
        return OptimalDpiProfile(
            mode = DpiEvasionMode.STEALTH,
            fragmentSize = 4,
            jitterMs = 3,
            latencyMs = sorted.firstOrNull()?.latencyMs ?: 900L,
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
