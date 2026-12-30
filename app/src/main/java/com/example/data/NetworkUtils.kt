package com.example.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.Locale

sealed class ProxyTestResult {
    data class Reachable(val latencyMs: Long) : ProxyTestResult()
    data class Unreachable(val reason: String) : ProxyTestResult()
}

object NetworkUtils {
    fun detectLanIpv4Address(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<Int, String>>()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase(Locale.US)
                if (name.startsWith("tun") || name.startsWith("rmnet") || name.startsWith("dummy")) continue
                val priority = when {
                    name.startsWith("wlan") -> 0
                    name.startsWith("ap") || name.startsWith("swlan") -> 1
                    name.startsWith("eth") -> 2
                    else -> 3
                }
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        candidates.add(priority to host)
                    }
                }
            }
            candidates.minByOrNull { it.first }?.second ?: "127.0.0.1"
        } catch (_: Exception) {
            "127.0.0.1"
        }
    }

    suspend fun testProxyReachability(host: String, port: Int, timeoutMs: Int = 3500): ProxyTestResult =
        withContext(Dispatchers.IO) {
            if (host.isBlank() || port !in 1..65535) {
                return@withContext ProxyTestResult.Unreachable("Invalid host or port")
            }
            val start = System.currentTimeMillis()
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host.trim(), port), timeoutMs)
                }
                ProxyTestResult.Reachable(System.currentTimeMillis() - start)
            } catch (e: Exception) {
                ProxyTestResult.Unreachable(e.message ?: e.javaClass.simpleName)
            }
        }

    /**
     * Measures true end-to-end round-trip latency ("Real Delay") through the live Psiphon tunnel's
     * local HTTP or SOCKS5 proxy by fetching lightweight 204 endpoints. Works in both Connected
     * and Ghost Standby modes because Psiphon's local proxy remains active in Ghost Mode.
     */
    suspend fun measureRealTunnelDelay(
        httpPort: Int,
        socksPort: Int,
        timeoutMs: Int = 5_500,
    ): ProxyTestResult = withContext(Dispatchers.IO) {
        val proxies = buildList {
            if (httpPort in 1..65535) {
                add(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", httpPort)))
            }
            if (socksPort in 1..65535) {
                add(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort)))
            }
        }
        if (proxies.isEmpty()) {
            return@withContext ProxyTestResult.Unreachable("Proxy port unavailable")
        }

        val endpoints = listOf(
            "https://www.gstatic.com/generate_204",
            "http://cp.cloudflare.com/generate_204",
            "http://connectivitycheck.gstatic.com/generate_204",
        )

        var lastError = "Timeout"
        for (proxy in proxies) {
            for (endpoint in endpoints) {
                var conn: HttpURLConnection? = null
                try {
                    val startNs = System.nanoTime()
                    conn = (URL(endpoint).openConnection(proxy) as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = timeoutMs
                        readTimeout = timeoutMs
                        useCaches = false
                        instanceFollowRedirects = false
                        setRequestProperty("Connection", "close")
                        setRequestProperty("User-Agent", "Phoenix/1.0")
                    }
                    conn.connect()
                    val code = conn.responseCode
                    val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                    if (code in 100..499) {
                        return@withContext ProxyTestResult.Reachable(elapsedMs)
                    }
                    lastError = "HTTP $code"
                } catch (e: Exception) {
                    lastError = e.message ?: e.javaClass.simpleName
                } finally {
                    runCatching { conn?.disconnect() }
                }
            }
        }
        ProxyTestResult.Unreachable(lastError)
    }

    fun formatBytes(bytes: Long): String {
        val value = bytes.coerceAtLeast(0L)
        return when {
            value < 1024L -> "$value B"
            value < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", value / 1024.0)
            value < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", value / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", value / (1024.0 * 1024.0 * 1024.0))
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        val value = bytesPerSec.coerceAtLeast(0L)
        return when {
            value < 1024L -> "$value B/s"
            value < 1024L * 1024L -> String.format(Locale.US, "%.1f KB/s", value / 1024.0)
            else -> String.format(Locale.US, "%.2f MB/s", value / (1024.0 * 1024.0))
        }
    }

    fun formatDuration(totalSeconds: Long): String {
        val sec = totalSeconds.coerceAtLeast(0L)
        val hours = sec / 3600
        val minutes = (sec % 3600) / 60
        val seconds = sec % 60
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }
}
