package com.example.data

import android.content.Context
import android.os.SystemClock
import com.example.model.CountryProbeResult
import com.example.model.CountryRaceState
import com.example.model.PhoenixSettings
import com.example.vpn.PsiphonConfigBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class CountryRaceSummary(
    val durationMs: Long,
    val results: List<CountryProbeResult>,
    val resultsByRegion: Map<String, CountryProbeResult>,
    val rankedReachableRegions: List<String>,
    val verifiedReachableServerIps: Set<String>,
)

/**
 * Parallel per-country reachability tester.
 *
 * Launches ONE dedicated thread per available country simultaneously so ALL countries in the
 * available Psiphon server list are tested in parallel at the exact same time instead of testing
 * one country sequentially and wasting user time on unreachable regions.
 */
object ParallelCountryTester {

    private val EXCLUDED_REGIONS = setOf("IL", "IR")

    private data class ServerCandidate(
        val ipAddress: String,
        val ports: List<Pair<Int, String>>,
        val hasFronting: Boolean,
    )

    @Volatile
    private var cachedRawKey: String? = null

    @Volatile
    private var cachedByRegion: Map<String, List<ServerCandidate>> = emptyMap()

    /**
     * Parses & caches Psiphon server entries grouped by 2-letter ISO region code.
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
            val hasFronting = json.has("meekFrontingDomain") ||
                json.has("meekFrontingHost") ||
                (caps != null && (0 until caps.length()).any { idx ->
                    caps.optString(idx).startsWith("FRONTED-", ignoreCase = true)
                })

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
                    ipAddress = ip,
                    ports = ports,
                    hasFronting = hasFronting,
                ),
            )
        }
        cachedRawKey = raw
        cachedByRegion = grouped
        return grouped
    }

    /**
     * Tests EVERY available country simultaneously by launching 1 dedicated thread per country.
     *
     * @param extraAvailableRegions Optional regions dynamically reported by Psiphon telemetry.
     * @param connectTimeoutMs Per-socket TCP/TLS connect timeout for fast parallel evaluation.
     * @param onProgress Live callback invoked as each country's thread completes.
     */
    suspend fun testAllCountriesInParallel(
        context: Context,
        settings: PhoenixSettings,
        extraAvailableRegions: List<String> = emptyList(),
        connectTimeoutMs: Int = 1_350,
        onProgress: (CountryRaceState) -> Unit = {},
    ): CountryRaceSummary = withContext(Dispatchers.IO) {
        val startedAt = SystemClock.elapsedRealtime()
        val byRegion = loadCandidatesByRegion(context, settings)

        // Build complete deduplicated list of available countries (excluding IL / IR)
        val regionOrder = LinkedHashSet<String>()
        // Prioritize user's preferred or last region first in iteration order (all launch simultaneously anyway)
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
            val emptyState = CountryRaceState(isTesting = false)
            onProgress(emptyState)
            return@withContext CountryRaceSummary(
                durationMs = 0L,
                results = emptyList(),
                resultsByRegion = emptyMap(),
                rankedReachableRegions = emptyList(),
                verifiedReachableServerIps = emptySet(),
            )
        }

        val totalCountries = countries.size
        val completedCounter = AtomicInteger(0)
        val reachableCounter = AtomicInteger(0)
        val fastestRef = AtomicReference<CountryProbeResult?>(null)
        val liveMap = ConcurrentHashMap<String, CountryProbeResult>()

        onProgress(
            CountryRaceState(
                isTesting = true,
                completedCount = 0,
                totalCount = totalCountries,
                reachableCount = 0,
                resultsByRegion = emptyMap(),
            ),
        )

