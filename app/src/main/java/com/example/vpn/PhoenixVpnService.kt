package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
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
        val hop2EntriesFilePath: String = "",
        val hasBootstrapServers: Boolean = false,
        val perAppMode: PerAppMode = PerAppMode.ALL_APPS,
        val selectedPackages: Set<String> = emptySet(),
        val lanProxyEnabled: Boolean = false,
        val socksPort: Int = 23080,
        val httpPort: Int = 23081,
        val egressRegion: String = "",
        val upstreamEnabled: Boolean = false,
        val psiphonInPsiphon: Boolean = false,
        val muxEnabled: Boolean = true,
        val muxConcurrency: Int = 8,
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
    private val isHop1Connected = AtomicBoolean(false)
    private val isHop2Connected = AtomicBoolean(false)
    private val isGhostStandby = AtomicBoolean(false)

    private val listeningSocksPort = AtomicInteger(0)
    private val listeningHttpPort = AtomicInteger(0)
    private val listeningHop2SocksPort = AtomicInteger(0)
    private val listeningHop2HttpPort = AtomicInteger(0)

    // ---- Hop 2 (:vpn_hop2) Bound Messenger Bridge for Psiphon in Psiphon ----

    @Volatile
    private var hop2ServiceMessenger: Messenger? = null

    @Volatile
    private var isHop2Bound: Boolean = false

    @Volatile
    private var pendingHop2StartPaths: Pair<String, String>? = null

    private val hop2ReplyHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                PhoenixVpnIpc.MSG_HOP2_LOG -> {
                    val lvlName = msg.data.getString(PhoenixVpnIpc.BUNDLE_LEVEL) ?: LogLevel.INFO.name
                    val lvl = runCatching { LogLevel.valueOf(lvlName) }.getOrDefault(LogLevel.INFO)
                    val text = msg.data.getString(PhoenixVpnIpc.BUNDLE_MESSAGE).orEmpty()
                    if (text.isNotEmpty()) emitLog(lvl, text)
                }
                PhoenixVpnIpc.MSG_HOP2_PORTS -> {
                    val sPort = msg.data.getInt(PhoenixVpnIpc.BUNDLE_SOCKS_PORT, 0)
                    val hPort = msg.data.getInt(PhoenixVpnIpc.BUNDLE_HTTP_PORT, 0)
                    if (sPort > 0) listeningHop2SocksPort.set(sPort)
                    if (hPort > 0) listeningHop2HttpPort.set(hPort)
                    TunnelStateHolder.updatePorts(
                        socksPort = sPort.takeIf { it > 0 },
                        httpPort = hPort.takeIf { it > 0 },
                    )
                    broadcastTelemetry()
                    if (isHop2Connected.get() && isRunning.get() && !isGhostStandby.get()) {
                        val effectiveSocks = listeningHop2SocksPort.get().takeIf { it > 0 } ?: activeParams.socksPort
                        val effectiveHttp = listeningHop2HttpPort.get().takeIf { it > 0 } ?: activeParams.httpPort
                        serviceScope.launch {
                            runCatching { ensureVpnInterfaceActive(activeParams, effectiveSocks, effectiveHttp) }
                                .onFailure { e -> emitLog(LogLevel.WARN, "Hop 2 VPN bind notice: ${e.message}") }
                        }
                    }
                }
                PhoenixVpnIpc.MSG_HOP2_REGION -> {
                    val reg = msg.data.getString(PhoenixVpnIpc.BUNDLE_REGION).orEmpty()
                    if (reg.isNotBlank()) {
                        TunnelStateHolder.updateRegions(connectedRegion = reg)
                        broadcastTelemetry()
                        val ghost = isGhostStandby.get()
                        updateNotification(isConnected = !ghost && isConnected.get(), isGhost = ghost)
                    }
                }
                PhoenixVpnIpc.MSG_HOP2_BYTES -> {
                    val sent = msg.data.getLong(PhoenixVpnIpc.BUNDLE_BYTES_SENT, 0L)
                    val recv = msg.data.getLong(PhoenixVpnIpc.BUNDLE_BYTES_RECV, 0L)
                    TunnelStateHolder.updateBytesTransferred(sent, recv)
                    broadcastTelemetry()
                }
                PhoenixVpnIpc.MSG_HOP2_CONNECTING -> {
                    val wasConnected = isHop2Connected.getAndSet(false)
                    if (isGhostStandby.get() && wasConnected) {
                        isConnected.set(false)
                        scheduleGhostDropWatchdog("Ghost Mode killed automatically: Hop 2 server disconnected.")
                    }
                }
                PhoenixVpnIpc.MSG_HOP2_CONNECTED -> {
                    val sPort = msg.data.getInt(PhoenixVpnIpc.BUNDLE_SOCKS_PORT, 0)
                    val hPort = msg.data.getInt(PhoenixVpnIpc.BUNDLE_HTTP_PORT, 0)
                    if (sPort > 0) listeningHop2SocksPort.set(sPort)
                    if (hPort > 0) listeningHop2HttpPort.set(hPort)

                    isHop2Connected.set(true)
                    isConnected.set(true)
                    ghostDropWatchdogJob?.cancel()
                    ghostDropWatchdogJob = null
                    TunnelStateHolder.updateHop2Connecting(false)

                    val effectiveSocks = listeningHop2SocksPort.get().takeIf { it > 0 } ?: activeParams.socksPort
                    val effectiveHttp = listeningHop2HttpPort.get().takeIf { it > 0 } ?: activeParams.httpPort
                    TunnelStateHolder.updatePorts(socksPort = effectiveSocks, httpPort = effectiveHttp)

                    if (isGhostStandby.get()) {
                        TunnelStateHolder.updateStatus(TunnelStatus.GHOST_STANDBY)
                        broadcastTelemetry()
                        updateNotification(isConnected = false, isGhost = true)
                        return
                    }

                    TunnelStateHolder.updateStatus(TunnelStatus.CONNECTED)
                    broadcastTelemetry()
                    updateNotification(isConnected = true, isGhost = false)
                    emitLog(
                        LogLevel.TUNNEL,
                        "Psiphon in Psiphon CONNECTED (Double-Hop active -> SOCKS :$effectiveSocks / HTTP :$effectiveHttp).",
                    )
                    if (isRunning.get() && effectiveSocks > 0) {
                        serviceScope.launch {
                            runCatching { ensureVpnInterfaceActive(activeParams, effectiveSocks, effectiveHttp) }
                                .onFailure { e -> emitLog(LogLevel.WARN, "Hop 2 VPN bind notice: ${e.message}") }
                        }
                    }
                }
                PhoenixVpnIpc.MSG_HOP2_ERROR -> {
                    val err = msg.data.getString(PhoenixVpnIpc.BUNDLE_MESSAGE).orEmpty().ifBlank { "Hop 2 error" }
                    isHop2Connected.set(false)
                    if (isGhostStandby.get()) {
                        stopTunnelAndSelf("Ghost Mode killed automatically due to Hop 2 error: $err")
                        return
                    }
                    emitLog(LogLevel.WARN, "[Hop 2] Tunnel notice: $err")
                }
                PhoenixVpnIpc.MSG_HOP2_EXITED -> {
                    isHop2Connected.set(false)
                    if (isGhostStandby.get()) {
                        stopTunnelAndSelf("Ghost Mode killed automatically: Hop 2 exited.")
                    }
                }
                else -> super.handleMessage(msg)
            }
        }
    }

    private val hop2ReplyMessenger = Messenger(hop2ReplyHandler)

    private val hop2ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            hop2ServiceMessenger = Messenger(service)
            val pending = pendingHop2StartPaths
            pendingHop2StartPaths = null
            if (pending != null && isRunning.get() && activeParams.psiphonInPsiphon) {
                sendHop2StartCommand(pending.first, pending.second)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            hop2ServiceMessenger = null
            isHop2Connected.set(false)
            if (isGhostStandby.get() && activeParams.psiphonInPsiphon) {
                stopTunnelAndSelf("Ghost Mode killed automatically: Hop 2 process disconnected.")
            }
        }
    }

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
            hop2EntriesFilePath = intent.getStringExtra(PhoenixVpnIpc.EXTRA_HOP2_ENTRIES_FILE_PATH).orEmpty(),
            hasBootstrapServers = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_HAS_BOOTSTRAP_SERVERS, false),
            perAppMode = PhoenixVpnIpc.readPerAppMode(intent),
            selectedPackages = intent.getStringArrayListExtra(PhoenixVpnIpc.EXTRA_SELECTED_PACKAGES)?.toSet().orEmpty(),
            lanProxyEnabled = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_LAN_PROXY_ENABLED, false),
            socksPort = intent.getIntExtra(PhoenixVpnIpc.EXTRA_SOCKS_PORT, 23080),
            httpPort = intent.getIntExtra(PhoenixVpnIpc.EXTRA_HTTP_PORT, 23081),
            egressRegion = intent.getStringExtra(PhoenixVpnIpc.EXTRA_EGRESS_REGION).orEmpty(),
            upstreamEnabled = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_UPSTREAM_ENABLED, false),
            psiphonInPsiphon = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_PSIPHON_IN_PSIPHON, false),
            muxEnabled = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_MUX_ENABLED, true),
            muxConcurrency = intent.getIntExtra(PhoenixVpnIpc.EXTRA_MUX_CONCURRENCY, 8).coerceIn(2, 32),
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
                isHop1Connected.set(false)
                isHop2Connected.set(false)
                listeningSocksPort.set(0)
                listeningHttpPort.set(0)
                listeningHop2SocksPort.set(0)
                listeningHop2HttpPort.set(0)
                TunnelStateHolder.resetSessionCounters()
                TunnelStateHolder.updateLanIp(NetworkUtils.detectLanIpv4Address())
                TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                broadcastTelemetry()

                val modeTag = if (params.psiphonInPsiphon) "Psiphon-in-Psiphon (2-Hop)" else "Single-Hop"
                emitLog(
                    LogLevel.INFO,
                    "Starting Phoenix ($modeTag) | Region=${params.egressRegion.ifBlank { "AUTO" }} | LAN=${params.lanProxyEnabled} | ${params.frontingSummary}",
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
                stopHop2Bridge()
                closeVpnInterface()
                stopForegroundCompat()
                stopSelf()
            } finally {
                tunnelLifecycleMutex.unlock()
            }
        }
    }

    private fun startHop2Bridge(hop1HttpPort: Int) {
        val params = activeParams
        if (!isRunning.get() || !params.psiphonInPsiphon || hop1HttpPort <= 0) return

        val hop2ConfigJson = PsiphonConfigBuilder.buildHop2ConfigJson(
            context = applicationContext,
            hop1HttpPort = hop1HttpPort,
            localSocksPort = params.socksPort,
            localHttpPort = params.httpPort,
            lanProxyEnabled = params.lanProxyEnabled,
            egressRegion = params.egressRegion,
            muxEnabled = params.muxEnabled,
            muxConcurrency = params.muxConcurrency,
        )
        val hop2ConfigPath = PsiphonConfigBuilder.writeHop2ConfigFile(applicationContext, hop2ConfigJson)
        val hop2EntriesPath = params.hop2EntriesFilePath.ifBlank { params.serverEntriesFilePath }

        val existingMessenger = hop2ServiceMessenger
        if (isHop2Bound && existingMessenger != null) {
            sendHop2StartCommand(hop2ConfigPath, hop2EntriesPath)
            return
        }

        pendingHop2StartPaths = hop2ConfigPath to hop2EntriesPath
        val bindIntent = Intent(this, PhoenixHop2Service::class.java)
        val bound = runCatching {
            bindService(
                bindIntent,
                hop2ServiceConnection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
            )
        }.getOrDefault(false)
        isHop2Bound = bound
        if (!bound) {
            emitLog(LogLevel.ERROR, "Failed to bind isolated Hop 2 service (:vpn_hop2).")
        }
    }

    private fun sendHop2StartCommand(configPath: String, entriesPath: String) {
        val target = hop2ServiceMessenger ?: return
        val msg = Message.obtain(null, PhoenixVpnIpc.MSG_HOP2_START).apply {
            replyTo = hop2ReplyMessenger
            data = Bundle().apply {
                putString(PhoenixVpnIpc.BUNDLE_CONFIG_PATH, configPath)
                putString(PhoenixVpnIpc.BUNDLE_ENTRIES_PATH, entriesPath)
            }
        }
        runCatching { target.send(msg) }
    }

    private fun stopHop2Bridge() {
        pendingHop2StartPaths = null
        isHop2Connected.set(false)
        val target = hop2ServiceMessenger
        if (target != null) {
            runCatching { target.send(Message.obtain(null, PhoenixVpnIpc.MSG_HOP2_STOP)) }
        }
        hop2ServiceMessenger = null
        if (isHop2Bound) {
            isHop2Bound = false
            runCatching { unbindService(hop2ServiceConnection) }
        }
    }

    private fun scheduleGhostDropWatchdog(killReason: String) {
        emitLog(LogLevel.WARN, "Ghost Mode: background server disconnected — checking liveness (2.5s)…")
        ghostDropWatchdogJob?.cancel()
        ghostDropWatchdogJob = serviceScope.launch {
            delay(2_500L)
            val alive = if (activeParams.psiphonInPsiphon) {
                isHop1Connected.get() && isHop2Connected.get()
            } else {
                isConnected.get()
            }
            if (isGhostStandby.get() && !alive) {
                stopTunnelAndSelf(killReason)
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
                emitLog(LogLevel.INFO, "Per-App Routing: ALL_APPS • Self-bypass active ($selfPkg excluded)")
            }
            PerAppMode.BYPASS_SELECTED -> {
                val bypassList = params.selectedPackages + selfPkg
                var applied = 0
                bypassList.forEach { pkg ->
                    if (runCatching { builder.addDisallowedApplication(pkg) }.isSuccess) {
                        applied++
                    }
                }
                emitLog(LogLevel.INFO, "Per-App Routing: BYPASS_SELECTED ($applied apps bypassed • Self-bypass active: $selfPkg)")
            }
            PerAppMode.PROXY_SELECTED -> {
                val allowedList = params.selectedPackages.filter { it != selfPkg }
                if (allowedList.isEmpty()) {
                    runCatching { builder.addDisallowedApplication(selfPkg) }
                    emitLog(LogLevel.WARN, "Per-App Routing: PROXY_SELECTED empty, falling back to ALL_APPS • Self-bypass active ($selfPkg excluded)")
                } else {
                    var applied = 0
                    allowedList.forEach { pkg ->
                        if (runCatching { builder.addAllowedApplication(pkg) }.isSuccess) {
                            applied++
                        }
                    }
                    if (applied == 0) {
                        runCatching { builder.addDisallowedApplication(selfPkg) }
                        emitLog(LogLevel.WARN, "Per-App Routing: no selected packages installed, falling back to ALL_APPS • Self-bypass active ($selfPkg excluded)")
                    } else {
                        emitLog(LogLevel.INFO, "Per-App Routing: PROXY_SELECTED ($applied apps proxied • Self-bypass active: $selfPkg excluded)")
                    }
                }
            }
        }

        val muxTag = if (params.muxEnabled) "MUX=${params.muxConcurrency}x" else "MUX=OFF"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && httpProxyPort > 0) {
            builder.setHttpProxy(ProxyInfo.buildDirectProxy("127.0.0.1", httpProxyPort))
            emitLog(LogLevel.TUNNEL, "VPN active: Full Tun2Socks (:$socksProxyPort, $muxTag) + Direct HTTP Proxy (:$httpProxyPort)")
        } else {
            emitLog(LogLevel.TUNNEL, "VPN active: Full Tun2Socks -> 127.0.0.1:$socksProxyPort ($muxTag)")
        }

        val established = builder.establish()
            ?: throw IOException("VpnService.Builder.establish() returned null (VPN permission not granted)")
        vpnInterface = established

        tun2Socks?.stop()
        tun2Socks = PhoenixTun2Socks(
            vpnInterface = established,
            socksHost = "127.0.0.1",
            socksPort = socksProxyPort,
            muxEnabled = params.muxEnabled,
            muxConcurrency = params.muxConcurrency,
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
                    val socksPort = if (activeParams.psiphonInPsiphon) {
                        listeningHop2SocksPort.get().takeIf { it > 0 } ?: activeParams.socksPort
                    } else {
                        listeningSocksPort.get().takeIf { it > 0 } ?: activeParams.socksPort
                    }
                    val httpPort = if (activeParams.psiphonInPsiphon) {
                        listeningHop2HttpPort.get().takeIf { it > 0 } ?: activeParams.httpPort
                    } else {
                        listeningHttpPort.get().takeIf { it > 0 } ?: activeParams.httpPort
                    }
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
        isRunning.set(false)
        isConnected.set(false)
        isHop1Connected.set(false)
        isGhostStandby.set(false)
        ghostDropWatchdogJob?.cancel()
        ghostDropWatchdogJob = null
        listeningSocksPort.set(0)
        listeningHttpPort.set(0)
        listeningHop2SocksPort.set(0)
        listeningHop2HttpPort.set(0)
        stopHop2Bridge()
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

    // ---- IPC Broadcast Helpers ----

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

    // ---- PsiphonTunnel.HostService Implementation (Hop 1) ----

    override fun getContext(): Context = applicationContext

    override fun getPsiphonConfig(): String {
        val json = readFileText(activeParams.configFilePath).ifBlank {
            PsiphonConfigBuilder.buildConfigJson(applicationContext, com.example.model.PhoenixSettings())
        }
        emitLog(
            LogLevel.INFO,
            "Loaded Psiphon config (Mode=${if (activeParams.psiphonInPsiphon) "2-Hop" else "Direct"}, SOCKS=${activeParams.socksPort}, HTTP=${activeParams.httpPort})",
        )
        return json
    }

    override fun bindToDevice(fileDescriptor: Long) {
        val protectedOk = protect(fileDescriptor.toInt())
        if (vpnInterface != null && !protectedOk) {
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
        if (activeParams.psiphonInPsiphon) {
            emitLog(LogLevel.INFO, "[Hop 1] Internal SOCKS5 bridge listening on 127.0.0.1:$port")
            return
        }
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
        if (activeParams.psiphonInPsiphon) {
            emitLog(LogLevel.INFO, "[Hop 1] Internal HTTP bridge listening on 127.0.0.1:$port")
            if (isHop1Connected.get() && isRunning.get() && !isHop2Connected.get()) {
                serviceScope.launch { startHop2Bridge(port) }
            }
            return
        }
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
        isHop1Connected.set(false)
        if (!activeParams.psiphonInPsiphon) {
            isConnected.set(false)
        }
        if (isGhostStandby.get()) {
            scheduleGhostDropWatchdog("Ghost Mode killed automatically: background server disconnected.")
            return
        }
        TunnelStateHolder.updateHop2Connecting(false)
        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
        broadcastTelemetry()
        emitLog(LogLevel.TUNNEL, if (activeParams.psiphonInPsiphon) "[Hop 1] Connecting first Psiphon tunnel…" else "Connecting to Psiphon network…")
        updateNotification(isConnected = false, isGhost = false)
    }

    override fun onConnected() {
        isHop1Connected.set(true)
        if (activeParams.psiphonInPsiphon) {
            if (isGhostStandby.get()) {
                if (isHop2Connected.get()) {
                    ghostDropWatchdogJob?.cancel()
                    ghostDropWatchdogJob = null
                }
                return
            }
            val (_, fallbackHop1Http) = PsiphonConfigBuilder.resolveHop1InternalPorts(
                activeParams.socksPort,
                activeParams.httpPort,
            )
            val hop1HttpPort = listeningHttpPort.get().takeIf { it > 0 } ?: fallbackHop1Http
            TunnelStateHolder.updateHop2Connecting(true)
            TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
            broadcastTelemetry()
            emitLog(LogLevel.TUNNEL, "[Hop 1] First Psiphon connected! Chaining Hop 2 over 127.0.0.1:$hop1HttpPort…")
            serviceScope.launch { startHop2Bridge(hop1HttpPort) }
            return
        }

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
        if (activeParams.psiphonInPsiphon) {
            TunnelStateHolder.updateRegions(hop1Region = region)
            broadcastTelemetry()
            emitLog(LogLevel.TUNNEL, "[Hop 1] Entry region connected: $region")
            return
        }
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
        if (!activeParams.psiphonInPsiphon) {
            TunnelStateHolder.updateBytesTransferred(sent, received)
            broadcastTelemetry()
        }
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
            isHop1Connected.set(false)
            isGhostStandby.set(false)
            ghostDropWatchdogJob?.cancel()
            ghostDropWatchdogJob = null
            stopHop2Bridge()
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
        val regionSuffix = when {
            telemetry.hop1Region.isNotBlank() && telemetry.connectedRegion.isNotBlank() ->
                " • ${telemetry.hop1Region}→${telemetry.connectedRegion}"
            telemetry.connectedRegion.isNotBlank() -> " • ${telemetry.connectedRegion}"
            else -> ""
        }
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
            if (activeParams.psiphonInPsiphon) {
                append("2-Hop")
            }
            if (telemetry.activeSocksPort > 0) {
                if (isNotEmpty()) append(" • ")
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
