package com.example.data

import android.content.Context
import android.os.SystemClock
import com.example.model.CountryProbeResult
import com.example.model.CountryRaceState
import com.example.model.PhoenixSettings
import com.example.model.ServerProbeResult
import com.example.vpn.PsiphonConfigBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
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
 * Parallel per-country AND per-server reachability tester.
 *
 * - Single country mode (`testAllServersOfCountryInParallel`): launches parallel threads across ALL
 *   servers of that country simultaneously (e.g. all 17 servers of FR, all 37 of GB, all 40 of DE,
 *   all 76 of US) and ranks every reachable server by lowest latency.
 * - All countries mode (`testAllCountriesInParallel`): launches ONE dedicated coordinator thread per
 *   available country simultaneously AND tests ALL servers of every country in parallel on a bounded
 *   high-throughput worker pool so neither single countries nor individual servers wait sequentially.
 */
object ParallelCountryTester {

    private val EXCLUDED_REGIONS = setOf("IL", "IR")

    private data class ServerCandidate(
        val regionCode: String,
        val ipAddress: String,
        val ports: List<Pair<Int, String>>,
        val isAkamaiFronted: Boolean,
    )

    @Volatile
    private var cachedRawKey: String? = null

    @Volatile
    private var cachedByRegion: Map<String, List<ServerCandidate>> = emptyMap()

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
     * Tests ALL servers of a SINGLE country simultaneously in parallel (1 worker thread per server,
     * capped safely at 48 concurrent threads), returning every reachable server ranked fastest-first.
     */
    suspend fun testAllServersOfCountryInParallel(
        context: Context,
        settings: PhoenixSettings,
        regionCode: String,
        connectTimeoutMs: Int = 1_150,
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
                    reachableCount = if (emptyResult.reachable) 1 else 0,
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

        val testedCounter = AtomicInteger(0)
        val reachableCounter = AtomicInteger(0)
        val fastestServerRef = AtomicReference<ServerProbeResult?>(null)
        val mergedInitial = LinkedHashMap(existingResults)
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
            probeAkamaiEdgeIfConfigured(settings, connectTimeoutMs)
        } else {
            null to ""
        }

        val threadIdx = AtomicInteger(0)
        val poolSize = totalServers.coerceIn(1, 48)
        val executor = Executors.newFixedThreadPool(poolSize) { runnable ->
            Thread(runnable, "phoenix-srv-$cleanRegion-${threadIdx.incrementAndGet()}").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }

        try {
            val tasks = candidates.map { server ->
                Callable<ServerProbeResult> {
                    val res = probeSingleServer(
                        server = server,
                        connectTimeoutMs = connectTimeoutMs,
                        frontingEdgeLatencyMs = frontingEdgeLatencyMs,
                    )
                    val done = testedCounter.incrementAndGet()
                    if (res.reachable) {
                        reachableCounter.incrementAndGet()
                        while (true) {
                            val cur = fastestServerRef.get()
                            if (cur != null && cur.latencyMs <= res.latencyMs) break
                            if (fastestServerRef.compareAndSet(cur, res)) break
                        }
                    }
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
                    res
                }
            }

            val allServerResults = executor.invokeAll(tasks).mapNotNull { f ->
                runCatching { f.get() }.getOrNull()
            }.sortedWith(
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
                    testedServersCount = totalServers,
                    totalServersCount = totalServers,
                    reachableServersCount = countryResult.reachableServerCount,
                    fastestRegionCode = if (countryResult.reachable) cleanRegion else "",
                    fastestLatencyMs = countryResult.latencyMs,
                    resultsByRegion = finalMap,
                ),
            )

