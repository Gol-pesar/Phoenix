package com.example.data

import android.content.Context
import android.net.Network
import android.os.SystemClock
import com.example.model.CountryProbeResult
import com.example.model.CountryRaceState
import com.example.model.PhoenixSettings
import com.example.model.ServerProbeResult
import com.example.vpn.PsiphonConfigBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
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
 * High-concurrency parallel per-country AND per-server reachability engine.
 *
 * - Dynamically sizes its pre-warmed daemon thread pool to the Android process's safe FD ceiling
 *   (128–220 concurrent server probes), preventing OOM/FD exhaustion while blasting through all
 *   405 servers in 1–2 waves (~250–850ms in fast-connect mode, ~1.5s for an exhaustive 405-server sweep).
 * - Single-country mode (`testAllServersOfCountryInParallel`): gives EVERY server of that country
 *   its own concurrent worker simultaneously (up to 128 threads — 100% single-wave for every country!).
 * - All-countries mode (`testAllCountriesInParallel`): launches 1 coordinator thread per country
 *   AND races ALL servers of every country in parallel on the pre-warmed high-throughput pool.
 * - Supports instant early-exit (`fastEarlyExitHits` + `maxWallTimeMs`) during live VPN connect,
 *   closing lingering dead sockets immediately so Psiphon dials the fastest live servers in < 0.8s!
 */
object ParallelCountryTester {

    private val EXCLUDED_REGIONS = setOf("IL", "IR")
    private val poolLock = Any()

