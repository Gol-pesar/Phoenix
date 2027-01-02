package com.example.data

import android.net.Network
import com.example.model.AkamaiIpRanges
import com.example.model.FrontingCdnProvider
import com.example.model.IpScanProgress
import com.example.model.ScannedIpResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

data class FrontingScanConfig(
    val provider: FrontingCdnProvider = FrontingCdnProvider.AKAMAI,
    val cidrs: List<String>,
    val sniDomain: String,
    val emptySni: Boolean,
    val meekFrontingHost: String,
    val maxTargets: Int = 200,
    val timeoutMs: Int = 1000,
    val concurrency: Int = 200,
    val directNetwork: Network? = null,
    val sniCandidates: List<String> = emptyList(),
    val includeIpv6: Boolean = false,
    val prioritizeIpv6: Boolean = false,
    val ipv6Only: Boolean = false,
    val dnsResolvers: List<String> = emptyList(),
    val useDpiFragmentation: Boolean = true,
)

object FrontingIpScanner {

    /** Safety cap when the user sets timeout to 0 ms (unlimited / OS default) so dead sockets cannot leak threads. */
    internal const val UNLIMITED_TIMEOUT_SAFETY_CAP_MS = 10_000

    private val iranBlockpageMarkers = listOf(
        "10.10.34.",
        "peyvandha",
        "internet.ir",
        "dci.ir",
        "mci.ir/block",
    )

    /**
     * System-CA-validated SSLSocketFactory for Akamai edge probing.
     * Validates real CA chains (DigiCert/GlobalSign/Sectigo) to stay 100% Google Play Protect compliant
     * and automatically reject spoofed self-signed ISP MITM certificates, while allowing direct-IP
     * SNI probing without hostname mismatch on raw SSLSocket.
     */
    fun createPermissiveSslSocketFactory(): SSLSocketFactory =
        SSLSocketFactory.getDefault() as SSLSocketFactory

    /**
     * Generates diverse candidate Akamai IPs using stratified random sampling across distinct
     * CIDR prefix families (e.g. 2.x, 23.x, 72.246.x, 88.221.x, 92.122.x, 95.100.x, 96.x,
     * 104.64-127.x, 172.224.x, 173.222.x, 184.x) — picking fresh random /24 subnets and
     * random usable host octets (.1..254) on every scan like mirarr-app/network-checker.
     */
    fun sampleIpsPer24(cidrs: List<String>, maxTargets: Int = 200): List<Pair<String, String>> {
        val safeMax = maxTargets.coerceAtLeast(1)
        val validCidrs = cidrs.distinct().mapNotNull { parseCidr(it) }
        if (validCidrs.isEmpty()) return emptyList()

        val rng = Random(System.nanoTime())
        // Group CIDRs by /12 family key (first octet + high nibble of second octet) so a single
        // dense block (like 2.16.x with 200+ /24s) never crowds out 23.x, 104.x, 184.x, 92.x, etc.
        val buckets = validCidrs
            .groupBy { (_, baseIp, _) -> (baseIp ushr 20) }
            .values
            .map { it.shuffled(rng).toMutableList() }
            .shuffled(rng)

        val result = LinkedHashMap<String, String>(safeMax)
        val bucketCursors = IntArray(buckets.size)
        var attempts = 0
        val maxAttempts = safeMax * 12

        // Round-robin across prefix families so every range gets fair diverse coverage
        while (result.size < safeMax && attempts < maxAttempts) {
            var addedThisRound = false
            for (bIdx in buckets.indices) {
                if (result.size >= safeMax) break
                val bucket = buckets[bIdx]
                val cidrTriple = bucket[bucketCursors[bIdx] % bucket.size]
                bucketCursors[bIdx]++
                attempts++

                val ipStr = pickRandomIpInCidr(cidrTriple, rng)
                if (result.putIfAbsent(ipStr, cidrTriple.first) == null) {
                    addedThisRound = true
                }
            }
            if (!addedThisRound && attempts > validCidrs.size * 4) {
                // Exhausted tiny custom CIDRs (e.g. single /30 or /32) — fill sequentially if possible
                for (cidrTriple in validCidrs) {
                    if (result.size >= safeMax) break
                    val (_, baseIp, prefix) = cidrTriple
                    val hostCount = (1L shl (32 - prefix)).coerceAtMost(1024L)
                    val startHost = if (prefix <= 30) 1L else 0L
                    val endHost = if (prefix <= 30) (hostCount - 1L).coerceAtLeast(1L) else hostCount
                    var h = startHost
                    while (h < endHost && result.size < safeMax) {
                        val ipStr = longToIpv4((baseIp + h) and 0xFFFFFFFFL)
                        result.putIfAbsent(ipStr, cidrTriple.first)
                        h++
                    }
                }
                break
            }
        }

        // Final shuffle so concurrent workers immediately fan out across all IP ranges simultaneously
        return result.entries.map { it.key to it.value }.shuffled(rng)
    }

