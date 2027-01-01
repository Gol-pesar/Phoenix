package com.example.data

import android.net.Network
import com.example.model.FrontingCdnProvider
import com.example.model.IpScanProgress
import com.example.model.ScannedIpResult
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.coroutineContext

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
    val localHttpProxyPort: Int = 0,
    val preferredClusterHost: String = "",
)

object FrontingIpScanner {

    /**
     * Generates candidate Anycast IPs by sampling one IP (.1 or .10) per /24 subnet
     * across the provided CIDR ranges — matching real-world /24 Anycast routing granularity.
     */
    fun sampleIpsPer24(cidrs: List<String>, maxTargets: Int = 36): List<Pair<String, String>> {
        val validCidrs = cidrs.mapNotNull { parseCidr(it) }
        if (validCidrs.isEmpty()) return emptyList()

        val selectedCidrs = if (validCidrs.size > maxTargets) {
            val stride = validCidrs.size.toDouble() / maxTargets.toDouble()
            (0 until maxTargets).map { idx ->
                validCidrs[(idx * stride).toInt().coerceIn(0, validCidrs.lastIndex)]
            }
        } else {
            validCidrs
        }

        val perCidrBudget = (maxTargets / selectedCidrs.size).coerceAtLeast(1)
        val result = LinkedHashMap<String, String>()
        val hostOctets = intArrayOf(1, 10)
        var octetFlip = 0

        for ((rawCidr, baseIp, prefix) in selectedCidrs) {
            val subnet24Count = if (prefix >= 24) 1L else (1L shl (24 - prefix))
            val takeCount = subnet24Count.coerceAtMost(perCidrBudget.toLong()).toInt().coerceAtLeast(1)
            val step = (subnet24Count / takeCount).coerceAtLeast(1L)

            for (i in 0 until takeCount) {
                if (result.size >= maxTargets) break
                val subnetIndex = (i * step).coerceAtMost(subnet24Count - 1L)
                val hostOctet = if (prefix >= 31) 0L else hostOctets[octetFlip++ % hostOctets.size].toLong()
                val ipLong = (baseIp + (subnetIndex shl 8) + hostOctet) and 0xFFFFFFFFL
                val ipStr = longToIpv4(ipLong)
                result.putIfAbsent(ipStr, rawCidr)
            }
        }

        // Fill remaining budget round-robin if earlier CIDRs had fewer /24 blocks
        if (result.size < maxTargets) {
            for ((rawCidr, baseIp, prefix) in validCidrs) {
                if (result.size >= maxTargets) break
                val subnet24Count = if (prefix >= 24) 1L else (1L shl (24 - prefix))
                val maxProbe = subnet24Count.coerceAtMost(64L).toInt()
                for (i in 0 until maxProbe) {
                    if (result.size >= maxTargets) break
                    val hostOctet = if (prefix >= 31) 0L else hostOctets[octetFlip++ % hostOctets.size].toLong()
                    val ipLong = (baseIp + (i.toLong() shl 8) + hostOctet) and 0xFFFFFFFFL
                    val ipStr = longToIpv4(ipLong)
                    result.putIfAbsent(ipStr, rawCidr)
                }
            }
        }

        return result.entries.map { it.key to it.value }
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

    fun isValidCidr(raw: String): Boolean = parseCidr(raw) != null

    fun scan(config: FrontingScanConfig): Flow<IpScanProgress> = channelFlow {
        val candidates = sampleIpsPer24(config.cidrs, config.maxTargets)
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
        // Cap simultaneous open sockets at 240 to avoid Android FD exhaustion and mobile CGNAT SYN-flood drops,
        // while draining all `total` targets cleanly through the bounded worker pool.
        val workerCount = config.concurrency.coerceIn(1, 240).coerceAtMost(total)
        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
        val executor = Executors.newFixedThreadPool(workerCount) { runnable ->
            Thread(runnable, "phoenix-ip-scan").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }
        val scanDispatcher = executor.asCoroutineDispatcher()
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory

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
                        // Micro-pace initial wave ramp-up (~8 SYNs/ms) so mobile modems & CGNAT don't drop bursts
                        val rampDelayMs = (workerIdx / 8).toLong()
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
                                        compareByDescending<ScannedIpResult> { it.isClusterMatch }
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

    internal fun probeFrontingIp(
        ip: String,
        cidr: String,
        config: FrontingScanConfig,
        sslFactory: SSLSocketFactory,
        activeSockets: MutableSet<Socket>? = null,
    ): ScannedIpResult? {
        val totalBudgetMs = config.timeoutMs.coerceAtLeast(400)
        val startMs = System.currentTimeMillis()
        val deadlineMs = startMs + totalBudgetMs
        var tcpSocket: Socket? = null
        var sslSocket: SSLSocket? = null
        return try {
            tcpSocket = Socket()
            activeSockets?.add(tcpSocket)
            tcpSocket.tcpNoDelay = true
            val connectBudget = (deadlineMs - System.currentTimeMillis()).toInt().coerceAtLeast(250)
            if (config.localHttpProxyPort > 0) {
                tcpSocket.connect(InetSocketAddress("127.0.0.1", config.localHttpProxyPort), connectBudget)
                tcpSocket.soTimeout = connectBudget
                val connectReq = "CONNECT $ip:443 HTTP/1.1\r\nHost: $ip:443\r\n\r\n"
                tcpSocket.outputStream.write(connectReq.toByteArray(Charsets.US_ASCII))
                tcpSocket.outputStream.flush()
                val proxyStatus = readHttpLineRaw(tcpSocket.inputStream) ?: return null
                if (!proxyStatus.contains("200")) return null
                while (true) {
                    val hdr = readHttpLineRaw(tcpSocket.inputStream) ?: return null
                    if (hdr.isEmpty()) break
                }
            } else {
                config.directNetwork?.let { net -> runCatching { net.bindSocket(tcpSocket) } }
                tcpSocket.connect(InetSocketAddress(ip, 443), connectBudget)
            }

            val tlsBudget = (deadlineMs - System.currentTimeMillis()).toInt()
            if (tlsBudget < 100) return null
            tcpSocket.soTimeout = tlsBudget

            val sniHost = if (config.emptySni) "" else firstValidSni(config.sniDomain, config.provider.defaultSni)
            sslSocket = sslFactory.createSocket(tcpSocket, sniHost.ifBlank { ip }, 443, true) as SSLSocket
            sslSocket.soTimeout = tlsBudget

            val params = sslSocket.sslParameters
            params.serverNames = if (sniHost.isNotBlank()) {
                listOf(SNIHostName(sniHost))
            } else {
                emptyList()
            }
            sslSocket.sslParameters = params
            sslSocket.startHandshake()

            val httpBudget = (deadlineMs - System.currentTimeMillis()).toInt()
            if (httpBudget < 60) return null
            sslSocket.soTimeout = httpBudget

            // Real Akamai Domain-Fronting probe:
            // TLS SNI uses the tested front domain (e.g. BuiltWith Iran SNI like karangmotor.ir),
            // while the encrypted HTTP Host header targets the user's meekFrontingHost or proven
            // Akamai edge host (www.adobe.com) so AkamaiGHost validates real fronting instead of
            // returning 400 Invalid URL for non-edge .ir domains!
            val hostHeader = config.meekFrontingHost.trim().ifBlank {
                config.preferredClusterHost.trim().ifBlank {
                    if (sniHost.isNotBlank() && sniHost in FrontingCdnProvider.AKAMAI.sniPresets) {
                        sniHost
                    } else {
                        FrontingCdnProvider.AKAMAI.defaultSni
                    }
                }
            }
            val request = buildString {
                append("HEAD / HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("User-Agent: Mozilla/5.0\r\n")
                append("Connection: close\r\n\r\n")
            }
            sslSocket.outputStream.write(request.toByteArray(Charsets.US_ASCII))
            sslSocket.outputStream.flush()

            val reader = BufferedReader(InputStreamReader(sslSocket.inputStream, Charsets.ISO_8859_1), 2048)
            val statusLine = reader.readLine() ?: return null
            val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)

            val statusCode = parseHttpStatus(statusLine) ?: return null
            var serverHeader = ""
            var isAkamaiInvalidUrl = statusLine.contains("Invalid URL", ignoreCase = true)
            var linesRead = 0
            while (linesRead < 16) {
                val headerLine = reader.readLine() ?: break
                if (headerLine.isEmpty()) break
                if (headerLine.startsWith("Server:", ignoreCase = true)) {
                    serverHeader = headerLine.substringAfter(":").trim()
                }
                if (headerLine.contains("Invalid URL", ignoreCase = true)) {
                    isAkamaiInvalidUrl = true
                }
                linesRead++
            }

            val isAkamaiServer = serverHeader.contains("Akamai", ignoreCase = true)
            // Only discard 400 Invalid URL when the user explicitly locked a custom meekFrontingHost
            // that this edge refused; otherwise an AkamaiGHost 400 proves TLS+SNI passed DPI to a live Akamai IP!
            if (config.meekFrontingHost.isNotBlank() && statusCode == 400 && isAkamaiInvalidUrl) {
                return null
            }

            val isClusterMatch = (statusCode in setOf(200, 301, 302, 403, 404) && !isAkamaiInvalidUrl) ||
                (isAkamaiServer && statusCode != 400)

            ScannedIpResult(
                ip = ip,
                cidr = cidr,
                provider = FrontingCdnProvider.AKAMAI,
                latencyMs = latencyMs,
                httpStatus = statusCode,
                serverHeader = serverHeader.ifBlank { FrontingCdnProvider.AKAMAI.label },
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

    private fun readHttpLineRaw(input: java.io.InputStream): String? {
        val sb = StringBuilder(64)
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                val len = sb.length
                if (len > 0 && sb[len - 1] == '\r') sb.setLength(len - 1)
                return sb.toString()
            }
            if (sb.length < 512) sb.append(b.toChar())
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
            val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            tcpSocket = Socket()
            directNetwork?.let { net -> runCatching { net.bindSocket(tcpSocket) } }
            tcpSocket.connect(InetSocketAddress(ip, 443), timeoutMs)
            tcpSocket.soTimeout = timeoutMs
            tcpSocket.sendBufferSize = 16_384
            tcpSocket.tcpNoDelay = true

            val sniHost = if (emptySni) "" else firstValidSni(sniDomain, provider.defaultSni)
            sslSocket = sslFactory.createSocket(tcpSocket, sniHost.ifBlank { ip }, 443, true) as SSLSocket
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
            val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            tcpSocket = Socket()
            directNetwork?.let { net -> runCatching { net.bindSocket(tcpSocket) } }
            tcpSocket.connect(InetSocketAddress(ip, 443), timeoutMs)
            tcpSocket.soTimeout = timeoutMs
            tcpSocket.tcpNoDelay = true

            val sniHost = if (emptySni) "" else firstValidSni(sniDomain, provider.defaultSni)
            sslSocket = sslFactory.createSocket(tcpSocket, sniHost.ifBlank { ip }, 443, true) as SSLSocket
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

    private fun longToIpv4(ip: Long): String {
        return "${(ip ushr 24) and 0xFF}.${(ip ushr 16) and 0xFF}.${(ip ushr 8) and 0xFF}.${ip and 0xFF}"
    }
}