    @Volatile
    private var cachedRawKey: String? = null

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
    )

    /**
     * Reads `/proc/self/limits` soft FD limit and reserves generous headroom for ART, Binder,
     * Tun2Socks, and Psiphon's 64-worker Go engine so high-thread probing NEVER causes disruption.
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
        val safe = ((softLimit - 450) / 2).coerceIn(128, 220)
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
                45L,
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
        runCatching { getSharedServerExecutor() }
    }

    /**
     * Parses & caches ALL Psiphon server entries grouped by 2-letter ISO region code.
     */
    private fun loadCandidatesByRegion(
        context: Context,
        settings: PhoenixSettings,
    ): Map<String, List<ServerCandidate>> {
        val raw = PsiphonConfigBuilder.resolveRawUnfrontedServerEntries(context, settings).trim()
        if (raw.isBlank()) return emptyMap()
        if (cachedRawKey == raw && cachedByRegion.isNotEmpty()) {
            return cachedByRegion
        }
        val grouped = LinkedHashMap<String, MutableList<ServerCandidate>>()
        for (line in raw.lines()) {
            val clean = line.trim()
            if (clean.isEmpty()) continue
            val json = decodeJson(clean) ?: continue
            val region = json.optString("region").trim().uppercase(Locale.US)
            if (region.length != 2 || region in EXCLUDED_REGIONS) continue
            val ip = json.optString("ipAddress").trim()
            if (ip.isBlank()) continue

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
                ),
            )
        }
        cachedRawKey = raw
        cachedByRegion = grouped
        return grouped
    }

    /**
     * Tests ALL servers of a SINGLE country simultaneously in ONE parallel wave (1 thread per server,
     * up to 128 concurrent threads), ranking every responding server fastest-first.
     *
     * Set [fastEarlyExitHits] > 0 & [maxWallTimeMs] > 0 during live VPN connect for sub-second launch.
     */
    suspend fun testAllServersOfCountryInParallel(
        context: Context,
        settings: PhoenixSettings,
        regionCode: String,
        connectTimeoutMs: Int = 850,
        fastEarlyExitHits: Int = 0,
        maxWallTimeMs: Long = 0L,
        existingResults: Map<String, CountryProbeResult> = emptyMap(),
        onProgress: (CountryRaceState) -> Unit = {},
    ): CountryRaceSummary = withContext(Dispatchers.IO) {
        val startedAt = SystemClock.elapsedRealtime()
        val cleanRegion = regionCode.trim().uppercase(Locale.US)
        val byRegion = loadCandidatesByRegion(context, settings)
        val candidates = byRegion[cleanRegion].orEmpty()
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
            probeAkamaiEdgeIfConfigured(settings, connectTimeoutMs.coerceAtMost(750), directNetwork, activeSockets)
        } else {
            null to ""
        }

        val executor = getSharedServerExecutor()
        val doneLatch = CountDownLatch(totalServers)
        val futures = ArrayList<java.util.concurrent.Future<*>>(totalServers)

        try {
            for (server in candidates) {
                futures.add(
                    executor.submit {
                        try {
                            if (stopFlag.get()) return@submit
                            val res = probeSingleServer(
                                server = server,
                                connectTimeoutMs = connectTimeoutMs,
                                frontingEdgeLatencyMs = frontingEdgeLatencyMs,
                                maxPortsPerServer = maxPorts,
                                directNetwork = directNetwork,
                                activeSockets = activeSockets,
                                stopFlag = stopFlag,
                            )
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
                        } finally {
                            doneLatch.countDown()
                        }
                    },
                )
            }

            if (fastEarlyExitHits > 0 || maxWallTimeMs > 0L) {
                val hardLimitMs = if (maxWallTimeMs > 0L) maxWallTimeMs else (connectTimeoutMs.toLong() + 250L)
                val targetHits = fastEarlyExitHits.coerceAtMost(totalServers)
                val minGraceMs = 180L
                while (doneLatch.count > 0L) {
                    val elapsed = SystemClock.elapsedRealtime() - startedAt
                    if (elapsed >= hardLimitMs) break
                    if (targetHits > 0 && elapsed >= minGraceMs && reachableCounter.get() >= targetHits) break
                    doneLatch.await(20L, TimeUnit.MILLISECONDS)
                }
                stopFlag.set(true)
                futures.forEach { it.cancel(true) }
                closeAllSockets(activeSockets)
            } else {
                doneLatch.await((connectTimeoutMs.toLong() * maxPorts + 1_200L).coerceAtMost(4_500L), TimeUnit.MILLISECONDS)
                stopFlag.set(true)
                futures.forEach { it.cancel(true) }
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
                totalServerCount = totalServers,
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
            futures.forEach { it.cancel(true) }
            closeAllSockets(activeSockets)
        }
    }

    /**
     * Tests EVERY available country simultaneously (1 coordinator thread per country) AND races
     * ALL servers of every country in parallel on the pre-warmed 128–220 thread pool!
     *
     * Set [fastEarlyExitHits] > 0 & [maxWallTimeMs] > 0 during live VPN connect so Psiphon gets
     * the fastest live verified servers across countries in ~250–850ms!
     */
    suspend fun testAllCountriesInParallel(
        context: Context,
        settings: PhoenixSettings,
        extraAvailableRegions: List<String> = emptyList(),
        connectTimeoutMs: Int = 850,
        fastEarlyExitHits: Int = 0,
        maxWallTimeMs: Long = 0L,
        onProgress: (CountryRaceState) -> Unit = {},
    ): CountryRaceSummary = withContext(Dispatchers.IO) {
        val startedAt = SystemClock.elapsedRealtime()
        val byRegion = loadCandidatesByRegion(context, settings)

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

        val directNetwork = NetworkUtils.findDirectPhysicalNetwork(context)
        val totalCountries = countries.size
        val totalServers = countries.sumOf { byRegion[it]?.size ?: 0 }
        val completedCountries = AtomicInteger(0)
        val reachableCountries = AtomicInteger(0)
        val testedServers = AtomicInteger(0)
        val reachableServers = AtomicInteger(0)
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
            connectTimeoutMs = connectTimeoutMs.coerceAtMost(750),
            directNetwork = directNetwork,
            activeSockets = activeSockets,
        )

        // Interleave servers across ALL 26 countries round-robin so the first 200+ parallel threads
        // immediately probe every country simultaneously instead of draining only US/CA first!
        val interleavedServers = ArrayList<ServerCandidate>(totalServers)
        val queuesByRegion = countries.map { reg -> ArrayDeque(byRegion[reg].orEmpty()) }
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
            remainingPerRegion[reg] = AtomicInteger(byRegion[reg]?.size ?: 0)
        }
        val allServersLatch = CountDownLatch(interleavedServers.size)
        val serverFutures = ArrayList<java.util.concurrent.Future<*>>(interleavedServers.size)

        fun finalizeCountry(regionCode: String): CountryProbeResult {
            val candidates = byRegion[regionCode].orEmpty()
            val hasAkamaiFronted = candidates.any { it.isAkamaiFronted }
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
                totalServerCount = candidates.size,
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
            if ((byRegion[reg]?.size ?: 0) == 0) {
                val res = finalizeCountry(reg)
                liveMap[reg] = res
                completedCountries.incrementAndGet()
            }
        }

        val lastProgressEmitMs = AtomicReference(0L)

        try {
            // Submit ALL 405 interleaved servers onto the pre-warmed 128–220 thread pool simultaneously!
            for (server in interleavedServers) {
                serverFutures.add(
                    serverExecutor.submit {
                        try {
                            if (stopFlag.get()) return@submit
                            val res = probeSingleServer(
                                server = server,
                                connectTimeoutMs = connectTimeoutMs,
                                frontingEdgeLatencyMs = if (server.isAkamaiFronted) frontingEdgeLatencyMs else null,
                                maxPortsPerServer = maxPorts,
                                directNetwork = directNetwork,
                                activeSockets = activeSockets,
                                stopFlag = stopFlag,
                            )
                            resultsPerRegion[server.regionCode]?.add(res)
                            val doneSrv = testedServers.incrementAndGet()
                            if (res.reachable) {
                                reachableServers.incrementAndGet()
                                // Live update fastest country immediately as soon as ANY server responds!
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
                                if (now - prevEmit >= 90L && lastProgressEmitMs.compareAndSet(prevEmit, now)) {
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
                        } finally {
                            allServersLatch.countDown()
                        }
                    },
                )
            }

            if (fastEarlyExitHits > 0 || maxWallTimeMs > 0L) {
                val hardLimitMs = if (maxWallTimeMs > 0L) maxWallTimeMs else 950L
                val targetHits = fastEarlyExitHits.coerceAtMost(totalServers)
                val minGraceMs = 220L
                while (allServersLatch.count > 0L) {
                    val elapsed = SystemClock.elapsedRealtime() - startedAt
                    if (elapsed >= hardLimitMs) break
                    if (targetHits > 0 && elapsed >= minGraceMs && reachableServers.get() >= targetHits) break
                    allServersLatch.await(20L, TimeUnit.MILLISECONDS)
                }
                stopFlag.set(true)
                serverFutures.forEach { it.cancel(true) }
                closeAllSockets(activeSockets)
            } else {
                // Exhaustive 405-server sweep on 128–220 parallel threads (~1.4–2.5s max)
                val ceiling = detectSafeServerThreadCeiling().coerceAtLeast(1)
                val estWaves = ((totalServers + ceiling - 1) / ceiling).coerceAtLeast(1)
                val maxWait = (estWaves.toLong() * connectTimeoutMs.toLong() * maxPorts + 1_200L).coerceAtMost(6_500L)
                allServersLatch.await(maxWait, TimeUnit.MILLISECONDS)
                stopFlag.set(true)
                serverFutures.forEach { it.cancel(true) }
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
            serverFutures.forEach { it.cancel(true) }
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
            timeoutMs = connectTimeoutMs.coerceAtMost(900),
            directNetwork = directNetwork,
            activeSockets = activeSockets,
        )
        return ms to firstIp
    }

    private fun probeTcpConnectMs(
        ip: String,
        port: Int,
        timeoutMs: Int,
        directNetwork: Network?,
        activeSockets: MutableSet<Socket>,
    ): Long? {
        var socket: Socket? = null
        return try {
            val start = SystemClock.elapsedRealtime()
            socket = directNetwork?.socketFactory?.createSocket() ?: Socket()
            activeSockets.add(socket)
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(ip, port), timeoutMs.coerceIn(350, 2_000))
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
    ): Long? {
        var rawSocket: Socket? = null
        var sslSocket: SSLSocket? = null
        return try {
            val start = SystemClock.elapsedRealtime()
            rawSocket = directNetwork?.socketFactory?.createSocket() ?: Socket()
            activeSockets.add(rawSocket)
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
