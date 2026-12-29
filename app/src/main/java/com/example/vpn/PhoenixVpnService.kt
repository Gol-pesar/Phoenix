package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import ca.psiphon.PsiphonTunnel
import com.example.MainActivity
import com.example.R
import com.example.data.NetworkUtils
import com.example.data.SettingsRepository
import com.example.model.LogLevel
import com.example.model.PerAppMode
import com.example.model.PhoenixSettings
import com.example.model.TunnelStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class PhoenixVpnService : VpnService(), PsiphonTunnel.HostService {

    companion object {
        const val ACTION_START = "com.example.vpn.ACTION_START"
        const val ACTION_STOP = "com.example.vpn.ACTION_STOP"
        const val ACTION_RECONNECT = "com.example.vpn.ACTION_RECONNECT"

        private const val NOTIFICATION_CHANNEL_ID = "phoenix_vpn_channel"
        private const val NOTIFICATION_ID = 4201
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var settingsRepository: SettingsRepository

    private var psiphonTunnel: PsiphonTunnel? = null
    private var vpnInterface: ParcelFileDescriptor? = null
    @Volatile
    private var activeSettings: PhoenixSettings = PhoenixSettings()
    private val isRunning = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        settingsRepository = SettingsRepository(applicationContext)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTunnelAndSelf()
                return START_NOT_STICKY
            }
            ACTION_RECONNECT -> {
                serviceScope.launch {
                    TunnelStateHolder.appendLog(LogLevel.INFO, "Reconnecting Psiphon tunnel…")
                    try {
                        psiphonTunnel?.reconnectPsiphon()
                    } catch (e: Exception) {
                        TunnelStateHolder.appendLog(LogLevel.ERROR, "Reconnect failed: ${e.message}")
                    }
                }
                return START_STICKY
            }
            else -> {
                promoteToForeground(isConnected = false)
                startTunnelAsync()
                return START_STICKY
            }
        }
    }

    private fun startTunnelAsync() {
        if (!isRunning.compareAndSet(false, true)) {
            TunnelStateHolder.appendLog(LogLevel.INFO, "Tunnel already active; restarting with latest settings…")
            stopTunnelCoreOnly()
            isRunning.set(true)
        }

        serviceScope.launch {
            try {
                val settings = settingsRepository.settingsFlow.first()
                activeSettings = settings
                TunnelStateHolder.resetSessionCounters()
                TunnelStateHolder.updateLanIp(NetworkUtils.detectLanIpv4Address())
                TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                TunnelStateHolder.appendLog(
                    LogLevel.INFO,
                    "Starting Phoenix (Psiphon Core 2.0.44) | Region=${settings.egressRegion.ifBlank { "AUTO" }} | LAN=${settings.lanProxyEnabled} | Upstream=${settings.upstreamProxyEnabled}",
                )

                // Establish Android VpnService TUN interface with Per-App Proxy / Bypass rules
                establishVpnInterface(settings, httpProxyPort = null)

                val tunnel = PsiphonTunnel.newPsiphonTunnel(this@PhoenixVpnService)
                tunnel.setVpnMode(true)
                psiphonTunnel = tunnel

                val embeddedEntries = settings.embeddedServerEntries.trim()
                tunnel.startTunneling(embeddedEntries)
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                TunnelStateHolder.appendLog(LogLevel.ERROR, "Failed to start Psiphon tunnel: $msg")
                TunnelStateHolder.updateStatus(TunnelStatus.ERROR, msg)
                isRunning.set(false)
                closeVpnInterface()
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    @Synchronized
    private fun establishVpnInterface(settings: PhoenixSettings, httpProxyPort: Int?) {
        closeVpnInterface()
        val builder = Builder()
            .setSession("Phoenix")
            .setMtu(1500)
            .addAddress("10.10.0.2", 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("1.1.1.1")
            .addDnsServer("8.8.8.8")

        // Apply Per-App Proxy / Bypass rules
        val selfPkg = packageName
        when (settings.perAppMode) {
            PerAppMode.ALL_APPS -> {
                try {
                    builder.addDisallowedApplication(selfPkg)
                } catch (_: Exception) {
                }
                TunnelStateHolder.appendLog(LogLevel.INFO, "Per-App Routing: ALL_APPS (self excluded)")
            }
            PerAppMode.BYPASS_SELECTED -> {
                val bypassList = settings.selectedPackages + selfPkg
                var applied = 0
                bypassList.forEach { pkg ->
                    try {
                        builder.addDisallowedApplication(pkg)
                        applied++
                    } catch (_: Exception) {
                    }
                }
                TunnelStateHolder.appendLog(LogLevel.INFO, "Per-App Routing: BYPASS_SELECTED ($applied apps bypassed)")
            }
            PerAppMode.PROXY_SELECTED -> {
                val allowedList = settings.selectedPackages.filter { it != selfPkg }
                if (allowedList.isEmpty()) {
                    try {
                        builder.addDisallowedApplication(selfPkg)
                    } catch (_: Exception) {
                    }
                    TunnelStateHolder.appendLog(LogLevel.WARN, "Per-App Routing: PROXY_SELECTED empty, falling back to ALL_APPS")
                } else {
                    var applied = 0
                    allowedList.forEach { pkg ->
                        try {
                            builder.addAllowedApplication(pkg)
                            applied++
                        } catch (_: Exception) {
                        }
                    }
                    TunnelStateHolder.appendLog(LogLevel.INFO, "Per-App Routing: PROXY_SELECTED ($applied apps proxied)")
                }
            }
        }

        // Route system HTTP/HTTPS through Psiphon local HTTP proxy on Android 10+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && httpProxyPort != null && httpProxyPort > 0) {
            builder.setHttpProxy(ProxyInfo.buildDirectProxy("127.0.0.1", httpProxyPort))
            TunnelStateHolder.appendLog(LogLevel.TUNNEL, "Applied VPN HTTP Proxy -> 127.0.0.1:$httpProxyPort")
        }

        vpnInterface = builder.establish()
        if (vpnInterface == null) {
            throw IOException("VpnService.Builder.establish() returned null (VPN permission not granted)")
        }
    }

    private fun stopTunnelCoreOnly() {
        try {
            psiphonTunnel?.stop()
        } catch (_: Exception) {
        }
        psiphonTunnel = null
        closeVpnInterface()
        isRunning.set(false)
    }

    private fun stopTunnelAndSelf() {
        TunnelStateHolder.updateStatus(TunnelStatus.STOPPING)
        TunnelStateHolder.appendLog(LogLevel.INFO, "Stopping Phoenix tunnel…")
        serviceScope.launch {
            stopTunnelCoreOnly()
            TunnelStateHolder.updateStatus(TunnelStatus.DISCONNECTED)
            TunnelStateHolder.appendLog(LogLevel.INFO, "Tunnel disconnected cleanly.")
            stopForegroundCompat()
            stopSelf()
        }
    }

    @Synchronized
    private fun closeVpnInterface() {
        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null
    }

    override fun onRevoke() {
        TunnelStateHolder.appendLog(LogLevel.WARN, "VPN permission revoked by system.")
        stopTunnelAndSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnelCoreOnly()
        serviceScope.cancel()
        super.onDestroy()
    }

    // ---- PsiphonTunnel.HostService Implementation ----

    override fun getContext(): Context = applicationContext

    override fun getPsiphonConfig(): String {
        val json = PsiphonConfigBuilder.buildConfigJson(applicationContext, activeSettings)
        TunnelStateHolder.appendLog(
            LogLevel.INFO,
            "Loaded Psiphon config (Listen=${if (activeSettings.lanProxyEnabled) "0.0.0.0" else "127.0.0.1"}, SOCKS=${activeSettings.localSocksPort}, HTTP=${activeSettings.localHttpPort})",
        )
        return json
    }

    override fun bindToDevice(fileDescriptor: Long) {
        if (!protect(fileDescriptor.toInt())) {
            throw PsiphonTunnel.Exception("VpnService.protect($fileDescriptor) failed")
        }
    }

    override fun onDiagnosticMessage(message: String) {
        val level = when {
            message.contains("error", ignoreCase = true) || message.contains("failed", ignoreCase = true) -> LogLevel.WARN
            message.contains("tunnel", ignoreCase = true) || message.contains("connected", ignoreCase = true) -> LogLevel.TUNNEL
            else -> LogLevel.INFO
        }
        TunnelStateHolder.appendLog(level, message)
    }

    override fun onAvailableEgressRegions(regions: MutableList<String>) {
        TunnelStateHolder.updateRegions(availableRegions = regions.toList())
        TunnelStateHolder.appendLog(LogLevel.INFO, "Available egress regions: ${regions.joinToString(", ")}")
    }

    override fun onSocksProxyPortInUse(port: Int) {
        TunnelStateHolder.appendLog(LogLevel.WARN, "SOCKS5 port $port already in use; Psiphon will assign alternate port.")
    }

    override fun onHttpProxyPortInUse(port: Int) {
        TunnelStateHolder.appendLog(LogLevel.WARN, "HTTP port $port already in use; Psiphon will assign alternate port.")
    }

    override fun onListeningSocksProxyPort(port: Int) {
        TunnelStateHolder.updatePorts(socksPort = port)
        val iface = if (activeSettings.lanProxyEnabled) TunnelStateHolder.telemetry.value.lanIpAddress.ifBlank { "0.0.0.0" } else "127.0.0.1"
        TunnelStateHolder.appendLog(LogLevel.TUNNEL, "SOCKS5 proxy listening on $iface:$port")
    }

    override fun onListeningHttpProxyPort(port: Int) {
        TunnelStateHolder.updatePorts(httpPort = port)
        val iface = if (activeSettings.lanProxyEnabled) TunnelStateHolder.telemetry.value.lanIpAddress.ifBlank { "0.0.0.0" } else "127.0.0.1"
        TunnelStateHolder.appendLog(LogLevel.TUNNEL, "HTTP proxy listening on $iface:$port")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isRunning.get()) {
            serviceScope.launch {
                try {
                    establishVpnInterface(activeSettings, httpProxyPort = port)
                } catch (e: Exception) {
                    TunnelStateHolder.appendLog(LogLevel.WARN, "Could not bind VPN HTTP proxy: ${e.message}")
                }
            }
        }
    }

    override fun onUpstreamProxyError(message: String) {
        TunnelStateHolder.appendLog(LogLevel.ERROR, "Upstream proxy error: $message")
        TunnelStateHolder.updateStatus(TunnelStatus.ERROR, message)
    }

    override fun onConnecting() {
        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
        TunnelStateHolder.appendLog(LogLevel.TUNNEL, "Connecting to Psiphon network…")
        updateNotification(isConnected = false)
    }

    override fun onConnected() {
        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTED)
        TunnelStateHolder.appendLog(LogLevel.TUNNEL, "Psiphon tunnel CONNECTED.")
        updateNotification(isConnected = true)
    }

    override fun onConnectedServerRegion(region: String) {
        TunnelStateHolder.updateRegions(connectedRegion = region)
        TunnelStateHolder.appendLog(LogLevel.TUNNEL, "Connected exit region: $region")
        updateNotification(isConnected = true)
    }

    override fun onClientRegion(region: String) {
        TunnelStateHolder.updateRegions(clientRegion = region)
    }

    override fun onClientAddress(address: String) {
        TunnelStateHolder.updateRegions(clientAddress = address)
    }

    override fun onBytesTransferred(sent: Long, received: Long) {
        TunnelStateHolder.updateBytesTransferred(sent, received)
    }

    override fun onStartedWaitingForNetworkConnectivity() {
        TunnelStateHolder.updateStatus(TunnelStatus.WAITING_FOR_NETWORK)
        TunnelStateHolder.appendLog(LogLevel.WARN, "Waiting for network connectivity…")
    }

    override fun onStoppedWaitingForNetworkConnectivity() {
        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
        TunnelStateHolder.appendLog(LogLevel.INFO, "Network connectivity restored.")
    }

    override fun onExiting() {
        TunnelStateHolder.appendLog(LogLevel.INFO, "Psiphon core exiting.")
        if (isRunning.get()) {
            isRunning.set(false)
            TunnelStateHolder.updateStatus(TunnelStatus.DISCONNECTED)
        }
    }

    // ---- Notification Helpers ----

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.vpn_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.vpn_notification_channel_desc)
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(isConnected: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PhoenixVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val telemetry = TunnelStateHolder.telemetry.value
        val title = if (isConnected) {
            val regionSuffix = telemetry.connectedRegion.takeIf { it.isNotBlank() }?.let { " • $it" } ?: ""
            getString(R.string.vpn_notification_connected) + regionSuffix
        } else {
            getString(R.string.vpn_notification_connecting)
        }

        val contentText = buildString {
            if (telemetry.activeSocksPort > 0) {
                append("SOCKS5 :${telemetry.activeSocksPort}")
            }
            if (telemetry.activeHttpPort > 0) {
                if (isNotEmpty()) append(" • ")
                append("HTTP :${telemetry.activeHttpPort}")
            }
            if (activeSettings.lanProxyEnabled) {
                if (isNotEmpty()) append(" • ")
                append("LAN")
            }
            if (isEmpty()) {
                append("Psiphon Core 2.0.44")
            }
        }

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.vpn_notification_disconnect_action), stopIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun promoteToForeground(isConnected: Boolean) {
        val notification = buildNotification(isConnected)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(isConnected: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, buildNotification(isConnected))
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }
}