        // Pre-probe Akamai clean IP once (if fronting is enabled and clean IPs exist) so fronted-capable
        // countries know if the Akamai edge path is reachable even when direct Psiphon server IPs are blocked.
        val cleanFrontingIps = if (settings.domainFrontingEnabled || settings.ipFrontingEnabled) {
            settings.parsedCleanFrontingIps().take(2)
        } else {
            emptyList()
        }
        val frontingSni = FrontingIpScanner.firstValidSni(
            settings.frontingSniDomain,
            settings.frontingCdnProvider.defaultSni,
        )

        // Launch ONE dedicated thread per available country — ALL countries start simultaneously!
        val threadIndex = AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(totalCountries.coerceIn(1, 64)) { runnable ->
            val idx = threadIndex.getAndIncrement()
            val label = countries.getOrNull(idx) ?: idx.toString()
            Thread(runnable, "phoenix-country-$label").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }

        try {
            val frontingEdgeLatencyMs = if (cleanFrontingIps.isNotEmpty()) {
                probeTlsHandshakeMs(
                    ip = cleanFrontingIps.first(),
                    port = 443,
                    sniHost = if (settings.frontingEmptySni) "" else frontingSni,
                    timeoutMs = connectTimeoutMs.coerceAtMost(1_100),
                )
            } else {
                null
            }

            val tasks = countries.map { regionCode ->
                Callable<CountryProbeResult> {
                    val candidates = byRegion[regionCode].orEmpty()
                    val result = probeSingleCountry(
                        regionCode = regionCode,
                        candidates = candidates,
                        connectTimeoutMs = connectTimeoutMs,
                        frontingEdgeLatencyMs = frontingEdgeLatencyMs,
                        cleanFrontingIp = cleanFrontingIps.firstOrNull().orEmpty(),
                    )
                    liveMap[regionCode] = result
                    val done = completedCounter.incrementAndGet()
                    if (result.reachable) {
                        reachableCounter.incrementAndGet()
                        while (true) {
                            val cur = fastestRef.get()
                            if (cur != null && cur.latencyMs <= result.latencyMs) break
                            if (fastestRef.compareAndSet(cur, result)) break
                        }
                    }
                    val fastest = fastestRef.get()
                    onProgress(
                        CountryRaceState(
                            isTesting = done < totalCountries,
                            completedCount = done,
                            totalCount = totalCountries,
                            reachableCount = reachableCounter.get(),
                            fastestRegionCode = fastest?.regionCode.orEmpty(),
                            fastestLatencyMs = fastest?.latencyMs ?: 0L,
                            resultsByRegion = HashMap(liveMap),
                        ),
                    )
                    result
                }
            }

            val futures = executor.invokeAll(tasks)
            val allResults = futures.mapNotNull { f ->
                runCatching { f.get() }.getOrNull()
            }

            val sorted = allResults.sortedWith(
                compareByDescending<CountryProbeResult> { it.reachable }
                    .thenBy { if (it.reachable) it.latencyMs else Long.MAX_VALUE }
                    .thenBy { it.regionCode },
            )
            val finalMap = LinkedHashMap<String, CountryProbeResult>(sorted.size)
            sorted.forEach { finalMap[it.regionCode] = it }

            val reachableSorted = sorted.filter { it.reachable }
            val fastest = reachableSorted.firstOrNull()
            val finalState = CountryRaceState(
                isTesting = false,
                completedCount = totalCountries,
                totalCount = totalCountries,
                reachableCount = reachableSorted.size,
                fastestRegionCode = fastest?.regionCode.orEmpty(),
                fastestLatencyMs = fastest?.latencyMs ?: 0L,
                resultsByRegion = finalMap,
            )
            onProgress(finalState)

            CountryRaceSummary(
                durationMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L),
                results = sorted,
                resultsByRegion = finalMap,
                rankedReachableRegions = reachableSorted.map { it.regionCode },
                verifiedReachableServerIps = reachableSorted
                    .mapNotNull { it.bestServerIp.takeIf { ip -> ip.isNotBlank() } }
                    .toSet(),
            )
        } finally {
            runCatching { executor.shutdownNow() }
        }
    }

    private fun probeSingleCountry(
        regionCode: String,
        candidates: List<ServerCandidate>,
        connectTimeoutMs: Int,
        frontingEdgeLatencyMs: Long?,
        cleanFrontingIp: String,
    ): CountryProbeResult {
        val hasFronted = candidates.any { it.hasFronting }
        if (candidates.isEmpty()) {
            return if (frontingEdgeLatencyMs != null) {
                CountryProbeResult(
                    regionCode = regionCode,
                    reachable = true,
                    latencyMs = frontingEdgeLatencyMs + 40L,
                    transportLabel = "Akamai-Front",
                    bestServerIp = cleanFrontingIp,
                    serverCount = 0,
                    hasFrontedEntries = true,
                )
            } else {
                CountryProbeResult(
                    regionCode = regionCode,
                    reachable = false,
                    latencyMs = 0L,
                    transportLabel = "No servers",
                    serverCount = 0,
                    hasFrontedEntries = false,
                )
            }
        }

        // Sample up to 3 distinct servers in this country (preferring port 443 / fronted-capable entries)
        val picked = candidates
            .sortedByDescending { c ->
                (if (c.ports.any { it.first == 443 }) 2 else 0) + (if (c.hasFronting) 1 else 0)
            }
            .take(3)

        var bestMs = Long.MAX_VALUE
        var bestIp = ""
        var bestLabel = ""

        for ((idx, server) in picked.withIndex()) {
            if (Thread.currentThread().isInterrupted) break
            // Probe up to 2 primary ports per server
            val portsToTry = server.ports.take(2)
            for ((port, label) in portsToTry) {
                if (Thread.currentThread().isInterrupted) break
                val perProbeTimeout = if (idx == 0) connectTimeoutMs else (connectTimeoutMs * 3) / 4
                val rtt = probeTcpConnectMs(server.ipAddress, port, perProbeTimeout)
                if (rtt != null && rtt < bestMs) {
                    bestMs = rtt
                    bestIp = server.ipAddress
                    bestLabel = label
                    // Fast exit for this country's thread as soon as we verify a crisp reachable server!
                    if (rtt <= 450L) {
                        return CountryProbeResult(
                            regionCode = regionCode,
                            reachable = true,
                            latencyMs = bestMs,
                            transportLabel = bestLabel,
                            bestServerIp = bestIp,
                            serverCount = candidates.size,
                            hasFrontedEntries = hasFronted,
                        )
                    }
                }
            }
            if (bestMs < Long.MAX_VALUE) break
        }

        if (bestMs < Long.MAX_VALUE) {
            return CountryProbeResult(
                regionCode = regionCode,
                reachable = true,
                latencyMs = bestMs,
                transportLabel = bestLabel,
                bestServerIp = bestIp,
                serverCount = candidates.size,
                hasFrontedEntries = hasFronted,
            )
        }

        // Fallback: if direct Psiphon server IPs in this country are blocked by carrier DPI,
        // countries with Akamai fronted server entries remain reachable via the verified Akamai edge IP!
        if (hasFronted && frontingEdgeLatencyMs != null) {
            return CountryProbeResult(
                regionCode = regionCode,
                reachable = true,
                latencyMs = frontingEdgeLatencyMs,
                transportLabel = "Akamai-Front",
                bestServerIp = cleanFrontingIp,
                serverCount = candidates.size,
                hasFrontedEntries = true,
            )
        }

        return CountryProbeResult(
            regionCode = regionCode,
            reachable = false,
            latencyMs = 0L,
            transportLabel = "Blocked",
            serverCount = candidates.size,
            hasFrontedEntries = hasFronted,
        )
    }

    private fun probeTcpConnectMs(ip: String, port: Int, timeoutMs: Int): Long? {
        var socket: Socket? = null
        return try {
            val start = SystemClock.elapsedRealtime()
            socket = Socket()
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(ip, port), timeoutMs.coerceIn(400, 3_000))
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
