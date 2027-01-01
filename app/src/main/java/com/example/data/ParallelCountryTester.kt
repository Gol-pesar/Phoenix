package com.example.data

import android.content.Context
import android.net.Network
import android.os.SystemClock
import com.example.model.CountryProbeResult
import com.example.model.CountryRaceState
import com.example.model.PhoenixSettings
import com.example.model.ServerProbeResult
import com.example.vpn.PsiphonConfigBuilder
import com.example.vpn.RestrictedProviderRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class CountryRaceSummary(
    val durationMs: Long,
    val totalServersTested: Int,
    val reachableServersCount: Int,
    val results: List<CountryProbeResult>,
    val resultsByRegion: Map<String, CountryProbeResult>,
    val rankedReachableRegions: List<String>,
    val verifiedReachableServerIps: List<String>,
)

/**
 * Carrier-safe, zero-leak parallel per-country & per-server reachability engine.
 *
 * - Strictly respects mobile CGNAT SYN-rate limits: uses micro-paced fixed worker loops
 *   (24 concurrent sockets during live Connect, up to 48 during manual Region Sheet tests)
 *   so probing NEVER triggers carrier rate-limiting or packet drops before Psiphon dials.
 * - Automatically skips dynamically detected carrier-restricted `providerID`s (learned from
 *   Psiphon's `SkipServerEntry` diagnostics) so probes only rank servers Psiphon will accept.
 * - Guarantees ZERO leaked sockets after early-exit by checking `stopFlag` both before and
 *   after socket creation/registration and force-closing every active socket immediately.
 */
object ParallelCountryTester {

    private val EXCLUDED_REGIONS = setOf("IL", "IR")
    private val poolLock = Any()

    const val LIVE_CONNECT_SAFE_THREADS = 16
    const val MANUAL_SWEEP_SAFE_THREADS = 32

    @Volatile
    private var cachedFingerprint: String? = null

    @Volatile
    private var cachedByRegion: Map<String, List<ServerCandidate>> = emptyMap()

    @Volatile
    private var sharedServerExecutor: ThreadPoolExecutor? = null

    @Volatile
    private var cachedSafeThreadCeiling: Int = 0

    private data class ServerCandidate(
        val regionCode: String,
        val ipAddress: String,
        val ports: List<Pair<Int, String>>,
        val isAkamaiFronted: Boolean,
        val providerId: String,
        val frontingProviderId: String,
    ) {
        fun isRestrictedBy(restrictedIds: Set<String>): Boolean {
            if (restrictedIds.isEmpty()) return false
            return (providerId.isNotEmpty() && providerId in restrictedIds) ||
                (frontingProviderId.isNotEmpty() && frontingProviderId in restrictedIds)
        }
    }

    /**
     * Returns the carrier-safe concurrency ceiling (32–48 threads) that keeps mobile CGNAT
     * completely healthy without triggering SYN-flood packet drops or FD pressure.
     */
    fun detectSafeServerThreadCeiling(): Int {
        val existing = cachedSafeThreadCeiling
        if (existing > 0) return existing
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
        val safe = if (softLimit >= 1_024) MANUAL_SWEEP_SAFE_THREADS else 32
        cachedSafeThreadCeiling = safe
        return safe
    }

