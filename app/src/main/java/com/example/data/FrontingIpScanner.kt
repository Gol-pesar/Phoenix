package com.example.data

import com.example.model.FrontingCdnProvider
import com.example.model.IpScanProgress
import com.example.model.ScannedIpResult
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.coroutineContext

data class FrontingScanConfig(
    val provider: FrontingCdnProvider,
    val cidrs: List<String>,
    val sniDomain: String,
    val emptySni: Boolean,
    val meekFrontingHost: String,
    val maxTargets: Int = 96,
    val timeoutMs: Int = 1800,
    val concurrency: Int = 128,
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

    fun isValidCidr(raw: String): Boolean = parseCidr(raw) != null

    fun scan(config: FrontingScanConfig): Flow<IpScanProgress> = channelFlow {
        val candidates = sampleIpsPer24(config.cidrs, config.maxTargets)
        if (candidates.isEmpty()) {
            send(IpScanProgress(isScanning = false, lastError = "No valid CIDR ranges selected"))
            return@channelFlow
        }

        val total = candidates.size
        val scanned = AtomicInteger(0)
        val foundLock = Any()
        val foundList = mutableListOf<ScannedIpResult>()
        val lastEmitMs = java.util.concurrent.atomic.AtomicLong(0L)
        val workerCount = config.concurrency.coerceIn(1, 2048).coerceAtMost(total)
        val executor = Executors.newFixedThreadPool(workerCount) { runnable ->
            Thread(runnable, "phoenix-ip-scan").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY + 1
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
                candidates.map { (ip, cidr) ->
                    async(scanDispatcher) {
                        coroutineContext.ensureActive()
                        val probed = probeFrontingIp(
                            ip = ip,
                            cidr = cidr,
                            config = config,
                            sslFactory = sslFactory,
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
                }.awaitAll()
            }
        } finally {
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
    ): ScannedIpResult? {
        val startMs = System.currentTimeMillis()
        var tcpSocket: Socket? = null
        var sslSocket: SSLSocket? = null
        val tcpTimeoutMs = config.timeoutMs.coerceIn(350, 650)
        val ioTimeoutMs = config.timeoutMs.coerceIn(450, 1_100)
        return try {
            tcpSocket = Socket()
            tcpSocket.tcpNoDelay = true
            tcpSocket.connect(InetSocketAddress(ip, 443), tcpTimeoutMs)
            tcpSocket.soTimeout = ioTimeoutMs

            val sniHost = if (config.emptySni) "" else config.sniDomain.trim().ifBlank { config.provider.defaultSni }
            sslSocket = sslFactory.createSocket(tcpSocket, sniHost.ifBlank { ip }, 443, true) as SSLSocket
            sslSocket.soTimeout = ioTimeoutMs

            val params = sslSocket.sslParameters
            params.serverNames = if (sniHost.isNotBlank()) {
                listOf(SNIHostName(sniHost))
            } else {
                emptyList()
            }
            sslSocket.sslParameters = params
            sslSocket.startHandshake()

            val hostHeader = config.meekFrontingHost.trim().ifBlank { sniHost.ifBlank { config.provider.defaultSni } }
            val request = buildString {
                append("HEAD / HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("User-Agent: Mozilla/5.0\r\n")
                append("Connection: close\r\n\r\n")
            }
            sslSocket.outputStream.write(request.toByteArray(Charsets.US_ASCII))
            sslSocket.outputStream.flush()

            val reader = BufferedReader(InputStreamReader(sslSocket.inputStream, Charsets.ISO_8859_1), 1024)
            val statusLine = reader.readLine() ?: return null
            val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)

            val statusCode = parseHttpStatus(statusLine) ?: return null
            var serverHeader = ""
            var isAkamaiInvalidUrl = statusLine.contains("Invalid URL", ignoreCase = true) ||
                statusCode == 421
            var linesRead = 0
            while (linesRead < 12) {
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

            // Reject Akamai 421 Misdirected Request (SNI/Host mismatch) immediately
            if (config.provider == FrontingCdnProvider.AKAMAI && statusCode == 421) {
                return null
            }

            val isClusterMatch = when (config.provider) {
                FrontingCdnProvider.AKAMAI -> {
                    (statusCode in setOf(200, 301, 302, 403, 404, 405, 502, 503) && !isAkamaiInvalidUrl) ||
                        serverHeader.contains("Akamai", ignoreCase = true)
                }
                FrontingCdnProvider.FASTLY -> {
                    statusCode in 200..499
                }
                FrontingCdnProvider.AZURE -> {
                    statusCode in setOf(200, 301, 302, 403, 404)
                }
                FrontingCdnProvider.CLOUDFRONT -> {
                    statusCode in setOf(200, 301, 302, 403, 404) || serverHeader.contains("CloudFront", ignoreCase = true)
                }
                FrontingCdnProvider.GOOGLE_CDN -> {
                    statusCode in setOf(200, 301, 302, 404) || serverHeader.contains("gws", ignoreCase = true) || serverHeader.contains("ESF", ignoreCase = true)
                }
            }

            // Reject Akamai generic 400 Invalid URL when scanning with a custom meekHost
            if (config.provider == FrontingCdnProvider.AKAMAI && statusCode == 400 && isAkamaiInvalidUrl) {
                return null
            }

            ScannedIpResult(
                ip = ip,
                cidr = cidr,
                provider = config.provider,
                latencyMs = latencyMs,
                httpStatus = statusCode,
                serverHeader = serverHeader.ifBlank { config.provider.label },
                isClusterMatch = isClusterMatch,
            )
        } catch (_: Exception) {
            null
        } finally {
            runCatching { sslSocket?.close() }
            runCatching { tcpSocket?.close() }
        }
    }

    /**
     * Measures real TLS port-443 upload throughput (KB/s) to a discovered clean CDN IP
     * by streaming an HTTP/1.1 POST payload in chunks and waiting for the edge HTTP response
     * so TCP send buffers actually drain across the network.
     */
    fun measureIpUploadSpeed(
        ip: String,
        provider: FrontingCdnProvider,
        sniDomain: String,
        emptySni: Boolean,
        meekFrontingHost: String,
        payloadBytes: Int = 262_144, // 256 KB upload burst
        timeoutMs: Int = 6500,
    ): Result<Long> {
        var tcpSocket: Socket? = null
        var sslSocket: SSLSocket? = null
        return try {
            val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            tcpSocket = Socket()
            tcpSocket.connect(InetSocketAddress(ip, 443), timeoutMs)
            tcpSocket.soTimeout = timeoutMs
            tcpSocket.sendBufferSize = 32_768
            tcpSocket.tcpNoDelay = true

            val sniHost = if (emptySni) "" else sniDomain.trim().ifBlank { provider.defaultSni }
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

            val chunk = ByteArray(16_384) { 0x50 } // 16 KB chunks
            val out = sslSocket.outputStream

            val startNs = System.nanoTime()
            out.write(headerBytes)
            var remaining = payloadBytes
            var totalWritten = headerBytes.size.toLong()
            while (remaining > 0) {
                val toWrite = minOf(chunk.size, remaining)
                out.write(chunk, 0, toWrite)
                remaining -= toWrite
                totalWritten += toWrite
            }
            out.flush()

            // Read first response line to ensure bytes reached the edge server
            val reader = BufferedReader(InputStreamReader(sslSocket.inputStream, Charsets.ISO_8859_1))
            reader.readLine()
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
