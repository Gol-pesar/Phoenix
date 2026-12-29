package com.example.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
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