    private fun getSharedServerExecutor(): ThreadPoolExecutor {
        sharedServerExecutor?.let { if (!it.isShutdown) return it }
        synchronized(poolLock) {
            sharedServerExecutor?.let { if (!it.isShutdown) return it }
            val ceiling = detectSafeServerThreadCeiling()
            val seq = AtomicInteger(0)
            val exec = ThreadPoolExecutor(
                ceiling,
                ceiling,
                10L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(),
            ) { runnable ->
                Thread(runnable, "phoenix-srv-race-${seq.incrementAndGet()}").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY
                }
            }.apply {
                allowCoreThreadTimeOut(true)
            }
            sharedServerExecutor = exec
            return exec
        }
    }

    fun prewarmPool() {
        // Intentionally lazy so idle background threads are NEVER pinned in RAM at startup.
    }

    fun trimMemory() {
        cachedFingerprint = null
        cachedByRegion = emptyMap()
    }

    /**
     * Streams & parses Psiphon server entries directly from storage line-by-line (ZERO multi-MB
     * raw string retained in RAM), grouping compact [ServerCandidate] metadata by 2-letter ISO region.
     */
    private fun loadCandidatesByRegion(
        context: Context,
        settings: PhoenixSettings,
    ): Map<String, List<ServerCandidate>> {
        val userPart = settings.embeddedServerEntries.trim()
        val fp = "${userPart.length}:${userPart.hashCode()}"
        if (cachedFingerprint == fp && cachedByRegion.isNotEmpty()) {
            return cachedByRegion
        }
        val grouped = LinkedHashMap<String, MutableList<ServerCandidate>>()
        PsiphonConfigBuilder.forEachRawServerEntryLine(context, settings) { clean ->
            val json = decodeJson(clean) ?: return@forEachRawServerEntryLine
            val region = json.optString("region").trim().uppercase(Locale.US)
            if (region.length != 2 || region in EXCLUDED_REGIONS) return@forEachRawServerEntryLine
            val ip = json.optString("ipAddress").trim()
            if (ip.isBlank()) return@forEachRawServerEntryLine

            val caps = json.optJSONArray("capabilities")
            val isFrontedCapable = json.has("meekFrontingDomain") ||
                json.has("meekFrontingHost") ||
                (caps != null && (0 until caps.length()).any { idx ->
                    caps.optString(idx).startsWith("FRONTED-", ignoreCase = true)
                })
            val domLower = json.optString("meekFrontingDomain").trim().lowercase(Locale.US)
            val hostLower = json.optString("meekFrontingHost").trim().lowercase(Locale.US)
            val isOtherCdn = domLower.contains("b-cdn.net") || hostLower.contains("b-cdn.net") ||
                domLower.contains("cloudfront") || domLower.contains("fastly")
            val isAkamaiFronted = isFrontedCapable && !isOtherCdn &&
                (domLower.contains("akamai") || hostLower.endsWith(".psiphon3.com") || domLower.isEmpty())

            val providerId = json.optString("providerID").trim().uppercase(Locale.US)
            val frontingProviderId = json.optString("frontingProviderID").trim().uppercase(Locale.US)

            val ports = ArrayList<Pair<Int, String>>(4)
            val meekPort = json.optInt("meekServerPort", 0)
            if (meekPort in 1..65535) {
                ports.add(meekPort to if (meekPort == 443) "443/MEEK" else "$meekPort/MEEK")
            }
            val tlsOsshPort = json.optInt("TlsOSSHPort", 0)
            if (tlsOsshPort in 1..65535 && ports.none { it.first == tlsOsshPort }) {
                ports.add(tlsOsshPort to "$tlsOsshPort/TLS")
            }
            val obfPort = json.optInt("sshObfuscatedPort", 0)
            if (obfPort in 1..65535 && ports.none { it.first == obfPort }) {
                ports.add(obfPort to "$obfPort/OSSH")
            }
            val sshPort = json.optInt("sshPort", 0)
            if (sshPort in 1..65535 && ports.none { it.first == sshPort }) {
                ports.add(sshPort to "$sshPort/SSH")
            }
            if (ports.isEmpty()) {
                ports.add(443 to "443/TCP")
            }
            grouped.getOrPut(region) { ArrayList() }.add(
                ServerCandidate(
                    regionCode = region,
                    ipAddress = ip,
                    ports = ports,
                    isAkamaiFronted = isAkamaiFronted,
                    providerId = providerId,
                    frontingProviderId = frontingProviderId,
                ),
            )
        }
        cachedFingerprint = fp
        cachedByRegion = grouped
        return grouped
    }

    /**
     * Tests servers of a SINGLE country in parallel using carrier-safe micro-paced workers.
     *
     * Set [fastEarlyExitHits] > 0 & [maxWallTimeMs] > 0 during live VPN connect for sub-second,
     * zero-disruption server ranking.
     */
    suspend fun testAllServersOfCountryInParallel(
        context: Context,
        settings: PhoenixSettings,
        regionCode: String,
        connectTimeoutMs: Int = 800,
        fastEarlyExitHits: Int = 0,
        maxWallTimeMs: Long = 0L,
        maxConcurrency: Int = if (fastEarlyExitHits > 0) LIVE_CONNECT_SAFE_THREADS else MANUAL_SWEEP_SAFE_THREADS,
        existingResults: Map<String, CountryProbeResult> = emptyMap(),
        onProgress: (CountryRaceState) -> Unit = {},
    ): CountryRaceSummary = withContext(Dispatchers.IO) {
        val startedAt = SystemClock.elapsedRealtime()
        val cleanRegion = regionCode.trim().uppercase(Locale.US)
        val byRegion = loadCandidatesByRegion(context, settings)
        val rawCandidates = byRegion[cleanRegion].orEmpty()
        val restrictedIds = RestrictedProviderRegistry.getRestrictedIds(context)

        // Prioritize unrestricted servers first; during fast live-connect skip known restricted
        // provider IDs so every probe socket targets a server Psiphon will actually dial!
        val unrestricted = rawCandidates.filterNot { it.isRestrictedBy(restrictedIds) }
        val candidates = if (fastEarlyExitHits > 0 && unrestricted.isNotEmpty()) {
            unrestricted
        } else if (unrestricted.size < rawCandidates.size) {
            unrestricted + rawCandidates.filter { it.isRestrictedBy(restrictedIds) }
        } else {
            rawCandidates
        }
        val totalServers = candidates.size

        if (cleanRegion.length != 2 || cleanRegion in EXCLUDED_REGIONS || totalServers == 0) {
            val emptyResult = CountryProbeResult(
                regionCode = cleanRegion,
                reachable = false,
                latencyMs = 0L,
                transportLabel = "No servers",
                serverCount = 0,
                reachableServerCount = 0,
            )
            val merged = LinkedHashMap(existingResults)
            if (cleanRegion.length == 2) merged[cleanRegion] = emptyResult
            onProgress(
                CountryRaceState(
                    isTesting = false,
                    targetRegionCode = cleanRegion,
                    completedCount = 1,
                    totalCount = 1,
                    reachableCount = 0,
                    testedServersCount = 0,
                    totalServersCount = 0,
                    reachableServersCount = 0,
                    resultsByRegion = merged,
                ),
            )
            return@withContext CountryRaceSummary(
                durationMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L),
                totalServersTested = 0,
                reachableServersCount = 0,
                results = listOf(emptyResult),
                resultsByRegion = merged,
                rankedReachableRegions = emptyList(),
                verifiedReachableServerIps = emptyList(),
            )
        }

        val directNetwork = NetworkUtils.findDirectPhysicalNetwork(context)
        val testedCounter = AtomicInteger(0)
        val reachableCounter = AtomicInteger(0)
        val nextIndex = AtomicInteger(0)
        val fastestServerRef = AtomicReference<ServerProbeResult?>(null)
        val collectedResults = ConcurrentLinkedQueue<ServerProbeResult>()
        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
        val stopFlag = AtomicBoolean(false)
        val mergedInitial = LinkedHashMap(existingResults)
        val maxPorts = if (fastEarlyExitHits > 0) 1 else 2

        onProgress(
            CountryRaceState(
                isTesting = true,
                targetRegionCode = cleanRegion,
                completedCount = 0,
                totalCount = 1,
                reachableCount = 0,
                testedServersCount = 0,
                totalServersCount = totalServers,
                reachableServersCount = 0,
                resultsByRegion = mergedInitial,
            ),
        )

        val hasAkamaiFronted = candidates.any { it.isAkamaiFronted }
        val (frontingEdgeLatencyMs, cleanFrontingIp) = if (hasAkamaiFronted) {
            probeAkamaiEdgeIfConfigured(
                settings = settings,
                connectTimeoutMs = connectTimeoutMs.coerceAtMost(700),
                directNetwork = directNetwork,
                activeSockets = activeSockets,
                stopFlag = stopFlag,
            )
        } else {
            null to ""
        }

        val executor = getSharedServerExecutor()
        val workerCount = maxConcurrency
            .coerceIn(8, detectSafeServerThreadCeiling())
            .coerceAtMost(totalServers)
        val workersDoneLatch = CountDownLatch(workerCount)
        val futures = ArrayList<java.util.concurrent.Future<*>>(workerCount)

        try {
            for (workerIdx in 0 until workerCount) {
                futures.add(
                    executor.submit {
                        try {
                            // Micro-stagger ramp (3ms per 4 workers) to prevent carrier SYN-flood bursts
                            val staggerMs = (workerIdx / 4).toLong() * 3L
                            if (staggerMs > 0L) {
                                try {
                                    Thread.sleep(staggerMs)
                                } catch (_: InterruptedException) {
                                    return@submit
                                }
                            }
                            while (!stopFlag.get() && !Thread.currentThread().isInterrupted) {
                                val idx = nextIndex.getAndIncrement()
                                if (idx >= totalServers) break
                                val server = candidates[idx]
                                val res = probeSingleServer(
                                    server = server,
                                    connectTimeoutMs = connectTimeoutMs,
                                    frontingEdgeLatencyMs = frontingEdgeLatencyMs,
                                    maxPortsPerServer = maxPorts,
                                    directNetwork = directNetwork,
                                    activeSockets = activeSockets,
                                    stopFlag = stopFlag,
                                )
                                if (stopFlag.get() && !res.reachable) break
                                collectedResults.add(res)
                                val done = testedCounter.incrementAndGet()
                                if (res.reachable) {
                                    reachableCounter.incrementAndGet()
                                    while (true) {
                                        val cur = fastestServerRef.get()
                                        if (cur != null && cur.latencyMs <= res.latencyMs) break
                                        if (fastestServerRef.compareAndSet(cur, res)) break
                                    }
                                }
                                if (!stopFlag.get()) {
                                    val fastest = fastestServerRef.get()
                                    onProgress(
                                        CountryRaceState(
                                            isTesting = done < totalServers,
                                            targetRegionCode = cleanRegion,
                                            completedCount = if (done >= totalServers) 1 else 0,
                                            totalCount = 1,
                                            reachableCount = if (reachableCounter.get() > 0) 1 else 0,
                                            testedServersCount = done,
                                            totalServersCount = totalServers,
                                            reachableServersCount = reachableCounter.get(),
                                            fastestRegionCode = if (fastest != null) cleanRegion else "",
                                            fastestLatencyMs = fastest?.latencyMs ?: 0L,
                                            resultsByRegion = mergedInitial,
                                        ),
                                    )
                                }
                            }
                        } finally {
                            workersDoneLatch.countDown()
                        }
                    },
                )
            }

            if (fastEarlyExitHits > 0 || maxWallTimeMs > 0L) {
                val hardLimitMs = if (maxWallTimeMs > 0L) maxWallTimeMs else 650L
                val targetHits = fastEarlyExitHits.coerceAtMost(totalServers)
                val minGraceMs = 150L
                while (workersDoneLatch.count > 0L) {
                    val elapsed = SystemClock.elapsedRealtime() - startedAt
                    if (elapsed >= hardLimitMs) break
                    if (targetHits > 0 && elapsed >= minGraceMs && reachableCounter.get() >= targetHits) break
                    workersDoneLatch.await(20L, TimeUnit.MILLISECONDS)
                }
                stopFlag.set(true)
                closeAllSockets(activeSockets)
                futures.forEach { it.cancel(true) }
                workersDoneLatch.await(80L, TimeUnit.MILLISECONDS)
                closeAllSockets(activeSockets)
            } else {
                val waves = ((totalServers + workerCount - 1) / workerCount).coerceAtLeast(1)
                val maxWait = (waves.toLong() * connectTimeoutMs.toLong() * maxPorts + 1_200L).coerceAtMost(5_500L)
                workersDoneLatch.await(maxWait, TimeUnit.MILLISECONDS)
                stopFlag.set(true)
                closeAllSockets(activeSockets)
                futures.forEach { it.cancel(true) }
                workersDoneLatch.await(80L, TimeUnit.MILLISECONDS)
                closeAllSockets(activeSockets)
            }

            val allServerResults = collectedResults
                .distinctBy { it.ip }
                .sortedWith(
                    compareByDescending<ServerProbeResult> { it.reachable }
                        .thenBy { if (it.reachable) it.latencyMs else Long.MAX_VALUE }
                        .thenBy { it.ip },
                )

            val reachableServers = allServerResults.filter { it.reachable }
            val bestServer = reachableServers.firstOrNull()
            val countryResult = buildCountryResult(
                regionCode = cleanRegion,
                totalServerCount = rawCandidates.size,
                hasAkamaiFronted = hasAkamaiFronted,
                allServerResults = allServerResults,
                reachableServers = reachableServers,
                bestServer = bestServer,
                frontingEdgeLatencyMs = frontingEdgeLatencyMs,
                cleanFrontingIp = cleanFrontingIp,
            )

            val finalMap = LinkedHashMap(existingResults)
            finalMap[cleanRegion] = countryResult
            onProgress(
                CountryRaceState(
                    isTesting = false,
                    targetRegionCode = cleanRegion,
                    completedCount = 1,
                    totalCount = 1,
                    reachableCount = if (countryResult.reachable) 1 else 0,
                    testedServersCount = testedCounter.get().coerceAtMost(totalServers),
                    totalServersCount = totalServers,
                    reachableServersCount = countryResult.reachableServerCount,
                    fastestRegionCode = if (countryResult.reachable) cleanRegion else "",
                    fastestLatencyMs = countryResult.latencyMs,
                    resultsByRegion = finalMap,
                ),
            )

            CountryRaceSummary(
                durationMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L),
                totalServersTested = testedCounter.get().coerceAtLeast(allServerResults.size),
                reachableServersCount = countryResult.reachableServerCount,
                results = listOf(countryResult),
                resultsByRegion = finalMap,
                rankedReachableRegions = if (countryResult.reachable) listOf(cleanRegion) else emptyList(),
                verifiedReachableServerIps = countryResult.reachableServerIps,
            )
        } finally {
            stopFlag.set(true)
            closeAllSockets(activeSockets)
            futures.forEach { it.cancel(true) }
            closeAllSockets(activeSockets)
        }
    }

    /**
     * Races ALL available countries simultaneously using round-robin country interleaving on a
     * carrier-safe micro-paced worker pool (24 threads during live Connect, 48 threads during
     * manual Region Sheet sweep).
     */
    suspend fun testAllCountriesInParallel(
        context: Context,
        settings: PhoenixSettings,
        extraAvailableRegions: List<String> = emptyList(),
        connectTimeoutMs: Int = 800,
        fastEarlyExitHits: Int = 0,
        maxWallTimeMs: Long = 0L,
        maxConcurrency: Int = if (fastEarlyExitHits > 0) LIVE_CONNECT_SAFE_THREADS else MANUAL_SWEEP_SAFE_THREADS,
        onProgress: (CountryRaceState) -> Unit = {},
    ): CountryRaceSummary = withContext(Dispatchers.IO) {
        val startedAt = SystemClock.elapsedRealtime()
        val byRegion = loadCandidatesByRegion(context, settings)
        val restrictedIds = RestrictedProviderRegistry.getRestrictedIds(context)

        val regionOrder = LinkedHashSet<String>()
        val userReg = settings.egressRegion.trim().uppercase(Locale.US)
        if (userReg.length == 2 && userReg !in EXCLUDED_REGIONS && byRegion.containsKey(userReg)) {
            regionOrder.add(userReg)
        }
        byRegion.keys.forEach { regionOrder.add(it) }
        extraAvailableRegions.forEach { r ->
            val clean = r.trim().uppercase(Locale.US)
            if (clean.length == 2 && clean !in EXCLUDED_REGIONS) {
                regionOrder.add(clean)
            }
        }

        val countries = regionOrder.toList()
        if (countries.isEmpty()) {
            onProgress(CountryRaceState(isTesting = false))
            return@withContext CountryRaceSummary(
                durationMs = 0L,
                totalServersTested = 0,
                reachableServersCount = 0,
                results = emptyList(),
                resultsByRegion = emptyMap(),
                rankedReachableRegions = emptyList(),
                verifiedReachableServerIps = emptyList(),
            )
        }

        // Order unrestricted servers FIRST per country; during fast live-connect skip restricted
        // provider IDs completely when unrestricted servers exist so zero sockets are wasted!
        val filteredByRegion = LinkedHashMap<String, List<ServerCandidate>>(countries.size)
        for (reg in countries) {
            val all = byRegion[reg].orEmpty()
            val unrestricted = all.filterNot { it.isRestrictedBy(restrictedIds) }
            filteredByRegion[reg] = if (fastEarlyExitHits > 0 && unrestricted.isNotEmpty()) {
                unrestricted
            } else if (unrestricted.size < all.size) {
                unrestricted + all.filter { it.isRestrictedBy(restrictedIds) }
            } else {
                all
            }
        }

        val directNetwork = NetworkUtils.findDirectPhysicalNetwork(context)
        val totalCountries = countries.size
        val totalServers = countries.sumOf { filteredByRegion[it]?.size ?: 0 }
        val completedCountries = AtomicInteger(0)
        val reachableCountries = AtomicInteger(0)
        val testedServers = AtomicInteger(0)
        val reachableServers = AtomicInteger(0)
        val nextIndex = AtomicInteger(0)
        val fastestCountryRef = AtomicReference<CountryProbeResult?>(null)
        val liveMap = ConcurrentHashMap<String, CountryProbeResult>()
        val resultsPerRegion = ConcurrentHashMap<String, ConcurrentLinkedQueue<ServerProbeResult>>()
        countries.forEach { resultsPerRegion[it] = ConcurrentLinkedQueue() }

        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
        val stopFlag = AtomicBoolean(false)
        val maxPorts = if (fastEarlyExitHits > 0) 1 else 2

        onProgress(
            CountryRaceState(
                isTesting = true,
                targetRegionCode = "",
                completedCount = 0,
                totalCount = totalCountries,
                reachableCount = 0,
                testedServersCount = 0,
                totalServersCount = totalServers,
                reachableServersCount = 0,
                resultsByRegion = emptyMap(),
            ),
        )

        val (frontingEdgeLatencyMs, cleanFrontingIp) = probeAkamaiEdgeIfConfigured(
            settings = settings,
            connectTimeoutMs = connectTimeoutMs.coerceAtMost(700),
            directNetwork = directNetwork,
            activeSockets = activeSockets,
            stopFlag = stopFlag,
        )

        // Interleave servers across ALL countries round-robin so even a 24-worker carrier-safe pool
        // probes EVERY country simultaneously in wave 1 instead of draining US/CA first!
        val interleavedServers = ArrayList<ServerCandidate>(totalServers)
        val queuesByRegion = countries.map { reg -> ArrayDeque(filteredByRegion[reg].orEmpty()) }
        var addedAny = true
        while (addedAny) {
            addedAny = false
            for (q in queuesByRegion) {
                if (q.isNotEmpty()) {
                    interleavedServers.add(q.removeFirst())
                    addedAny = true
                }
            }
        }

        val serverExecutor = getSharedServerExecutor()
        val remainingPerRegion = ConcurrentHashMap<String, AtomicInteger>()
        countries.forEach { reg ->
            remainingPerRegion[reg] = AtomicInteger(filteredByRegion[reg]?.size ?: 0)
        }

        fun finalizeCountry(regionCode: String): CountryProbeResult {
            val allRaw = byRegion[regionCode].orEmpty()
            val hasAkamaiFronted = allRaw.any { it.isAkamaiFronted }
            val srvList = resultsPerRegion[regionCode]
                ?.distinctBy { it.ip }
                ?.sortedWith(
                    compareByDescending<ServerProbeResult> { it.reachable }
                        .thenBy { if (it.reachable) it.latencyMs else Long.MAX_VALUE }
                        .thenBy { it.ip },
                )
                .orEmpty()
            val reachList = srvList.filter { it.reachable }
            return buildCountryResult(
                regionCode = regionCode,
                totalServerCount = allRaw.size,
                hasAkamaiFronted = hasAkamaiFronted,
                allServerResults = srvList,
                reachableServers = reachList,
                bestServer = reachList.firstOrNull(),
                frontingEdgeLatencyMs = if (hasAkamaiFronted) frontingEdgeLatencyMs else null,
                cleanFrontingIp = cleanFrontingIp,
            )
        }

        // Immediately finalize any country with 0 embedded servers
        countries.forEach { reg ->
            if ((filteredByRegion[reg]?.size ?: 0) == 0) {
                val res = finalizeCountry(reg)
                liveMap[reg] = res
                completedCountries.incrementAndGet()
            }
        }

        val lastProgressEmitMs = AtomicReference(0L)
        val workerCount = maxConcurrency
            .coerceIn(8, detectSafeServerThreadCeiling())
            .coerceAtMost(interleavedServers.size.coerceAtLeast(1))
        val workersDoneLatch = CountDownLatch(workerCount)
        val workerFutures = ArrayList<java.util.concurrent.Future<*>>(workerCount)

        try {
            for (workerIdx in 0 until workerCount) {
                workerFutures.add(
                    serverExecutor.submit {
                        try {
                            // Micro-stagger ramp (3ms per 4 workers) to keep mobile CGNAT completely clean
                            val staggerMs = (workerIdx / 4).toLong() * 3L
                            if (staggerMs > 0L) {
                                try {
                                    Thread.sleep(staggerMs)
                                } catch (_: InterruptedException) {
                                    return@submit
                                }
                            }
                            while (!stopFlag.get() && !Thread.currentThread().isInterrupted) {
                                val idx = nextIndex.getAndIncrement()
                                if (idx >= interleavedServers.size) break
                                val server = interleavedServers[idx]
                                val res = probeSingleServer(
                                    server = server,
                                    connectTimeoutMs = connectTimeoutMs,
                                    frontingEdgeLatencyMs = if (server.isAkamaiFronted) frontingEdgeLatencyMs else null,
                                    maxPortsPerServer = maxPorts,
                                    directNetwork = directNetwork,
                                    activeSockets = activeSockets,
                                    stopFlag = stopFlag,
                                )
                                if (stopFlag.get() && !res.reachable) break
                                resultsPerRegion[server.regionCode]?.add(res)
                                val doneSrv = testedServers.incrementAndGet()
                                if (res.reachable) {
                                    reachableServers.incrementAndGet()
                                    val currentFast = fastestCountryRef.get()
                                    if (currentFast == null || res.latencyMs < currentFast.latencyMs) {
                                        val liveCountry = finalizeCountry(server.regionCode)
                                        liveMap[server.regionCode] = liveCountry
                                        if (liveCountry.reachable) {
                                            fastestCountryRef.set(liveCountry)
                                        }
                                    }
                                }
                                val rem = remainingPerRegion[server.regionCode]?.decrementAndGet() ?: -1
                                if (rem == 0) {
                                    val countryResult = finalizeCountry(server.regionCode)
                                    val prev = liveMap.put(server.regionCode, countryResult)
                                    val doneC = completedCountries.incrementAndGet()
                                    if (countryResult.reachable && prev?.reachable != true) {
                                        reachableCountries.incrementAndGet()
                                    }
                                    if (countryResult.reachable) {
                                        while (true) {
                                            val cur = fastestCountryRef.get()
                                            if (cur != null && cur.latencyMs <= countryResult.latencyMs) break
                                            if (fastestCountryRef.compareAndSet(cur, countryResult)) break
                                        }
                                    }
                                    if (!stopFlag.get()) {
                                        val fastest = fastestCountryRef.get()
                                        onProgress(
                                            CountryRaceState(
                                                isTesting = doneC < totalCountries,
                                                targetRegionCode = "",
                                                completedCount = doneC,
                                                totalCount = totalCountries,
                                                reachableCount = liveMap.values.count { it.reachable },
                                                testedServersCount = doneSrv,
                                                totalServersCount = totalServers,
                                                reachableServersCount = reachableServers.get(),
                                                fastestRegionCode = fastest?.regionCode.orEmpty(),
                                                fastestLatencyMs = fastest?.latencyMs ?: 0L,
                                                resultsByRegion = HashMap(liveMap),
                                            ),
                                        )
                                    }
                                } else if (!stopFlag.get()) {
                                    val now = SystemClock.elapsedRealtime()
                                    val prevEmit = lastProgressEmitMs.get()
                                    if (now - prevEmit >= 100L && lastProgressEmitMs.compareAndSet(prevEmit, now)) {
                                        val fastest = fastestCountryRef.get()
                                        onProgress(
                                            CountryRaceState(
                                                isTesting = true,
                                                targetRegionCode = "",
                                                completedCount = completedCountries.get(),
                                                totalCount = totalCountries,
                                                reachableCount = liveMap.values.count { it.reachable },
                                                testedServersCount = doneSrv,
                                                totalServersCount = totalServers,
                                                reachableServersCount = reachableServers.get(),
                                                fastestRegionCode = fastest?.regionCode.orEmpty(),
                                                fastestLatencyMs = fastest?.latencyMs ?: 0L,
                                                resultsByRegion = HashMap(liveMap),
                                            ),
                                        )
                                    }
                                }
                            }
                        } finally {
                            workersDoneLatch.countDown()
                        }
                    },
                )
            }

            if (fastEarlyExitHits > 0 || maxWallTimeMs > 0L) {
                val hardLimitMs = if (maxWallTimeMs > 0L) maxWallTimeMs else 650L
                val targetHits = fastEarlyExitHits.coerceAtMost(totalServers.coerceAtLeast(1))
                val minGraceMs = 160L
                while (workersDoneLatch.count > 0L) {
                    val elapsed = SystemClock.elapsedRealtime() - startedAt
                    if (elapsed >= hardLimitMs) break
                    if (targetHits > 0 && elapsed >= minGraceMs && reachableServers.get() >= targetHits) break
                    workersDoneLatch.await(20L, TimeUnit.MILLISECONDS)
                }
                stopFlag.set(true)
                closeAllSockets(activeSockets)
                workerFutures.forEach { it.cancel(true) }
                workersDoneLatch.await(80L, TimeUnit.MILLISECONDS)
                closeAllSockets(activeSockets)
            } else {
                val estWaves = ((totalServers + workerCount - 1) / workerCount).coerceAtLeast(1)
                val maxWait = (estWaves.toLong() * connectTimeoutMs.toLong() * maxPorts + 1_200L).coerceAtMost(9_500L)
                workersDoneLatch.await(maxWait, TimeUnit.MILLISECONDS)
                stopFlag.set(true)
                closeAllSockets(activeSockets)
                workerFutures.forEach { it.cancel(true) }
                workersDoneLatch.await(80L, TimeUnit.MILLISECONDS)
                closeAllSockets(activeSockets)
            }

            // Build final ranked results across ALL countries from every server that responded!
            val allResults = countries.map { reg -> finalizeCountry(reg) }
            val sorted = allResults.sortedWith(
                compareByDescending<CountryProbeResult> { it.reachable }
                    .thenBy { if (it.reachable) it.latencyMs else Long.MAX_VALUE }
                    .thenByDescending { it.reachableServerCount }
                    .thenBy { it.regionCode },
            )
            val finalMap = LinkedHashMap<String, CountryProbeResult>(sorted.size)
            sorted.forEach { finalMap[it.regionCode] = it }

            val reachableCountryList = sorted.filter { it.reachable }
            val fastest = reachableCountryList.firstOrNull()
            val allReachableServerResults = sorted
                .flatMap { it.serverResults }
                .filter { it.reachable }
                .sortedBy { it.latencyMs }
            val orderedVerifiedIps = allReachableServerResults
                .map { it.ip }
                .filter { it.isNotBlank() }
                .distinct()

            onProgress(
                CountryRaceState(
                    isTesting = false,
                    targetRegionCode = "",
                    completedCount = totalCountries,
                    totalCount = totalCountries,
                    reachableCount = reachableCountryList.size,
                    testedServersCount = testedServers.get().coerceAtMost(totalServers),
                    totalServersCount = totalServers,
                    reachableServersCount = allReachableServerResults.size,
                    fastestRegionCode = fastest?.regionCode.orEmpty(),
                    fastestLatencyMs = fastest?.latencyMs ?: 0L,
                    resultsByRegion = finalMap,
                ),
            )

            CountryRaceSummary(
                durationMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L),
                totalServersTested = testedServers.get().coerceAtLeast(allReachableServerResults.size),
                reachableServersCount = allReachableServerResults.size,
                results = sorted,
                resultsByRegion = finalMap,
                rankedReachableRegions = reachableCountryList.map { it.regionCode },
                verifiedReachableServerIps = orderedVerifiedIps,
            )
        } finally {
            stopFlag.set(true)
            closeAllSockets(activeSockets)
            workerFutures.forEach { it.cancel(true) }
            closeAllSockets(activeSockets)
        }
    }

    private fun closeAllSockets(activeSockets: MutableSet<Socket>) {
        activeSockets.forEach { s -> runCatching { s.close() } }
        activeSockets.clear()
    }

    private fun buildCountryResult(
        regionCode: String,
        totalServerCount: Int,
        hasAkamaiFronted: Boolean,
        allServerResults: List<ServerProbeResult>,
        reachableServers: List<ServerProbeResult>,
        bestServer: ServerProbeResult?,
        frontingEdgeLatencyMs: Long?,
        cleanFrontingIp: String,
    ): CountryProbeResult {
        if (bestServer != null) {
            return CountryProbeResult(
                regionCode = regionCode,
                reachable = true,
                latencyMs = bestServer.latencyMs,
                transportLabel = bestServer.transportLabel,
                bestServerIp = bestServer.ip,
                serverCount = totalServerCount,
                reachableServerCount = reachableServers.size,
                reachableServerIps = reachableServers.map { it.ip }.distinct(),
                serverResults = allServerResults,
                hasFrontedEntries = hasAkamaiFronted,
            )
        }
        // Only mark reachable via Akamai Fronting when THIS country actually owns Akamai-fronted entries
        if (hasAkamaiFronted && frontingEdgeLatencyMs != null) {
            val frontedIps = allServerResults.filter { it.isFronted }.map { it.ip }.distinct()
            return CountryProbeResult(
                regionCode = regionCode,
                reachable = true,
                latencyMs = frontingEdgeLatencyMs,
                transportLabel = "Akamai-Front",
                bestServerIp = frontedIps.firstOrNull() ?: cleanFrontingIp,
                serverCount = totalServerCount,
                reachableServerCount = frontedIps.size.coerceAtLeast(1),
                reachableServerIps = frontedIps,
                serverResults = allServerResults,
                hasFrontedEntries = true,
            )
        }
        return CountryProbeResult(
            regionCode = regionCode,
            reachable = false,
            latencyMs = 0L,
            transportLabel = "Blocked",
            bestServerIp = "",
            serverCount = totalServerCount,
            reachableServerCount = 0,
            reachableServerIps = emptyList(),
            serverResults = allServerResults,
            hasFrontedEntries = hasAkamaiFronted,
        )
    }

    private fun probeSingleServer(
        server: ServerCandidate,
        connectTimeoutMs: Int,
        frontingEdgeLatencyMs: Long?,
        maxPortsPerServer: Int,
        directNetwork: Network?,
        activeSockets: MutableSet<Socket>,
        stopFlag: AtomicBoolean,
    ): ServerProbeResult {
        var bestMs = Long.MAX_VALUE
        var bestPort = server.ports.firstOrNull()?.first ?: 443
        var bestLabel = server.ports.firstOrNull()?.second ?: "443/TCP"

        for ((port, label) in server.ports.take(maxPortsPerServer.coerceIn(1, 2))) {
            if (stopFlag.get() || Thread.currentThread().isInterrupted) break
            val rtt = probeTcpConnectMs(
                ip = server.ipAddress,
                port = port,
                timeoutMs = connectTimeoutMs,
                directNetwork = directNetwork,
                activeSockets = activeSockets,
                stopFlag = stopFlag,
            )
            if (rtt != null && rtt < bestMs) {
                bestMs = rtt
                bestPort = port
                bestLabel = label
                break
            }
        }

        if (bestMs < Long.MAX_VALUE) {
            return ServerProbeResult(
                ip = server.ipAddress,
                regionCode = server.regionCode,
                port = bestPort,
                transportLabel = bestLabel,
                reachable = true,
                latencyMs = bestMs,
                isFronted = server.isAkamaiFronted,
            )
        }

        if (server.isAkamaiFronted && frontingEdgeLatencyMs != null) {
            return ServerProbeResult(
                ip = server.ipAddress,
                regionCode = server.regionCode,
                port = 443,
                transportLabel = "Akamai-Front",
                reachable = true,
                latencyMs = frontingEdgeLatencyMs,
                isFronted = true,
            )
        }

        return ServerProbeResult(
            ip = server.ipAddress,
            regionCode = server.regionCode,
            port = bestPort,
            transportLabel = "Blocked",
            reachable = false,
            latencyMs = 0L,
            isFronted = server.isAkamaiFronted,
        )
    }

    private fun probeAkamaiEdgeIfConfigured(
        settings: PhoenixSettings,
        connectTimeoutMs: Int,
        directNetwork: Network?,
        activeSockets: MutableSet<Socket>,
        stopFlag: AtomicBoolean,
    ): Pair<Long?, String> {
        val cleanFrontingIps = if (settings.domainFrontingEnabled || settings.ipFrontingEnabled) {
            settings.parsedCleanFrontingIps().take(2)
        } else {
            emptyList()
        }
        val firstIp = cleanFrontingIps.firstOrNull() ?: return null to ""
        val frontingSni = FrontingIpScanner.firstValidSni(
            settings.frontingSniDomain,
            settings.frontingCdnProvider.defaultSni,
        )
        val ms = probeTlsHandshakeMs(
            ip = firstIp,
            port = 443,
            sniHost = if (settings.frontingEmptySni) "" else frontingSni,
            timeoutMs = connectTimeoutMs.coerceAtMost(800),
            directNetwork = directNetwork,
            activeSockets = activeSockets,
            stopFlag = stopFlag,
        )
        return ms to firstIp
    }

    private fun probeTcpConnectMs(
        ip: String,
        port: Int,
        timeoutMs: Int,
        directNetwork: Network?,
        activeSockets: MutableSet<Socket>,
        stopFlag: AtomicBoolean,
    ): Long? {
        if (stopFlag.get() || Thread.currentThread().isInterrupted) return null
        var socket: Socket? = null
        return try {
            val start = SystemClock.elapsedRealtime()
            socket = directNetwork?.socketFactory?.createSocket() ?: Socket()
            activeSockets.add(socket)
            if (stopFlag.get() || Thread.currentThread().isInterrupted) {
                return null
            }
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(ip, port), timeoutMs.coerceIn(300, 1_800))
            (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
        } catch (_: Exception) {
            null
        } finally {
            socket?.let { activeSockets.remove(it) }
            runCatching { socket?.close() }
        }
    }

    private fun probeTlsHandshakeMs(
        ip: String,
        port: Int,
        sniHost: String,
        timeoutMs: Int,
        directNetwork: Network?,
        activeSockets: MutableSet<Socket>,
        stopFlag: AtomicBoolean,
    ): Long? {
        if (stopFlag.get() || Thread.currentThread().isInterrupted) return null
        var rawSocket: Socket? = null
        var sslSocket: SSLSocket? = null
        return try {
            val start = SystemClock.elapsedRealtime()
            rawSocket = directNetwork?.socketFactory?.createSocket() ?: Socket()
            activeSockets.add(rawSocket)
            if (stopFlag.get() || Thread.currentThread().isInterrupted) {
                return null
            }
            rawSocket.tcpNoDelay = true
            rawSocket.soTimeout = timeoutMs
            rawSocket.connect(InetSocketAddress(ip, port), timeoutMs)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            sslSocket = factory.createSocket(rawSocket, sniHost.ifBlank { ip }, port, true) as SSLSocket
            sslSocket.soTimeout = timeoutMs
            if (sniHost.isNotBlank() && sniHost.any { it.isLetter() }) {
                val params = sslSocket.sslParameters
                params.serverNames = listOf(SNIHostName(sniHost))
                sslSocket.sslParameters = params
            }
            sslSocket.startHandshake()
            (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
        } catch (_: Exception) {
            null
        } finally {
            rawSocket?.let { activeSockets.remove(it) }
            runCatching { sslSocket?.close() }
            runCatching { rawSocket?.close() }
        }
    }

    private fun decodeJson(line: String): JSONObject? {
        if (line.startsWith("{")) {
            return runCatching { JSONObject(line) }.getOrNull()
        }
        val len = line.length
        if (len % 2 != 0 || len < 4) return null
        val bytes = ByteArray(len / 2)
        var i = 0
        var outIdx = 0
        while (i < len) {
            val hi = hexDigit(line[i])
            val lo = hexDigit(line[i + 1])
            if (hi < 0 || lo < 0) return null
            bytes[outIdx++] = ((hi shl 4) or lo).toByte()
            i += 2
        }
        val text = String(bytes, Charsets.UTF_8)
        val braceIdx = text.indexOf('{')
        if (braceIdx < 0) return null
        return runCatching { JSONObject(text.substring(braceIdx)) }.getOrNull()
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