    private fun pickRandomIpInCidr(cidr: Triple<String, Long, Int>, rng: Random): String {
        val (_, baseIp, prefix) = cidr
        return when {
            prefix >= 32 -> longToIpv4(baseIp)
            prefix == 31 -> longToIpv4((baseIp + rng.nextInt(2).toLong()) and 0xFFFFFFFFL)
            prefix >= 24 -> {
                val hostCount = (1 shl (32 - prefix)).coerceAtLeast(2)
                val host = if (hostCount > 2) rng.nextInt(1, hostCount - 1) else rng.nextInt(hostCount)
                longToIpv4((baseIp + host.toLong()) and 0xFFFFFFFFL)
            }
            else -> {
                // Pick a random /24 subnet within the supernet and a random usable host (.1..254)
                val subnet24Count = 1L shl (24 - prefix)
                val subnetIdx = rng.nextLong(subnet24Count)
                val hostOctet = rng.nextInt(1, 255).toLong()
                longToIpv4((baseIp + (subnetIdx shl 8) + hostOctet) and 0xFFFFFFFFL)
            }
        }
    }

    fun parseSniCandidates(raw: String, fallback: String = FrontingCdnProvider.AKAMAI.defaultSni): List<String> {
        val parsed = raw
            .split(',', '\n', ';', ' ')
            .map { it.trim().removePrefix("https://").removePrefix("http://").substringBefore('/').trim() }
            .filter { it.isNotEmpty() && !it.equals("EMPTY", ignoreCase = true) && !it.equals("ALL", ignoreCase = true) }
            .distinct()
        return if (parsed.isNotEmpty()) parsed else listOf(fallback)
    }

    fun firstValidSni(raw: String, fallback: String = FrontingCdnProvider.AKAMAI.defaultSni): String =
        parseSniCandidates(raw, fallback).first()

    fun isValidCidr(raw: String): Boolean = parseCidr(raw) != null || parseIpv6Cidr(raw) != null

    /**
     * Resolves live AAAA records for Akamai dual-stack edge hostnames in parallel (≤ 350ms) and
     * validates each address against Akamai's official IPv6 allocations (AS20940 / AS16625).
     * Because IPv6 /32 space is too sparse for blind random guessing, AAAA discovery immediately
     * yields real, ISP-local Akamai IPv6 edge VIPs on IPv6-capable networks.
     */
    suspend fun discoverAkamaiIpv6Candidates(
        directNetwork: Network? = null,
        maxCount: Int = 24,
        timeoutMs: Long = 350L,
        filterCidrs: List<String> = emptyList(),
        expandNeighbors: Boolean = true,
    ): List<Pair<String, String>> {
        val hosts = (
            AkamaiIpRanges.IPV6_DISCOVERY_HOSTS +
                FrontingCdnProvider.AKAMAI.iranSniPresets.take(10)
            ).distinct().shuffled()
        val found = ConcurrentLinkedQueue<Pair<String, String>>()
        withTimeoutOrNull(timeoutMs.coerceIn(150L, 1_100L)) {
            coroutineScope {
                hosts.forEach { host ->
                    launch(Dispatchers.IO) {
                        val addrs = runCatching {
                            if (directNetwork != null) {
                                directNetwork.getAllByName(host)
                            } else {
                                InetAddress.getAllByName(host)
                            }
                        }.getOrNull() ?: return@launch
                        for (addr in addrs) {
                            if (addr is Inet6Address) {
                                val literal = NetworkUtils.normalizeIpLiteral(addr.hostAddress.orEmpty())
                                if (literal.isNotEmpty() && AkamaiIpRanges.isKnownAkamaiIpv6(literal)) {
                                    val cidrLabel = AkamaiIpRanges.matchingIpv6CidrLabel(literal)
                                    found.add(literal to cidrLabel)
                                }
                            }
                        }
                    }
                }
            }
        }
        val parsedFilters = filterCidrs.mapNotNull { parseIpv6Cidr(it) }
        val distinctSeeds = found.distinctBy { it.first }
        val orderedSeeds = if (parsedFilters.isNotEmpty()) {
            val matching = distinctSeeds.filter { (ip, _) ->
                parsedFilters.any { (_, base, prefix) -> ipv6MatchesCidr(ip, base, prefix) }
            }
            if (matching.isNotEmpty()) {
                matching + distinctSeeds.filter { seed -> matching.none { it.first == seed.first } }
            } else {
                distinctSeeds
            }
        } else {
            distinctSeeds
        }

        val expanded = LinkedHashMap<String, String>(maxCount.coerceAtLeast(16))
        for (seed in orderedSeeds) {
            if (expanded.size >= maxCount) break
            expanded.putIfAbsent(seed.first, seed.second)
        }
        if (expandNeighbors && expanded.size < maxCount && orderedSeeds.isNotEmpty()) {
            val perSeed = ((maxCount - expanded.size) / orderedSeeds.size).coerceIn(2, 8)
            for (seed in orderedSeeds) {
                if (expanded.size >= maxCount) break
                for (neighbor in expandIpv6ClusterNeighbors(seed, perSeed)) {
                    if (expanded.size >= maxCount) break
                    expanded.putIfAbsent(neighbor.first, neighbor.second)
                }
            }
        }
        return expanded.entries
            .map { it.key to it.value }
            .take(maxCount.coerceAtLeast(1))
    }

    private fun ipv6MatchesCidr(ipLiteral: String, baseBytes: ByteArray, prefix: Int): Boolean {
        val addr = runCatching { InetAddress.getByName(ipLiteral) as? Inet6Address }.getOrNull() ?: return false
        val bytes = addr.address
        if (bytes.size != 16 || baseBytes.size != 16) return false
        val fullBytes = prefix / 8
        for (i in 0 until fullBytes) {
            if (bytes[i] != baseBytes[i]) return false
        }
        val remBits = prefix % 8
        if (remBits > 0) {
            val mask = (0xFF shl (8 - remBits)) and 0xFF
            if ((bytes[fullBytes].toInt() and mask) != (baseBytes[fullBytes].toInt() and mask)) return false
        }
        return true
    }

