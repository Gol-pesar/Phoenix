package com.example.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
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

    /**
     * Returns an active non-VPN physical network (Wi-Fi / Cellular / Ethernet) ONLY if the
     * process's default active network currently reports TRANSPORT_VPN. When self-bypass via
     * VpnService.Builder.addDisallowedApplication is already active, activeNetwork is non-VPN
     * and this returns null (no binding override needed). Acts as a second-layer self-bypass
     * safety net on strict OEM ROMs.
     */
    fun findDirectPhysicalNetwork(context: Context): Network? {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            val active = cm.activeNetwork
            val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
            if (activeCaps != null && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                return null
            }
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            networks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            }
        }.getOrNull()
    }

    fun isIpv6Literal(ip: String): Boolean {
        val clean = normalizeIpLiteral(ip)
        return clean.contains(':')
    }

    fun normalizeIpLiteral(raw: String): String =
        raw.trim().removePrefix("[").removeSuffix("]").substringBefore('%').trim()

    private fun isGlobalUnicastIpv6(addr: Inet6Address): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) {
            return false
        }
        val bytes = addr.address
        if (bytes.size != 16) return false
        val b0 = bytes[0].toInt() and 0xFF
        // Global Unicast IPv6 is 2000::/3 (first byte 0x20..0x3F); excludes ULA fc00::/7 (including fd00:10:10::2)
        return (b0 and 0xE0) == 0x20
    }

    /**
     * Sub-millisecond local OS check for whether the device's physical non-VPN network currently
     * holds a routable global IPv6 address (2000::/3). Prevents IPv4-only links from wasting time
     * probing or dialing IPv6 Akamai endpoints.
     */
    fun hasGlobalIpv6Connectivity(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val physicalNet = findDirectPhysicalNetwork(context) ?: cm.activeNetwork
                val caps = physicalNet?.let { cm.getNetworkCapabilities(it) }
                if (physicalNet != null && caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    val lp = cm.getLinkProperties(physicalNet)
                    if (lp != null) {
                        val hasGlobalAddr = lp.linkAddresses.any { la ->
                            val a = la.address
                            a is Inet6Address && isGlobalUnicastIpv6(a)
                        }
                        if (hasGlobalAddr) return true
                    }
                }
            }
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            interfaces.any { iface ->
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) return@any false
                val name = iface.name.lowercase(Locale.US)
                if (name.startsWith("tun") || name.startsWith("dummy")) return@any false
                iface.inetAddresses.toList().any { a ->
                    a is Inet6Address && isGlobalUnicastIpv6(a)
                }
            }
        }.getOrDefault(false)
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
     * local HTTP or SOCKS5 proxy directly against the user's configured target domain (default: `google.com`).
     * Works in both Connected and Ghost Standby modes.
     */
    suspend fun measureRealTunnelDelay(
        httpPort: Int,
        socksPort: Int,
        targetHost: String = "google.com",
        timeoutMs: Int = 5_000,
    ): ProxyTestResult = withContext(Dispatchers.IO) {
        val primaryProxy = when {
            httpPort in 1..65535 -> Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", httpPort))
            socksPort in 1..65535 -> Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
            else -> return@withContext ProxyTestResult.Unreachable("Proxy port unavailable")
        }
        val secondaryProxy = if (httpPort in 1..65535 && socksPort in 1..65535) {
            Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
        } else {
            null
        }

        val rawTarget = targetHost.trim().ifBlank { "google.com" }
        val candidateUrls: List<Pair<String, String>> = if (
            rawTarget.startsWith("https://", ignoreCase = true) ||
            rawTarget.startsWith("http://", ignoreCase = true)
        ) {
            listOf("GET" to rawTarget)
        } else {
            val cleanHost = rawTarget.substringBefore('/').trim()
            val isGoogle = cleanHost.equals("google.com", ignoreCase = true) ||
                cleanHost.equals("www.google.com", ignoreCase = true) ||
                cleanHost.endsWith(".google.com", ignoreCase = true)
            if (isGoogle) {
                listOf(
                    "GET" to "https://$cleanHost/generate_204",
                    "GET" to "http://$cleanHost/generate_204",
                )
            } else {
                listOf(
                    "HEAD" to "https://$cleanHost/",
                    "GET" to "http://$cleanHost/",
                )
            }
        }

        val targets = buildList {
            for ((method, url) in candidateUrls) {
                add(Triple(primaryProxy, method, url))
            }
            if (secondaryProxy != null && httpPort !in 1..65535) {
                val (firstMethod, firstUrl) = candidateUrls.first()
                add(Triple(secondaryProxy, firstMethod, firstUrl))
            }
        }

        val winner = CompletableDeferred<ProxyTestResult.Reachable>()
        val lastError = java.util.concurrent.atomic.AtomicReference("Timeout")
        val remaining = java.util.concurrent.atomic.AtomicInteger(targets.size)

        coroutineScope {
            val jobs = targets.map { (proxy, method, endpoint) ->
                launch(Dispatchers.IO) {
                    var conn: HttpURLConnection? = null
                    try {
                        val startNs = System.nanoTime()
                        conn = (URL(endpoint).openConnection(proxy) as HttpURLConnection).apply {
                            requestMethod = method
                            connectTimeout = timeoutMs
                            readTimeout = timeoutMs
                            useCaches = false
                            instanceFollowRedirects = false
                            setRequestProperty("Connection", "keep-alive")
                            setRequestProperty("Accept-Encoding", "identity")
                            setRequestProperty("User-Agent", "Phoenix/1.0")
                        }
                        conn.connect()
                        val code = conn.responseCode
                        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                        if (code in 100..499) {
                            winner.complete(ProxyTestResult.Reachable(elapsedMs))
                        } else {
                            lastError.set("HTTP $code")
                        }
                    } catch (e: Exception) {
                        lastError.set(e.message ?: e.javaClass.simpleName)
                    } finally {
                        runCatching { conn?.disconnect() }
                        if (remaining.decrementAndGet() == 0 && !winner.isCompleted) {
                            winner.cancel()
                        }
                    }
                }
            }

            val result = try {
                withTimeoutOrNull(timeoutMs.toLong() + 300L) {
                    winner.await()
                }
            } catch (_: Exception) {
                null
            }
            jobs.forEach { it.cancel() }
            result ?: ProxyTestResult.Unreachable(lastError.get())
        }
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
