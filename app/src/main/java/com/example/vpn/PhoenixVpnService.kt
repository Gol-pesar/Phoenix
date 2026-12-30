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
import com.example.model.LogLevel
import com.example.model.PerAppMode
import com.example.model.TunnelStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class PhoenixVpnService : VpnService(), PsiphonTunnel.HostService {

    companion object {
        const val ACTION_START = "com.example.vpn.ACTION_START"
        const val ACTION_STOP = "com.example.vpn.ACTION_STOP"
        const val ACTION_PAUSE_VPN = "com.example.vpn.ACTION_PAUSE_VPN"
        const val ACTION_RESUME_VPN = "com.example.vpn.ACTION_RESUME_VPN"
        const val ACTION_KILL_SERVER = "com.example.vpn.ACTION_KILL_SERVER"
        const val ACTION_RECONNECT = "com.example.vpn.ACTION_RECONNECT"
        const val ACTION_REQUEST_STATE = "com.example.vpn.ACTION_REQUEST_STATE"

        private const val NOTIFICATION_CHANNEL_ID = "phoenix_vpn_channel"
        private const val NOTIFICATION_ID = 4201
    }

    private data class ActiveRunParams(
        val configFilePath: String = "",
        val serverEntriesFilePath: String = "",
        val hasBootstrapServers: Boolean = false,
        val perAppMode: PerAppMode = PerAppMode.ALL_APPS,
        val selectedPackages: Set<String> = emptySet(),
        val lanProxyEnabled: Boolean = false,
        val socksPort: Int = 23080,
        val httpPort: Int = 23081,
        val egressRegion: String = "",
        val upstreamEnabled: Boolean = false,
        val frontingSummary: String = "Fronting=OFF",
        val attemptId: Long = 0L,
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tunnelLifecycleMutex = kotlinx.coroutines.sync.Mutex()

    private var psiphonTunnel: PsiphonTunnel? = null
    private var vpnInterface: ParcelFileDescriptor? = null
    private var tun2Socks: PhoenixTun2Socks? = null
    private var ghostDropWatchdogJob: Job? = null

    @Volatile
    private var activeParams: ActiveRunParams = ActiveRunParams()
    private val isRunning = AtomicBoolean(false)
    private val isRestarting = AtomicBoolean(false)
    private val isConnected = AtomicBoolean(false)
    private val isGhostStandby = AtomicBoolean(false)
    private val listeningSocksPort = AtomicInteger(0)
    private val listeningHttpPort = AtomicInteger(0)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_REQUEST_STATE -> {
                broadcastTelemetry()
                return if (isRunning.get()) START_STICKY else START_NOT_STICKY
            }
            ACTION_PAUSE_VPN -> {
                pauseVpnForGhostMode()
                return START_STICKY
            }
            ACTION_RESUME_VPN -> {
                resumeVpnFromGhostMode()
                return START_STICKY
            }
            ACTION_KILL_SERVER, ACTION_STOP -> {
                stopTunnelAndSelf()
                return START_NOT_STICKY
            }
            ACTION_RECONNECT -> {
                serviceScope.launch {
                    emitLog(LogLevel.INFO, "Reconnecting Psiphon tunnel…")
                    try {
                        psiphonTunnel?.reconnectPsiphon()
                    } catch (e: Exception) {
                        emitLog(LogLevel.ERROR, "Reconnect failed: ${e.message}")
                    }
                }
                return START_STICKY
            }
            else -> {
                val params = extractRunParams(intent)
                promoteToForeground(isConnected = false, isGhost = false)
                startTunnelAsync(params)
                return START_STICKY
            }
        }
    }

    private fun extractRunParams(intent: Intent?): ActiveRunParams {
        if (intent == null) return activeParams
        return ActiveRunParams(
            configFilePath = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CONFIG_FILE_PATH).orEmpty(),
            serverEntriesFilePath = intent.getStringExtra(PhoenixVpnIpc.EXTRA_SERVER_ENTRIES_FILE_PATH).orEmpty(),
            hasBootstrapServers = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_HAS_BOOTSTRAP_SERVERS, false),
            perAppMode = PhoenixVpnIpc.readPerAppMode(intent),
            selectedPackages = intent.getStringArrayListExtra(PhoenixVpnIpc.EXTRA_SELECTED_PACKAGES)?.toSet().orEmpty(),
            lanProxyEnabled = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_LAN_PROXY_ENABLED, false),
            socksPort = intent.getIntExtra(PhoenixVpnIpc.EXTRA_SOCKS_PORT, 23080),
            httpPort = intent.getIntExtra(PhoenixVpnIpc.EXTRA_HTTP_PORT, 23081),
            egressRegion = intent.getStringExtra(PhoenixVpnIpc.EXTRA_EGRESS_REGION).orEmpty(),
            upstreamEnabled = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_UPSTREAM_ENABLED, false),
            frontingSummary = intent.getStringExtra(PhoenixVpnIpc.EXTRA_FRONTING_SUMMARY) ?: "Fronting=OFF",
            attemptId = PhoenixVpnIpc.readAttemptId(intent),
        )
    }

    private fun readFileText(path: String): String {
        if (path.isBlank()) return ""
        return runCatching {
            val f = File(path)
            if (f.exists() && f.isFile) f.readText(Charsets.UTF_8) else ""
        }.getOrDefault("")
    }

    private fun startTunnelAsync(params: ActiveRunParams) {
        serviceScope.launch {
            tunnelLifecycleMutex.lock()
            try {
                val wasRunning = isRunning.get() || psiphonTunnel != null
                if (wasRunning) {
                    isRestarting.set(true)
                    emitLog(LogLevel.INFO, "Switching Phoenix tunnel to updated strategy…")
                    stopTunnelCoreOnly()
                }

                isRunning.set(true)
                isRestarting.set(false)
                isGhostStandby.set(false)
                ghostDropWatchdogJob?.cancel()
                ghostDropWatchdogJob = null
                activeParams = params
                isConnected.set(false)
                listeningSocksPort.set(0)
                listeningHttpPort.set(0)
                TunnelStateHolder.resetSessionCounters()
                TunnelStateHolder.updateLanIp(NetworkUtils.detectLanIpv4Address())
                TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                broadcastTelemetry()

                emitLog(
                    LogLevel.INFO,
                    "Starting Phoenix (Psiphon Core 2.0.44) | Region=${params.egressRegion.ifBlank { "AUTO" }} | LAN=${params.lanProxyEnabled} | Upstream=${params.upstreamEnabled} | ${params.frontingSummary}",
                )

                if (!params.hasBootstrapServers) {
                    val missingMsg =
                        "No Psiphon server list loaded. Import psiphon_config.json or embedded_server_entries / server-entry.dat in Settings → Psiphon Core."
                    emitLog(LogLevel.WARN, missingMsg)
                    TunnelStateHolder.updateStatus(TunnelStatus.ERROR, missingMsg)
                    broadcastTelemetry()
                    isRunning.set(false)
                    isConnected.set(false)
                    stopForegroundCompat()
                    stopSelf()
                    return@launch
                }

                // Do NOT establish a catch-all 0.0.0.0/0 TUN before Psiphon connects:
                // doing so resets Android's active network monitor mid-handshake and drops non-proxy packets.
                // Psiphon Core establishes its tunnel first over the live network, and VpnService binds cleanly once connected.
                val serverEntries = readFileText(params.serverEntriesFilePath)
                val tunnel = PsiphonTunnel.newPsiphonTunnel(this@PhoenixVpnService)
                tunnel.setVpnMode(true)
                psiphonTunnel = tunnel

                tunnel.startTunneling(serverEntries)
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                emitLog(LogLevel.ERROR, "Failed to start Psiphon tunnel: $msg")
                TunnelStateHolder.updateStatus(TunnelStatus.ERROR, msg)
                broadcastTelemetry()
                isRunning.set(false)
                isRestarting.set(false)
                isConnected.set(false)
                closeVpnInterface()
                stopForegroundCompat()
                stopSelf()
            } finally {
                tunnelLifecycleMutex.unlock()
            }
        }
    }

    @Synchronized
    private fun ensureVpnInterfaceActive(params: ActiveRunParams, socksProxyPort: Int, httpProxyPort: Int) {
        if (!isRunning.get() || socksProxyPort <= 0) return
        if (vpnInterface != null) return

        val builder = Builder()
            .setSession("Phoenix")
            .setMtu(1500)
            .addAddress("10.10.0.2", 32)
            // Route 100% of IPv4 traffic (Telegram MTProto, WhatsApp, Instagram, browsers, DNS) through
            // PhoenixTun2Socks -> Psiphon SOCKS5 so no app ever needs manual SOCKS proxy setup.
            .addRoute("0.0.0.0", 0)
            .addDnsServer("10.10.0.1")
            .addDnsServer("1.1.1.1")

        val selfPkg = packageName
        when (params.perAppMode) {
            PerAppMode.ALL_APPS -> {
                runCatching { builder.addDisallowedApplication(selfPkg) }
                emitLog(LogLevel.INFO, "Per-App Routing: ALL_APPS (self excluded)")
            }
            PerAppMode.BYPASS_SELECTED -> {
                val bypassList = params.selectedPackages + selfPkg
                var applied = 0
                bypassList.forEach { pkg ->
                    if (runCatching { builder.addDisallowedApplication(pkg) }.isSuccess) {
                        applied++
                    }
                }
                emitLog(LogLevel.INFO, "Per-App Routing: BYPASS_SELECTED ($applied apps bypassed)")
            }
            PerAppMode.PROXY_SELECTED -> {
                val allowedList = params.selectedPackages.filter { it != selfPkg }
                if (allowedList.isEmpty()) {
                    runCatching { builder.addDisallowedApplication(selfPkg) }
                    emitLog(LogLevel.WARN, "Per-App Routing: PROXY_SELECTED empty, falling back to ALL_APPS")
                } else {
                    var applied = 0
                    allowedList.forEach { pkg ->
                        if (runCatching { builder.addAllowedApplication(pkg) }.isSuccess) {
                            applied++
                        }
                    }
                    emitLog(LogLevel.INFO, "Per-App Routing: PROXY_SELECTED ($applied apps proxied)")
                }
            }
        }

        // Also advertise direct loopback HTTP proxy on Android Q+ for zero-copy HTTP/HTTPS apps,
        // while all raw TCP apps (Telegram, MTProto, DNS) flow transparently over Tun2Socks -> SOCKS5.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && httpProxyPort > 0) {
            builder.setHttpProxy(ProxyInfo.buildDirectProxy("127.0.0.1", httpProxyPort))
            emitLog(LogLevel.TUNNEL, "VPN active: Full Tun2Socks (: $socksProxyPort) + Direct HTTP Proxy (:$httpProxyPort)")
        } else {
            emitLog(LogLevel.TUNNEL, "VPN active: Full Tun2Socks -> 127.0.0.1:$socksProxyPort")
        }

        val established = builder.establish()
            ?: throw IOException("VpnService.Builder.establish() returned null (VPN permission not granted)")
        vpnInterface = established

        tun2Socks?.stop()
        tun2Socks = PhoenixTun2Socks(
            vpnInterface = established,
            socksHost = "127.0.0.1",
            socksPort = socksProxyPort,
            onLog = { level, message -> emitLog(level, message) },
        ).also { it.start() }
    }

    private fun pauseVpnForGhostMode() {
        serviceScope.launch {
            tunnelLifecycleMutex.lock()
            try {
                if (!isRunning.get() || psiphonTunnel == null) {
                    isGhostStandby.set(false)
                    stopTunnelCoreOnly()
                    TunnelStateHolder.updateStatus(TunnelStatus.DISCONNECTED)
                    broadcastTelemetry()
                    stopForegroundCompat()
                    stopSelf()
                    return@launch
                }
                isGhostStandby.set(true)
                closeVpnInterface()
                TunnelStateHolder.updateStatus(TunnelStatus.GHOST_STANDBY)
                broadcastTelemetry()
                updateNotification(isConnected = false, isGhost = true)
                emitLog(
                    LogLevel.TUNNEL,
                    "Ghost Mode active: Android VPN disabled while Psiphon core stays alive in standby.",
                )
            } finally {
                tunnelLifecycleMutex.unlock()
            }
        }
    }

    private fun resumeVpnFromGhostMode() {
        serviceScope.launch {
            tunnelLifecycleMutex.lock()
            try {
                if (!isRunning.get() || psiphonTunnel == null) {
                    isGhostStandby.set(false)
                    TunnelStateHolder.updateStatus(TunnelStatus.DISCONNECTED)
                    broadcastTelemetry()
                    stopForegroundCompat()
                    stopSelf()
                    return@launch
                }
                isGhostStandby.set(false)
                ghostDropWatchdogJob?.cancel()
                ghostDropWatchdogJob = null
                if (isConnected.get()) {
                    val socksPort = listeningSocksPort.get().takeIf { it > 0 } ?: activeParams.socksPort
                    val httpPort = listeningHttpPort.get().takeIf { it > 0 } ?: activeParams.httpPort
                    try {
                        ensureVpnInterfaceActive(activeParams, socksPort, httpPort)
                        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTED)
                        broadcastTelemetry()
                        updateNotification(isConnected = true, isGhost = false)
                        emitLog(
                            LogLevel.TUNNEL,
                            "Resumed from Ghost Mode: live Psiphon tunnel attached to VPN instantly.",
                        )
                    } catch (e: Exception) {
                        val msg = e.message ?: e.javaClass.simpleName
                        emitLog(LogLevel.ERROR, "Failed to resume VPN from Ghost Mode: $msg")
                        TunnelStateHolder.updateStatus(TunnelStatus.ERROR, msg)
                        broadcastTelemetry()
                    }
                } else {
                    TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                    broadcastTelemetry()
                    updateNotification(isConnected = false, isGhost = false)
                    emitLog(LogLevel.INFO, "Resuming from Ghost Mode: awaiting live Psiphon core…")
                }
            } finally {
                tunnelLifecycleMutex.unlock()
            }
        }
    }

    private fun stopTunnelCoreOnly() {
        // Flip isRunning BEFORE calling psiphonTunnel.stop() so onExiting() never emits a spurious DISCONNECTED during restarts
        isRunning.set(false)
        isConnected.set(false)
        isGhostStandby.set(false)
        ghostDropWatchdogJob?.cancel()
        ghostDropWatchdogJob = null
        listeningSocksPort.set(0)
        listeningHttpPort.set(0)
        val existing = psiphonTunnel
        psiphonTunnel = null
        runCatching { existing?.stop() }
        closeVpnInterface()
    }

    private fun stopTunnelAndSelf(reasonLog: String? = null) {
        isGhostStandby.set(false)
        ghostDropWatchdogJob?.cancel()
        ghostDropWatchdogJob = null
        TunnelStateHolder.updateStatus(TunnelStatus.STOPPING)
        broadcastTelemetry()
        emitLog(LogLevel.INFO, reasonLog ?: "Stopping Phoenix server & tunnel…")
        serviceScope.launch {
            tunnelLifecycleMutex.lock()
            try {
                isRestarting.set(false)
                stopTunnelCoreOnly()
                TunnelStateHolder.updateStatus(TunnelStatus.DISCONNECTED)
                broadcastTelemetry()
                emitLog(LogLevel.INFO, "Server killed and tunnel disconnected cleanly.")
                stopForegroundCompat()
                stopSelf()
            } finally {
                tunnelLifecycleMutex.unlock()
            }
        }
    }

    @Synchronized
    private fun closeVpnInterface() {
        runCatching { tun2Socks?.stop() }
        tun2Socks = null
        runCatching { vpnInterface?.close() }
        vpnInterface = null
    }

    override fun onRevoke() {
        if (isGhostStandby.get()) {
            // VPN interface is intentionally paused in Ghost Mode; keep Psiphon core alive.
            super.onRevoke()
            return
        }
        emitLog(LogLevel.WARN, "VPN permission revoked by system.")
        stopTunnelAndSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnelCoreOnly()
        serviceScope.cancel()
        super.onDestroy()
    }

    // ---- IPC Broadcast Helpers (package-scoped, never exported) ----

    private fun broadcastTelemetry() {
        val intent = Intent(PhoenixVpnIpc.ACTION_TELEMETRY_UPDATE).setPackage(packageName)
        PhoenixVpnIpc.putTelemetryExtras(intent, TunnelStateHolder.telemetry.value, activeParams.attemptId)
        sendBroadcast(intent)
    }

    private fun emitLog(level: LogLevel, message: String) {
        TunnelStateHolder.appendLog(level, message)
        val intent = Intent(PhoenixVpnIpc.ACTION_LOG_APPEND).setPackage(packageName)
        PhoenixVpnIpc.putLogExtras(intent, level, message)
        sendBroadcast(intent)
    }

    // ---- PsiphonTunnel.HostService Implementation ----

    override fun getContext(): Context = applicationContext

    override fun getPsiphonConfig(): String {
        val json = readFileText(activeParams.configFilePath).ifBlank {
            PsiphonConfigBuilder.buildConfigJson(applicationContext, com.example.model.PhoenixSettings())
        }
        emitLog(
            LogLevel.INFO,
            "Loaded Psiphon config (Listen=${if (activeParams.lanProxyEnabled) "any (LAN)" else "127.0.0.1 (local)"}, SOCKS=${activeParams.socksPort}, HTTP=${activeParams.httpPort})",
        )
        return json
    }

    override fun bindToDevice(fileDescriptor: Long) {
        if (vpnInterface != null && !protect(fileDescriptor.toInt())) {
            throw PsiphonTunnel.Exception("VpnService.protect($fileDescriptor) failed")
        }
    }

    override fun onDiagnosticMessage(message: String) {
        val level = when {
            message.contains("error", ignoreCase = true) || message.contains("failed", ignoreCase = true) -> LogLevel.WARN
            message.contains("tunnel", ignoreCase = true) || message.contains("connected", ignoreCase = true) -> LogLevel.TUNNEL
            else -> LogLevel.INFO
        }
        emitLog(level, message)
    }

    override fun onAvailableEgressRegions(regions: MutableList<String>) {
        TunnelStateHolder.updateRegions(availableRegions = regions.toList())
        broadcastTelemetry()
        emitLog(LogLevel.INFO, "Available egress regions: ${regions.joinToString(", ")}")
    }

    override fun onSocksProxyPortInUse(port: Int) {
        emitLog(LogLevel.WARN, "SOCKS5 port $port already in use; Psiphon will assign alternate port.")
    }

    override fun onHttpProxyPortInUse(port: Int) {
        emitLog(LogLevel.WARN, "HTTP port $port already in use; Psiphon will assign alternate port.")
    }

    override fun onListeningSocksProxyPort(port: Int) {
        listeningSocksPort.set(port)
        TunnelStateHolder.updatePorts(socksPort = port)
        broadcastTelemetry()
        val iface = if (activeParams.lanProxyEnabled) TunnelStateHolder.telemetry.value.lanIpAddress.ifBlank { "0.0.0.0" } else "127.0.0.1"
        emitLog(LogLevel.TUNNEL, "SOCKS5 proxy listening on $iface:$port")
        if (isConnected.get() && isRunning.get() && !isGhostStandby.get()) {
            val httpPort = listeningHttpPort.get().takeIf { it > 0 } ?: activeParams.httpPort
            serviceScope.launch {
                runCatching { ensureVpnInterfaceActive(activeParams, port, httpPort) }
                    .onFailure { e -> emitLog(LogLevel.WARN, "Could not bind Tun2Socks VPN: ${e.message}") }
            }
        }
    }

    override fun onListeningHttpProxyPort(port: Int) {
        listeningHttpPort.set(port)
        TunnelStateHolder.updatePorts(httpPort = port)
        broadcastTelemetry()
        val iface = if (activeParams.lanProxyEnabled) TunnelStateHolder.telemetry.value.lanIpAddress.ifBlank { "0.0.0.0" } else "127.0.0.1"
        emitLog(LogLevel.TUNNEL, "HTTP proxy listening on $iface:$port")
        if (isConnected.get() && isRunning.get() && !isGhostStandby.get()) {
            val socksPort = listeningSocksPort.get().takeIf { it > 0 } ?: activeParams.socksPort
            serviceScope.launch {
                runCatching { ensureVpnInterfaceActive(activeParams, socksPort, port) }
                    .onFailure { e -> emitLog(LogLevel.WARN, "Could not bind VPN interface: ${e.message}") }
            }
        }
    }

    override fun onUpstreamProxyError(message: String) {
        emitLog(LogLevel.ERROR, "Upstream proxy error: $message")
        if (isGhostStandby.get()) {
            stopTunnelAndSelf("Ghost Mode killed automatically due to upstream proxy error: $message")
            return
        }
        TunnelStateHolder.updateStatus(TunnelStatus.ERROR, message)
        broadcastTelemetry()
    }

    override fun onConnecting() {
        isConnected.set(false)
        if (isGhostStandby.get()) {
            // If the live Psiphon server drops while in Ghost Mode and doesn't recover within 2.5s,
            // automatically kill Ghost Mode + server so no dead standby lingers.
            emitLog(LogLevel.WARN, "Ghost Mode: background server disconnected — checking liveness (2.5s)…")
            ghostDropWatchdogJob?.cancel()
            ghostDropWatchdogJob = serviceScope.launch {
                delay(2_500L)
                if (isGhostStandby.get() && !isConnected.get()) {
                    stopTunnelAndSelf("Ghost Mode killed automatically: background server disconnected.")
                }
            }
            return
        }
        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
        broadcastTelemetry()
        emitLog(LogLevel.TUNNEL, "Connecting to Psiphon network…")
        updateNotification(isConnected = false, isGhost = false)
    }

    override fun onConnected() {
        isConnected.set(true)
        ghostDropWatchdogJob?.cancel()
        ghostDropWatchdogJob = null
        if (isGhostStandby.get()) {
            TunnelStateHolder.updateStatus(TunnelStatus.GHOST_STANDBY)
            broadcastTelemetry()
            emitLog(LogLevel.TUNNEL, "Ghost Mode: background Psiphon core ready (VPN paused).")
            updateNotification(isConnected = false, isGhost = true)
            return
        }
        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTED)
        broadcastTelemetry()
        emitLog(LogLevel.TUNNEL, "Psiphon tunnel CONNECTED.")
        updateNotification(isConnected = true, isGhost = false)
        val socksPort = listeningSocksPort.get().takeIf { it > 0 } ?: activeParams.socksPort
        val httpPort = listeningHttpPort.get().takeIf { it > 0 } ?: activeParams.httpPort
        if (isRunning.get() && socksPort > 0) {
            serviceScope.launch {
                runCatching { ensureVpnInterfaceActive(activeParams, socksPort, httpPort) }
                    .onFailure { e -> emitLog(LogLevel.WARN, "VPN interface binding notice: ${e.message}") }
            }
        }
    }

    override fun onConnectedServerRegion(region: String) {
        TunnelStateHolder.updateRegions(connectedRegion = region)
        broadcastTelemetry()
        emitLog(LogLevel.TUNNEL, "Connected exit region: $region")
        val ghost = isGhostStandby.get()
        updateNotification(isConnected = !ghost, isGhost = ghost)
    }

    override fun onClientRegion(region: String) {
        TunnelStateHolder.updateRegions(clientRegion = region)
        broadcastTelemetry()
    }

    override fun onClientAddress(address: String) {
        TunnelStateHolder.updateRegions(clientAddress = address)
        broadcastTelemetry()
    }

    override fun onBytesTransferred(sent: Long, received: Long) {
        TunnelStateHolder.updateBytesTransferred(sent, received)
        broadcastTelemetry()
    }

    override fun onStartedWaitingForNetworkConnectivity() {
        if (isGhostStandby.get()) {
            stopTunnelAndSelf("Ghost Mode killed automatically: network connectivity lost.")
            return
        }
        TunnelStateHolder.updateStatus(TunnelStatus.WAITING_FOR_NETWORK)
        broadcastTelemetry()
        emitLog(LogLevel.WARN, "Waiting for network connectivity…")
    }

    override fun onStoppedWaitingForNetworkConnectivity() {
        if (!isGhostStandby.get()) {
            TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
            broadcastTelemetry()
        }
        emitLog(LogLevel.INFO, "Network connectivity restored.")
    }

    override fun onExiting() {
        emitLog(LogLevel.INFO, "Psiphon core exiting.")
        if (isRunning.get() && !isRestarting.get()) {
            val wasGhost = isGhostStandby.get()
            isRunning.set(false)
            isConnected.set(false)
            isGhostStandby.set(false)
            ghostDropWatchdogJob?.cancel()
            ghostDropWatchdogJob = null
            closeVpnInterface()
            TunnelStateHolder.updateStatus(TunnelStatus.DISCONNECTED)
            broadcastTelemetry()
            if (wasGhost) {
                emitLog(LogLevel.WARN, "Ghost Mode killed automatically: Psiphon core exited.")
            }
            stopForegroundCompat()
            stopSelf()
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

    private fun buildNotification(isConnected: Boolean, isGhost: Boolean = false): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val killIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PhoenixVpnService::class.java).apply { action = ACTION_KILL_SERVER },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val telemetry = TunnelStateHolder.telemetry.value
        val regionSuffix = telemetry.connectedRegion.takeIf { it.isNotBlank() }?.let { " • $it" } ?: ""
        val title = when {
            isGhost -> getString(R.string.vpn_notification_ghost) + regionSuffix
            isConnected -> getString(R.string.vpn_notification_connected) + regionSuffix
            else -> getString(R.string.vpn_notification_connecting)
        }

        val actionLabel = if (isGhost) {
            getString(R.string.vpn_notification_kill_action)
        } else {
            getString(R.string.vpn_notification_disconnect_action)
        }

        val contentText = buildString {
            if (telemetry.activeSocksPort > 0) {
                append("SOCKS5 :${telemetry.activeSocksPort}")
            }
            if (telemetry.activeHttpPort > 0) {
                if (isNotEmpty()) append(" • ")
                append("HTTP :${telemetry.activeHttpPort}")
            }
            if (activeParams.lanProxyEnabled) {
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
            .addAction(0, actionLabel, killIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun promoteToForeground(isConnected: Boolean, isGhost: Boolean = false) {
        val notification = buildNotification(isConnected, isGhost)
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

    private fun updateNotification(isConnected: Boolean, isGhost: Boolean = false) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, buildNotification(isConnected, isGhost))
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