    private fun expandIpv6ClusterNeighbors(
        seed: Pair<String, String>,
        maxNeighbors: Int,
    ): List<Pair<String, String>> {
        val addr = runCatching { InetAddress.getByName(seed.first) as? Inet6Address }.getOrNull() ?: return emptyList()
        val raw = addr.address
        if (raw.size != 16) return emptyList()
        val lastWord = ((raw[14].toInt() and 0xFF) shl 8) or (raw[15].toInt() and 0xFF)
        val out = ArrayList<Pair<String, String>>(maxNeighbors)
        val offsets = listOf(1, -1, 2, -2, 3, -3, 4, -4, 5, -5, 8, -8)
        for (delta in offsets) {
            if (out.size >= maxNeighbors) break
            val nextWord = lastWord + delta
            if (nextWord !in 1..0xFFFE) continue
            val copy = raw.copyOf()
            copy[14] = ((nextWord ushr 8) and 0xFF).toByte()
            copy[15] = (nextWord and 0xFF).toByte()
            val literal = runCatching {
                NetworkUtils.normalizeIpLiteral(InetAddress.getByAddress(copy).hostAddress.orEmpty())
            }.getOrNull()
            if (!literal.isNullOrEmpty() && literal != seed.first) {
                out.add(literal to seed.second)
            }
        }
        return out
    }