            CountryRaceSummary(
                durationMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L),
                totalServersTested = totalServers,
                reachableServersCount = countryResult.reachableServerCount,
                results = listOf(countryResult),
                resultsByRegion = finalMap,
                rankedReachableRegions = if (countryResult.reachable) listOf(cleanRegion) else emptyList(),
                verifiedReachableServerIps = countryResult.reachableServerIps,
            )
        } finally {
            runCatching { executor.shutdownNow() }
        }
    }

    /**
     * Tests EVERY available country simultaneously (1 dedicated coordinator thread per country)
     * AND probes ALL servers of every country in parallel on a bounded server worker pool!
     */
    suspend fun testAllCountriesInParallel(
        context: Context,
        settings: PhoenixSettings,
        extraAvailableRegions: List<String> = emptyList(),
        connectTimeoutMs: Int = 1_150,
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

        val totalCountries = countries.size
        val totalServers = countries.sumOf { byRegion[it]?.size ?: 0 }
        val completedCountries = AtomicInteger(0)
        val reachableCountries = AtomicInteger(0)
        val testedServers = AtomicInteger(0)
        val reachableServers = AtomicInteger(0)
        val fastestCountryRef = AtomicReference<CountryProbeResult?>(null)
        val liveMap = ConcurrentHashMap<String, CountryProbeResult>()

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

        val (frontingEdgeLatencyMs, cleanFrontingIp) = probeAkamaiEdgeIfConfigured(settings, connectTimeoutMs)

        // 1 dedicated thread per country (ALL countries start simultaneously!)
        val countryThreadIdx = AtomicInteger(0)
        val countryExecutor = Executors.newFixedThreadPool(totalCountries.coerceIn(1, 32)) { runnable ->
            val idx = countryThreadIdx.getAndIncrement()
            val label = countries.getOrNull(idx) ?: idx.toString()
            Thread(runnable, "phoenix-country-$label").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }

        // Shared parallel server-probe pool so ALL servers inside EVERY country run simultaneously
        // without creating 405 raw OS threads or saturating Android memory/FD limits.
        val serverThreadIdx = AtomicInteger(0)
        val serverPoolSize = totalServers.coerceIn(1, 64)
        val serverExecutor: ExecutorService = Executors.newFixedThreadPool(serverPoolSize) { runnable ->
            Thread(runnable, "phoenix-srv-worker-${serverThreadIdx.incrementAndGet()}").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }

        try {
            val countryTasks = countries.map { regionCode ->
                Callable<CountryProbeResult> {
                    val candidates = byRegion[regionCode].orEmpty()
                    val hasAkamaiFronted = candidates.any { it.isAkamaiFronted }

                    // Submit ALL servers of this country in parallel to the server worker pool!
                    val serverFutures = candidates.map { server ->
                        serverExecutor.submit(
                            Callable<ServerProbeResult> {
                                val res = probeSingleServer(
                                    server = server,
                                    connectTimeoutMs = connectTimeoutMs,
                                    frontingEdgeLatencyMs = if (server.isAkamaiFronted) frontingEdgeLatencyMs else null,
                                )
                                testedServers.incrementAndGet()
                                if (res.reachable) {
                                    reachableServers.incrementAndGet()
                                }
                                res
                            },
                        )
                    }

                    val serverResults = serverFutures.mapNotNull { f ->
                        runCatching { f.get() }.getOrNull()
                    }.sortedWith(
                        compareByDescending<ServerProbeResult> { it.reachable }
                            .thenBy { if (it.reachable) it.latencyMs else Long.MAX_VALUE }
                            .thenBy { it.ip },
                    )

                    val reachableList = serverResults.filter { it.reachable }
                    val countryResult = buildCountryResult(
                        regionCode = regionCode,
                        totalServerCount = candidates.size,
                        hasAkamaiFronted = hasAkamaiFronted,
                        allServerResults = serverResults,
                        reachableServers = reachableList,
                        bestServer = reachableList.firstOrNull(),
                        frontingEdgeLatencyMs = if (hasAkamaiFronted) frontingEdgeLatencyMs else null,
                        cleanFrontingIp = cleanFrontingIp,
                    )

                    liveMap[regionCode] = countryResult
                    val doneCount = completedCountries.incrementAndGet()
                    if (countryResult.reachable) {
                        reachableCountries.incrementAndGet()
                        while (true) {
                            val cur = fastestCountryRef.get()
                            if (cur != null && cur.latencyMs <= countryResult.latencyMs) break
                            if (fastestCountryRef.compareAndSet(cur, countryResult)) break
                        }
                    }
                    val fastest = fastestCountryRef.get()
                    onProgress(
                        CountryRaceState(
                            isTesting = doneCount < totalCountries,
                            targetRegionCode = "",
                            completedCount = doneCount,
                            totalCount = totalCountries,
                            reachableCount = reachableCountries.get(),
                            testedServersCount = testedServers.get(),
                            totalServersCount = totalServers,
                            reachableServersCount = reachableServers.get(),
                            fastestRegionCode = fastest?.regionCode.orEmpty(),
                            fastestLatencyMs = fastest?.latencyMs ?: 0L,
                            resultsByRegion = HashMap(liveMap),
                        ),
                    )
                    countryResult
                }
            }

            val allResults = countryExecutor.invokeAll(countryTasks).mapNotNull { f ->
                runCatching { f.get() }.getOrNull()
            }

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
                    testedServersCount = totalServers,
                    totalServersCount = totalServers,
                    reachableServersCount = allReachableServerResults.size,
                    fastestRegionCode = fastest?.regionCode.orEmpty(),
                    fastestLatencyMs = fastest?.latencyMs ?: 0L,
                    resultsByRegion = finalMap,
                ),
            )

            CountryRaceSummary(
                durationMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L),
                totalServersTested = totalServers,
                reachableServersCount = allReachableServerResults.size,
                results = sorted,
                resultsByRegion = finalMap,
                rankedReachableRegions = reachableCountryList.map { it.regionCode },
                verifiedReachableServerIps = orderedVerifiedIps,
            )
        } finally {
            runCatching { countryExecutor.shutdownNow() }
            runCatching { serverExecutor.shutdownNow() }
        }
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
    ): ServerProbeResult {
        var bestMs = Long.MAX_VALUE
        var bestPort = server.ports.firstOrNull()?.first ?: 443
        var bestLabel = server.ports.firstOrNull()?.second ?: "443/TCP"

        for ((port, label) in server.ports.take(2)) {
            if (Thread.currentThread().isInterrupted) break
            val rtt = probeTcpConnectMs(server.ipAddress, port, connectTimeoutMs)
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
            timeoutMs = connectTimeoutMs.coerceAtMost(1_100),
        )
        return ms to firstIp
    }

    private fun probeTcpConnectMs(ip: String, port: Int, timeoutMs: Int): Long? {
        var socket: Socket? = null
        return try {
            val start = SystemClock.elapsedRealtime()
            socket = Socket()
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(ip, port), timeoutMs.coerceIn(400, 2_500))
            (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun probeTlsHandshakeMs(
        ip: String,
        port: Int,
        sniHost: String,
        timeoutMs: Int,
    ): Long? {
        var rawSocket: Socket? = null
        var sslSocket: SSLSocket? = null
        return try {
            val start = SystemClock.elapsedRealtime()
            rawSocket = Socket()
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