    fun scan(config: FrontingScanConfig): Flow<IpScanProgress> = channelFlow {
        val ipv6Cidrs = config.cidrs.filter { parseIpv6Cidr(it) != null }
        val ipv4Cidrs = config.cidrs.filter { parseCidr(it) != null }
        val enableIpv6 = config.ipv6Only || config.includeIpv6
        val effectiveSnisForDns = if (config.emptySni) {
            DnsHunterEngine.DEFAULT_AKAMAI_SNI_SUITE
        } else if (config.sniCandidates.isNotEmpty()) {
            (config.sniCandidates + DnsHunterEngine.DEFAULT_AKAMAI_SNI_SUITE).distinct().take(10)
        } else {
            (parseSniCandidates(config.sniDomain, config.provider.defaultSni) + DnsHunterEngine.DEFAULT_AKAMAI_SNI_SUITE)
                .distinct()
                .take(10)
        }

        // Phase 0: Harvest live Akamai edge IPs (IPv4 + IPv6) directly through active/winning DNS resolvers
        // so IP scanning actively uses DNS routes BEFORE/ALONGSIDE CIDR sampling!
        val dnsHarvestedAll = if (config.dnsResolvers.isNotEmpty()) {
            DnsHunterEngine.harvestCandidateIpsFromDnsResolvers(
                resolvers = config.dnsResolvers,
                snis = effectiveSnisForDns,
                includeIpv6 = enableIpv6,
                ipv6Only = config.ipv6Only,
                maxCount = (config.maxTargets / 2).coerceIn(24, 160),
                directNetwork = config.directNetwork,
                timeoutMs = 1_100L,
            )
        } else {
            emptyList()
        }
        val dnsHarvestedIpv6 = dnsHarvestedAll.filter { NetworkUtils.isIpv6Literal(it.first) }
        val dnsHarvestedIpv4 = dnsHarvestedAll.filter { !NetworkUtils.isIpv6Literal(it.first) }

        val discoveredIpv6 = if (enableIpv6) {
            val discoveryCap = when {
                config.ipv6Only -> (config.maxTargets * 2 / 3).coerceIn(24, 160)
                config.prioritizeIpv6 -> (config.maxTargets / 3).coerceIn(16, 64)
                else -> (config.maxTargets / 5).coerceIn(8, 28)
            }
            discoverAkamaiIpv6Candidates(
                directNetwork = config.directNetwork,
                maxCount = discoveryCap,
                timeoutMs = if (config.ipv6Only || config.prioritizeIpv6) 550L else 350L,
                filterCidrs = ipv6Cidrs,
                expandNeighbors = true,
            )
        } else {
            emptyList()
        }
        val sampledIpv6 = if (enableIpv6) {
            val targetV6Cidrs = when {
                ipv6Cidrs.isNotEmpty() -> ipv6Cidrs
                config.ipv6Only -> AkamaiIpRanges.IPV6_CIDRS
                else -> emptyList()
            }
            if (targetV6Cidrs.isNotEmpty()) {
                val sampleCount = if (config.ipv6Only) {
                    (config.maxTargets - discoveredIpv6.size - dnsHarvestedIpv6.size).coerceAtLeast(16)
                } else {
                    (config.maxTargets / 4).coerceIn(8, 48)
                }
                sampleIpv6Cidrs(targetV6Cidrs, sampleCount)
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }
        val allIpv6 = (dnsHarvestedIpv6 + discoveredIpv6 + sampledIpv6).distinctBy { it.first }
        val ipv4CidrCandidates = if (!config.ipv6Only && ipv4Cidrs.isNotEmpty()) {
            val ipv4Quota = (config.maxTargets - allIpv6.size - dnsHarvestedIpv4.size).coerceAtLeast(1)
            sampleIpsPer24(ipv4Cidrs, ipv4Quota)
        } else {
            emptyList()
        }
        val ipv4Candidates = (dnsHarvestedIpv4 + ipv4CidrCandidates).distinctBy { it.first }
        val candidates = when {
            config.ipv6Only -> allIpv6.take(config.maxTargets.coerceAtLeast(1))
            config.prioritizeIpv6 && allIpv6.isNotEmpty() -> allIpv6 + ipv4Candidates
            else -> buildList(allIpv6.size + ipv4Candidates.size) {
                var i6 = 0
                var i4 = 0
                while (i6 < allIpv6.size || i4 < ipv4Candidates.size) {
                    if (i6 < allIpv6.size) add(allIpv6[i6++])
                    repeat(2) {
                        if (i4 < ipv4Candidates.size) add(ipv4Candidates[i4++])
                    }
                }
            }
        }
        if (candidates.isEmpty()) {
            send(IpScanProgress(isScanning = false, lastError = "No valid CIDR ranges selected"))
            return@channelFlow
        }
        val effectiveSnis = if (config.emptySni) {
            listOf("")
        } else if (config.sniCandidates.isNotEmpty()) {
            config.sniCandidates.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                .ifEmpty { parseSniCandidates(config.sniDomain, config.provider.defaultSni) }
        } else {
            parseSniCandidates(config.sniDomain, config.provider.defaultSni)
        }

        val total = candidates.size
        val scanned = AtomicInteger(0)
        val nextIndex = AtomicInteger(0)
        val foundLock = Any()
        val foundList = mutableListOf<ScannedIpResult>()
        val lastEmitMs = java.util.concurrent.atomic.AtomicLong(0L)
        // Cap simultaneous open sockets at 200 to prevent Android FD exhaustion & CGNAT drops
        // while draining all `total` targets cleanly through the bounded worker pool.
        val workerCount = config.concurrency.coerceIn(1, 200).coerceAtMost(total)
        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
        val executor = Executors.newFixedThreadPool(workerCount) { runnable ->
            Thread(runnable, "phoenix-ip-scan").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }
        val scanDispatcher = executor.asCoroutineDispatcher()
        val sslFactory = createPermissiveSslSocketFactory()

        send(
            IpScanProgress(
                isScanning = true,
                scannedCount = 0,
                totalCount = total,
                cleanCount = 0,
                currentIp = candidates.first().first,
                results = emptyList(),
            ),
        )

        try {
            coroutineScope {
                val workers = (0 until workerCount).map { workerIdx ->
                    launch(scanDispatcher) {
                        // Fast wave ramp-up (~16 SYNs/ms) for high-concurrency Akamai scanning
                        val rampDelayMs = (workerIdx / 16).toLong()
                        if (rampDelayMs > 0L) delay(rampDelayMs)
                        while (true) {
                            coroutineContext.ensureActive()
                            val idx = nextIndex.getAndIncrement()
                            if (idx >= total) break
                            val (ip, cidr) = candidates[idx]
                            val chosenSni = effectiveSnis[idx % effectiveSnis.size]
                            val itemConfig = if (effectiveSnis.size > 1) {
                                config.copy(sniDomain = chosenSni, emptySni = chosenSni.isBlank())
                            } else {
                                config
                            }
                            val probed = probeFrontingIp(
                                ip = ip,
                                cidr = cidr,
                                config = itemConfig,
                                sslFactory = sslFactory,
                                activeSockets = activeSockets,
                            )
                            val done = scanned.incrementAndGet()
                            val now = System.currentTimeMillis()
                            val shouldEmit = probed != null || done == total || (now - lastEmitMs.get()) >= 80L
                            val snapshot = synchronized(foundLock) {
                                if (probed != null) {
                                    foundList.add(probed)
                                    foundList.sortWith(
                                        compareByDescending<ScannedIpResult> {
                                            config.prioritizeIpv6 && NetworkUtils.isIpv6Literal(it.ip)
                                        }
                                            .thenByDescending { it.isClusterMatch }
                                            .thenBy { it.latencyMs },
                                    )
                                }
                                if (shouldEmit) foundList.toList() else null
                            }
                            if (snapshot != null) {
                                lastEmitMs.set(now)
                                send(
                                    IpScanProgress(
                                        isScanning = done < total,
                                        scannedCount = done,
                                        totalCount = total,
                                        cleanCount = snapshot.size,
                                        currentIp = ip,
                                        results = snapshot,
                                    ),
                                )
                            }
                        }
                    }
                }
                workers.forEach { it.join() }
            }
        } finally {
            activeSockets.forEach { sock -> runCatching { sock.close() } }
            activeSockets.clear()
            runCatching { scanDispatcher.close() }
            runCatching { executor.shutdownNow() }
        }

        val finalSnapshot = synchronized(foundLock) { foundList.toList() }
        send(
            IpScanProgress(
                isScanning = false,
                scannedCount = total,
                totalCount = total,
                cleanCount = finalSnapshot.size,
                currentIp = "",
                results = finalSnapshot,
            ),
        )
    }

    /**
     * mirarr-app/network-checker style 3-stage Akamai edge verifier:
     *  1) Fast TCP-443 reachability check within user timeout budget (0ms = OS default capped at 10s; 1..10000ms = strict)
     *  2) Permissive TLS SNI handshake (no false-negative cert hostname drops on raw Akamai IPs)
     *  3) Encrypted HTTP HEAD probe with Akamai Host header + ISP censorship/blockpage rejection
     */
    internal fun probeFrontingIp(
        ip: String,
        cidr: String,
        config: FrontingScanConfig,
        sslFactory: SSLSocketFactory = createPermissiveSslSocketFactory(),
        activeSockets: MutableSet<Socket>? = null,
    ): ScannedIpResult? {
        val cleanIp = NetworkUtils.normalizeIpLiteral(ip)
        if (cleanIp.isEmpty()) return null
        val rawTimeout = config.timeoutMs.coerceIn(0, UNLIMITED_TIMEOUT_SAFETY_CAP_MS)
        val isUnlimited = rawTimeout == 0
        val totalBudgetMs = if (isUnlimited) UNLIMITED_TIMEOUT_SAFETY_CAP_MS else rawTimeout
        val startMs = System.currentTimeMillis()
        val deadlineMs = startMs + totalBudgetMs
        var tcpSocket: Socket? = null
        var sslSocket: SSLSocket? = null
        return try {
            // Stage 1: Rapid TCP port-443 connect filter (supports both IPv4 & IPv6 literals)
            val resolvedAddr = InetAddress.getByName(cleanIp)
            tcpSocket = Socket()
            activeSockets?.add(tcpSocket)
            config.directNetwork?.let { net -> runCatching { net.bindSocket(tcpSocket) } }
            tcpSocket.tcpNoDelay = true
            val tcpCap = if (isUnlimited) {
                4_000
            } else {
                // Allocate ~55% of strict timeout to TCP SYN/ACK so dead IPs drop immediately
                ((totalBudgetMs * 55L) / 100L).toInt().coerceAtLeast(1)
            }
            val connectBudget = (deadlineMs - System.currentTimeMillis()).toInt().coerceAtMost(tcpCap)
            if (connectBudget <= 0) return null
            tcpSocket.connect(InetSocketAddress(resolvedAddr, 443), connectBudget)

            // Stage 2: Permissive TLS SNI handshake over the established TCP socket
            val tlsBudget = (deadlineMs - System.currentTimeMillis()).toInt()
            if (tlsBudget <= 0) return null
            tcpSocket.soTimeout = tlsBudget

            val sniHost = if (config.emptySni) "" else firstValidSni(config.sniDomain, config.provider.defaultSni)
            val underlyingForTls: Socket = if (config.useDpiFragmentation) {
                ClientHelloFragmentingSocket(tcpSocket)
            } else {
                tcpSocket
            }
            sslSocket = try {
                sslFactory.createSocket(underlyingForTls, sniHost.ifBlank { cleanIp }, 443, true) as SSLSocket
            } catch (_: Exception) {
                sslFactory.createSocket(tcpSocket, sniHost.ifBlank { cleanIp }, 443, true) as SSLSocket
            }
            sslSocket.soTimeout = tlsBudget

            val params = sslSocket.sslParameters
            params.serverNames = if (sniHost.isNotBlank()) {
                listOf(SNIHostName(sniHost))
            } else {
                emptyList()
            }
            sslSocket.sslParameters = params
            sslSocket.startHandshake()

            // Stage 3: Encrypted HTTP Akamai edge + anti-blockpage verification
            val httpBudget = (deadlineMs - System.currentTimeMillis()).toInt()
            if (httpBudget <= 0) return null
            sslSocket.soTimeout = httpBudget

            val hostHeader = config.meekFrontingHost.trim().ifBlank {
                if (sniHost.isNotBlank() && sniHost in FrontingCdnProvider.AKAMAI.sniPresets) {
                    sniHost
                } else {
                    FrontingCdnProvider.AKAMAI.defaultSni
                }
            }
            val request = buildString {
                append("HEAD / HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36\r\n")
                append("Accept: */*\r\n")
                append("Connection: close\r\n\r\n")
            }
            sslSocket.outputStream.write(request.toByteArray(Charsets.US_ASCII))
            sslSocket.outputStream.flush()

            val reader = BufferedReader(InputStreamReader(sslSocket.inputStream, Charsets.ISO_8859_1), 2048)
            val statusLine = reader.readLine() ?: return null
            val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            if (!isUnlimited && latencyMs > totalBudgetMs.toLong()) return null

            val statusCode = parseHttpStatus(statusLine) ?: return null
            var serverHeader = ""
            var locationHeader = ""
            var hasAkamaiHintHeader = false
            var isAkamaiInvalidUrl = statusLine.contains("Invalid URL", ignoreCase = true)
            var linesRead = 0
            while (linesRead < 20) {
                val headerLine = reader.readLine() ?: break
                if (headerLine.isEmpty()) break
                when {
                    headerLine.startsWith("Server:", ignoreCase = true) -> {
                        serverHeader = headerLine.substringAfter(":").trim()
                    }
                    headerLine.startsWith("Location:", ignoreCase = true) -> {
                        locationHeader = headerLine.substringAfter(":").trim()
                    }
                    headerLine.contains("Akamai", ignoreCase = true) -> {
                        hasAkamaiHintHeader = true
                    }
                }
                if (headerLine.contains("Invalid URL", ignoreCase = true)) {
                    isAkamaiInvalidUrl = true
                }
                linesRead++
            }

            // Reject Iranian ISP censorship / hijack redirect pages (e.g. 10.10.34.x / peyvandha)
            val locLower = locationHeader.lowercase()
            if (locLower.isNotEmpty() && iranBlockpageMarkers.any { locLower.contains(it) }) {
                return null
            }

            val isAkamaiServer = serverHeader.contains("Akamai", ignoreCase = true) || hasAkamaiHintHeader
            val isPsiphonMeekHost = config.meekFrontingHost.contains("psiphon", ignoreCase = true)
            if (isPsiphonMeekHost && statusCode == 400 && isAkamaiInvalidUrl) {
                return null
            }

            val isClusterMatch = (statusCode in setOf(200, 301, 302, 403, 404) && !isAkamaiInvalidUrl) ||
                (isAkamaiServer && (statusCode != 400 || !isPsiphonMeekHost))

            ScannedIpResult(
                ip = cleanIp,
                cidr = cidr,
                provider = FrontingCdnProvider.AKAMAI,
                latencyMs = latencyMs,
                httpStatus = statusCode,
                serverHeader = serverHeader.ifBlank {
                    if (isAkamaiServer) "AkamaiGHost" else FrontingCdnProvider.AKAMAI.label
                },
                isClusterMatch = isClusterMatch,
                matchedSni = if (config.emptySni) "EMPTY" else sniHost,
            )
        } catch (_: Exception) {
            null
        } finally {
            tcpSocket?.let { activeSockets?.remove(it) }
            runCatching { sslSocket?.close() }
            runCatching { tcpSocket?.close() }
        }
    }

    /**
     * Measures real TLS port-443 upload throughput (KB/s) to a discovered clean CDN IP.
     * Streams a 64 KB HTTP/1.1 POST body in 8 KB chunks over TLS and tolerates early CDN WAF
     * responses (e.g. Akamai 405/403 closing after ingesting part of the payload), falling back
     * to a keep-alive multi-request TLS upload burst if POST is rejected immediately.
     */
    fun measureIpUploadSpeed(
        ip: String,
        provider: FrontingCdnProvider,
        sniDomain: String,
        emptySni: Boolean,
        meekFrontingHost: String,
        payloadBytes: Int = 65_536, // 64 KB CDN-friendly upload burst
        timeoutMs: Int = 6500,
        directNetwork: Network? = null,
    ): Result<Long> {
        val postAttempt = runPostUploadBurst(
            ip = ip,
            provider = provider,
            sniDomain = sniDomain,
            emptySni = emptySni,
            meekFrontingHost = meekFrontingHost,
            payloadBytes = payloadBytes,
            timeoutMs = timeoutMs,
            directNetwork = directNetwork,
        )
        if (postAttempt.isSuccess) return postAttempt

        // Fallback for strict WAF edges that immediately reject POST / before ingesting body:
        // stream 6 keep-alive TLS HEAD requests carrying ~4 KB padding headers (~24 KB total)
        // and require real HTTP status lines back from the edge.
        return runKeepAliveHeadUploadBurst(
            ip = ip,
            provider = provider,
            sniDomain = sniDomain,
            emptySni = emptySni,
            meekFrontingHost = meekFrontingHost,
            timeoutMs = timeoutMs,
            directNetwork = directNetwork,
        )
    }

    private fun runPostUploadBurst(
        ip: String,
        provider: FrontingCdnProvider,
        sniDomain: String,
        emptySni: Boolean,
        meekFrontingHost: String,
        payloadBytes: Int,
        timeoutMs: Int,
        directNetwork: Network?,
    ): Result<Long> {
        var tcpSocket: Socket? = null
        var sslSocket: SSLSocket? = null
        return try {
            val cleanIp = NetworkUtils.normalizeIpLiteral(ip)
            val resolvedAddr = InetAddress.getByName(cleanIp)
            val sslFactory = createPermissiveSslSocketFactory()
            tcpSocket = Socket()
            directNetwork?.let { net -> runCatching { net.bindSocket(tcpSocket) } }
            tcpSocket.connect(InetSocketAddress(resolvedAddr, 443), timeoutMs)
            tcpSocket.soTimeout = timeoutMs
            tcpSocket.sendBufferSize = 16_384
            tcpSocket.tcpNoDelay = true

            val sniHost = if (emptySni) "" else firstValidSni(sniDomain, provider.defaultSni)
            sslSocket = sslFactory.createSocket(tcpSocket, sniHost.ifBlank { cleanIp }, 443, true) as SSLSocket
            sslSocket.soTimeout = timeoutMs

            val params = sslSocket.sslParameters
            params.serverNames = if (sniHost.isNotBlank()) listOf(SNIHostName(sniHost)) else emptyList()
            sslSocket.sslParameters = params
            sslSocket.startHandshake()

            val hostHeader = meekFrontingHost.trim().ifBlank { sniHost.ifBlank { provider.defaultSni } }
            val headerBytes = buildString {
                append("POST / HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("User-Agent: Mozilla/5.0\r\n")
                append("Content-Type: application/octet-stream\r\n")
                append("Content-Length: ").append(payloadBytes).append("\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.US_ASCII)

            val chunk = ByteArray(8_192) { 0x50 } // 8 KB chunks
            val out = sslSocket.outputStream

            val startNs = System.nanoTime()
            out.write(headerBytes)
            var remaining = payloadBytes
            var totalWritten = headerBytes.size.toLong()
            var earlyClose = false
            while (remaining > 0) {
                val toWrite = minOf(chunk.size, remaining)
                try {
                    out.write(chunk, 0, toWrite)
                    out.flush()
                    remaining -= toWrite
                    totalWritten += toWrite
                } catch (_: Exception) {
                    // CDN edge may reply 405/403 and close socket mid-upload after receiving initial chunks
                    earlyClose = true
                    break
                }
            }

            // Read first HTTP status line when available to verify end-to-end edge delivery
            val statusLine = runCatching {
                val reader = BufferedReader(InputStreamReader(sslSocket.inputStream, Charsets.ISO_8859_1), 1024)
                reader.readLine()
            }.getOrNull()

            if (earlyClose && statusLine.isNullOrBlank() && totalWritten < 16_384L) {
                return Result.failure(IllegalStateException("POST rejected early by edge"))
            }
            if (!earlyClose && statusLine.isNullOrBlank()) {
                return Result.failure(IllegalStateException("No HTTP response from edge"))
            }

            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(15L)
            val speedKbps = ((totalWritten * 1000L) / (elapsedMs * 1024L)).coerceAtLeast(1L)
            Result.success(speedKbps)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { sslSocket?.close() }
            runCatching { tcpSocket?.close() }
        }
    }

    private fun runKeepAliveHeadUploadBurst(
        ip: String,
        provider: FrontingCdnProvider,
        sniDomain: String,
        emptySni: Boolean,
        meekFrontingHost: String,
        timeoutMs: Int,
        directNetwork: Network?,
    ): Result<Long> {
        var tcpSocket: Socket? = null
        var sslSocket: SSLSocket? = null
        return try {
            val cleanIp = NetworkUtils.normalizeIpLiteral(ip)
            val resolvedAddr = InetAddress.getByName(cleanIp)
            val sslFactory = createPermissiveSslSocketFactory()
            tcpSocket = Socket()
            directNetwork?.let { net -> runCatching { net.bindSocket(tcpSocket) } }
            tcpSocket.connect(InetSocketAddress(resolvedAddr, 443), timeoutMs)
            tcpSocket.soTimeout = timeoutMs
            tcpSocket.tcpNoDelay = true

            val sniHost = if (emptySni) "" else firstValidSni(sniDomain, provider.defaultSni)
            sslSocket = sslFactory.createSocket(tcpSocket, sniHost.ifBlank { cleanIp }, 443, true) as SSLSocket
            sslSocket.soTimeout = timeoutMs

            val params = sslSocket.sslParameters
            params.serverNames = if (sniHost.isNotBlank()) listOf(SNIHostName(sniHost)) else emptyList()
            sslSocket.sslParameters = params
            sslSocket.startHandshake()

            val hostHeader = meekFrontingHost.trim().ifBlank { sniHost.ifBlank { provider.defaultSni } }
            val padValue = "a".repeat(900)
            val singleRequest = buildString {
                append("HEAD / HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("User-Agent: Mozilla/5.0\r\n")
                append("X-P1: ").append(padValue).append("\r\n")
                append("X-P2: ").append(padValue).append("\r\n")
                append("X-P3: ").append(padValue).append("\r\n")
                append("X-P4: ").append(padValue).append("\r\n")
                append("Connection: keep-alive\r\n\r\n")
            }.toByteArray(Charsets.US_ASCII)

            val out = sslSocket.outputStream
            val reader = BufferedReader(InputStreamReader(sslSocket.inputStream, Charsets.ISO_8859_1), 2048)

            val rounds = 6
            var totalWritten = 0L
            var validResponses = 0
            val startNs = System.nanoTime()

            for (round in 0 until rounds) {
                try {
                    out.write(singleRequest)
                    out.flush()
                    totalWritten += singleRequest.size.toLong()
                    val status = reader.readLine() ?: break
                    if (status.startsWith("HTTP/")) {
                        validResponses++
                    }
                    // Drain response headers to keep socket aligned for next keep-alive round
                    var hdrCount = 0
                    while (hdrCount < 32) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        hdrCount++
                    }
                } catch (_: Exception) {
                    break
                }
            }

            if (validResponses == 0 || totalWritten == 0L) {
                return Result.failure(IllegalStateException("Edge closed upload test"))
            }
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(15L)
            val speedKbps = ((totalWritten * 1000L) / (elapsedMs * 1024L)).coerceAtLeast(1L)
            Result.success(speedKbps)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { sslSocket?.close() }
            runCatching { tcpSocket?.close() }
        }
    }

    private fun parseHttpStatus(statusLine: String): Int? {
        val parts = statusLine.trim().split(Regex("\\s+"))
        return if (parts.size >= 2 && parts[0].startsWith("HTTP/")) {
            parts[1].toIntOrNull()
        } else {
            null
        }
    }

    private fun parseCidr(raw: String): Triple<String, Long, Int>? {
        val clean = raw.trim()
        val parts = clean.split("/")
        if (parts.size != 2) return null
        val prefix = parts[1].toIntOrNull() ?: return null
        if (prefix !in 8..32) return null
        val octets = parts[0].split(".")
        if (octets.size != 4) return null
        var ip = 0L
        for (o in octets) {
            val v = o.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            ip = (ip shl 8) or v.toLong()
        }
        val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        return Triple(clean, ip and mask, prefix)
    }

    private fun parseIpv6Cidr(raw: String): Triple<String, ByteArray, Int>? {
        val clean = raw.trim()
        if (!clean.contains(':')) return null
        val parts = clean.split("/")
        if (parts.size != 2) return null
        val prefix = parts[1].toIntOrNull() ?: return null
        if (prefix !in 16..128) return null
        val hostPart = NetworkUtils.normalizeIpLiteral(parts[0])
        if (hostPart.isEmpty()) return null
        val addr = runCatching { InetAddress.getByName(hostPart) as? Inet6Address }.getOrNull() ?: return null
        val bytes = addr.address.copyOf()
        for (bit in prefix until 128) {
            val byteIdx = bit / 8
            val bitInByte = 7 - (bit % 8)
            bytes[byteIdx] = (bytes[byteIdx].toInt() and (1 shl bitInByte).inv()).toByte()
        }
        return Triple(clean, bytes, prefix)
    }

    private fun sampleIpv6Cidrs(cidrs: List<String>, maxTargets: Int): List<Pair<String, String>> {
        val parsed = cidrs.mapNotNull { parseIpv6Cidr(it) }
        if (parsed.isEmpty()) return emptyList()
        val rng = Random(System.nanoTime())
        val out = LinkedHashMap<String, String>(maxTargets)
        var attempts = 0
        val cap = maxTargets * 6
        while (out.size < maxTargets && attempts < cap) {
            val (label, baseBytes, prefix) = parsed[attempts % parsed.size]
            attempts++
            val candidate = baseBytes.copyOf()
            if (prefix < 128) {
                for (bit in prefix until 128) {
                    if (rng.nextBoolean()) {
                        val byteIdx = bit / 8
                        val bitInByte = 7 - (bit % 8)
                        candidate[byteIdx] = (candidate[byteIdx].toInt() or (1 shl bitInByte)).toByte()
                    }
                }
            }
            val literal = runCatching {
                NetworkUtils.normalizeIpLiteral(InetAddress.getByAddress(candidate).hostAddress.orEmpty())
            }.getOrNull()
            if (!literal.isNullOrEmpty()) {
                out.putIfAbsent(literal, label)
            }
        }
        return out.entries.map { it.key to it.value }
    }

    private fun longToIpv4(ip: Long): String {
        return "${(ip ushr 24) and 0xFF}.${(ip ushr 16) and 0xFF}.${(ip ushr 8) and 0xFF}.${ip and 0xFF}"
    }

    /**
     * Lightweight transparent Socket wrapper that applies RFC-valid TLS ClientHello record-layer
     * fragmentation across the SNI boundary on ONLY the very first handshake packet so Iranian ISP
     * DPI cannot RST scanner probes and produce false-zero Akamai IP results.
     */
    private class ClientHelloFragmentingSocket(
        private val delegate: Socket,
    ) : Socket() {
        private val wrappedOut: java.io.OutputStream by lazy {
            val rawOut = delegate.getOutputStream()
            object : java.io.OutputStream() {
                private var firstWriteDone = false

                override fun write(b: Int) {
                    firstWriteDone = true
                    rawOut.write(b)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (!firstWriteDone && len >= 6 &&
                        b[off] == 0x16.toByte() &&
                        b[off + 1] == 0x03.toByte() &&
                        b[off + 5] == 0x01.toByte()
                    ) {
                        firstWriteDone = true
                        val slice = if (off == 0) b else b.copyOfRange(off, off + len)
                        com.example.vpn.PhoenixDpiEvasionProxy.writeFirstPacketWithEvasion(
                            out = rawOut,
                            data = slice,
                            length = len,
                            mode = com.example.model.DpiEvasionMode.STEALTH,
                            fragmentSize = 4,
                            jitterMs = 2,
                        )
                    } else {
                        firstWriteDone = true
                        rawOut.write(b, off, len)
                    }
                }

                override fun flush() = rawOut.flush()
                override fun close() = rawOut.close()
            }
        }

        override fun getInputStream(): java.io.InputStream = delegate.getInputStream()
        override fun getOutputStream(): java.io.OutputStream = wrappedOut
        override fun close() = delegate.close()
        override fun shutdownInput() = delegate.shutdownInput()
        override fun shutdownOutput() = delegate.shutdownOutput()
        override fun isClosed(): Boolean = delegate.isClosed
        override fun isConnected(): Boolean = delegate.isConnected
        override fun isBound(): Boolean = delegate.isBound
        override fun isInputShutdown(): Boolean = delegate.isInputShutdown
        override fun isOutputShutdown(): Boolean = delegate.isOutputShutdown
        override fun getInetAddress(): InetAddress? = delegate.inetAddress
        override fun getPort(): Int = delegate.port
        override fun getRemoteSocketAddress(): java.net.SocketAddress? = delegate.remoteSocketAddress
        override fun getLocalAddress(): InetAddress = delegate.localAddress
        override fun getLocalPort(): Int = delegate.localPort
        override fun getLocalSocketAddress(): java.net.SocketAddress? = delegate.localSocketAddress
        override fun getSoTimeout(): Int = delegate.soTimeout
        override fun setSoTimeout(timeout: Int) { delegate.soTimeout = timeout }
        override fun setTcpNoDelay(on: Boolean) { delegate.tcpNoDelay = on }
        override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay
        override fun setKeepAlive(on: Boolean) { delegate.keepAlive = on }
        override fun getKeepAlive(): Boolean = delegate.keepAlive
        override fun setSendBufferSize(size: Int) { delegate.sendBufferSize = size }
        override fun getSendBufferSize(): Int = delegate.sendBufferSize
        override fun setReceiveBufferSize(size: Int) { delegate.receiveBufferSize = size }
        override fun getReceiveBufferSize(): Int = delegate.receiveBufferSize
        override fun setSoLinger(on: Boolean, linger: Int) { delegate.setSoLinger(on, linger) }
        override fun getSoLinger(): Int = delegate.soLinger
    }
}
