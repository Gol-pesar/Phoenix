package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import ca.psiphon.PsiphonTunnel
import com.example.MainActivity
import com.example.R
import com.example.data.NetworkUtils
import com.example.model.DpiEvasionMode
import com.example.model.EgressRegions
import com.example.model.LogLevel
import com.example.model.Nat64Preset
import com.example.model.PerAppMode
import com.example.model.TunnelStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class PhoenixVpnService : VpnService(), PsiphonTunnel.HostService {

    companion object {
        const val ACTION_START = "com.example.vpn.ACTION_START"
        const val ACTION_START_DIRECT_RACE = "com.example.vpn.ACTION_START_DIRECT_RACE"
        const val ACTION_STOP = "com.example.vpn.ACTION_STOP"
        const val ACTION_PAUSE_VPN = "com.example.vpn.ACTION_PAUSE_VPN"
        const val ACTION_RESUME_VPN = "com.example.vpn.ACTION_RESUME_VPN"
        const val ACTION_KILL_SERVER = "com.example.vpn.ACTION_KILL_SERVER"
        const val ACTION_RECONNECT = "com.example.vpn.ACTION_RECONNECT"
        const val ACTION_REQUEST_STATE = "com.example.vpn.ACTION_REQUEST_STATE"
        const val ACTION_SWITCH_CF_COUNTRY = "com.example.vpn.ACTION_SWITCH_CF_COUNTRY"
        const val ACTION_SWITCH_HOP2_REGION = "com.example.vpn.ACTION_SWITCH_HOP2_REGION"
        const val ACTION_UPDATE_NOTIFICATION_ICON = "com.example.vpn.ACTION_UPDATE_NOTIFICATION_ICON"

        private const val NOTIFICATION_CHANNEL_ID = "phoenix_vpn_channel"
        private const val NOTIFICATION_ID = 4201
    }

    private enum class ActiveEngineWinner {
        NONE,
        AUTO_PRIMARY,
        DIRECT_RACER,
    }

    private data class ActiveRunParams(
        val configFilePath: String = "",
        val serverEntriesFilePath: String = "",
        val hop2ConfigFilePath: String = "",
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
        val psiphonCloudflare: Boolean = false,
        val cfWorkerUrl: String = CloudflareWorkerBridge.DEFAULT_WORKER_URL,
        val cfWorkerSecret: String = "",
        val cfCleanIp: String = "",
        val cfProxyIpDomain: String = CloudflareWorkerBridge.DEFAULT_PROXYIP_DOMAIN,
        val cfSelectedCountry: String = "",
        val cfSelectedProxyIp: String = "",
        val cfNat64Preset: Nat64Preset = Nat64Preset.DISABLED,
        val muxEnabled: Boolean = true,
        val muxConcurrency: Int = 8,
        val dpiEvasionMode: DpiEvasionMode = DpiEvasionMode.FRAGMENT,
        val dpiFragmentSize: Int = 12,
        val dpiJitterMs: Int = 2,
        val dpiMultiRace: Boolean = false,
        val notificationFlagIconEnabled: Boolean = true,
        val frontingSummary: String = "Fronting=OFF",
        val attemptId: Long = 0L,
        val racerConfigFilePath: String = "",
        val racerEntriesFilePath: String = "",
        val raceSessionId: Long = 0L,
        val keepDirectRacerAlive: Boolean = false,
    ) {
        val isTwoHop: Boolean get() = psiphonCloudflare || psiphonInPsiphon
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tunnelLifecycleMutex = kotlinx.coroutines.sync.Mutex()

    private var psiphonTunnel: PsiphonTunnel? = null
    private var vpnInterface: ParcelFileDescriptor? = null
    private var tun2Socks: PhoenixTun2Socks? = null
    private var dpiEvasionProxy: PhoenixDpiEvasionProxy? = null
    private var ghostDropWatchdogJob: Job? = null

    @Volatile
    private var activeParams: ActiveRunParams = ActiveRunParams()

    @Volatile
    private var activeDpiProxyPort: Int = 0

    @Volatile
    private var activeRaceSessionId: Long = 0L

    @Volatile
    private var lastRacerRegion: String = ""

    private val activeWinner = AtomicReference(ActiveEngineWinner.NONE)
    private val isRunning = AtomicBoolean(false)
    private val isRestarting = AtomicBoolean(false)
    private val isConnected = AtomicBoolean(false)
    private val isHop1Connected = AtomicBoolean(false)
    private val isHop2Connected = AtomicBoolean(false)
    private val isHop2Started = AtomicBoolean(false)
    private val isRacerStarted = AtomicBoolean(false)
    private val isRacerBound = AtomicBoolean(false)
    private val isGhostStandby = AtomicBoolean(false)

    private val listeningSocksPort = AtomicInteger(0)
    private val listeningHttpPort = AtomicInteger(0)
    private val listeningRacerSocksPort = AtomicInteger(0)
    private val listeningRacerHttpPort = AtomicInteger(0)
    private val listeningHop2SocksPort = AtomicInteger(0)
    private val listeningHop2HttpPort = AtomicInteger(0)
    private val activeBoundSocksPort = AtomicInteger(0)

    private val racerServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
        override fun onServiceDisconnected(name: ComponentName?) {
            isRacerBound.set(false)
        }
    }

    // ---- In-Process Cloudflare Worker WebSocket Bridge for Psiphon + CloudFlare ----

    @Volatile
    private var cfBridge: CloudflareWorkerBridge? = null
    private var cfBridgeJob: Job? = null

    // ---- IPC Receiver for Isolated Direct / Non-Auto Racer (`:vpn_racer`) ----

    private val racerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != PhoenixVpnIpc.ACTION_RACER_EVENT) return
            val rsid = intent.getLongExtra(PhoenixVpnIpc.EXTRA_RACE_SESSION_ID, 0L)
            if (rsid == 0L || rsid != activeRaceSessionId || !isRunning.get()) return
            if (activeWinner.get() == ActiveEngineWinner.AUTO_PRIMARY) return

            when (intent.getStringExtra(PhoenixVpnIpc.EXTRA_RACER_EVENT_TYPE)) {
                PhoenixRacerService.EVENT_LOG -> {
                    val lvl = PhoenixVpnIpc.readLogLevel(intent)
                    val msg = intent.getStringExtra(PhoenixVpnIpc.EXTRA_LOG_MESSAGE).orEmpty()
                    if (msg.isNotBlank()) emitLog(lvl, msg)
                }
                PhoenixRacerService.EVENT_HANDSHAKE -> {
                    val step = intent.getIntExtra(PhoenixVpnIpc.EXTRA_HANDSHAKE_PROGRESS, 0)
                    if (step > 0) {
                        TunnelStateHolder.updateHandshakeProgress(step)
                        broadcastTelemetry()
                    }
                }
                PhoenixRacerService.EVENT_AVAILABLE_REGIONS -> {
                    val regions = intent.getStringArrayListExtra(PhoenixVpnIpc.EXTRA_AVAILABLE_REGIONS).orEmpty()
                    if (regions.isNotEmpty()) {
                        TunnelStateHolder.updateRegions(availableRegions = regions)
                        broadcastTelemetry()
                    }
                }
                PhoenixRacerService.EVENT_PORTS -> {
                    val sPort = intent.getIntExtra(PhoenixVpnIpc.EXTRA_ACTIVE_SOCKS_PORT, 0)
                    val hPort = intent.getIntExtra(PhoenixVpnIpc.EXTRA_ACTIVE_HTTP_PORT, 0)
                    if (sPort > 0) listeningRacerSocksPort.set(sPort)
                    if (hPort > 0) listeningRacerHttpPort.set(hPort)
                    if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER && !activeParams.isTwoHop) {
                        if (sPort > 0 || hPort > 0) {
                            TunnelStateHolder.updatePorts(
                                socksPort = sPort.takeIf { it > 0 },
                                httpPort = hPort.takeIf { it > 0 },
                            )
                            broadcastTelemetry()
                        }
                        if (isConnected.get() && !isGhostStandby.get() && sPort > 0) {
                            val httpPort = listeningRacerHttpPort.get().takeIf { it > 0 } ?: (sPort + 1)
                            serviceScope.launch {
                                runCatching { ensureVpnInterfaceActive(activeParams, sPort, httpPort) }
                                    .onFailure { e -> emitLog(LogLevel.WARN, "[Direct Racer] VPN bind notice: ${e.message}") }
                            }
                        }
                    }
                }
                PhoenixRacerService.EVENT_REGION -> {
                    val region = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CONNECTED_REGION).orEmpty().trim().uppercase()
                    if (region.isNotBlank()) {
                        lastRacerRegion = region
                        if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) {
                            if (activeParams.isTwoHop) {
                                TunnelStateHolder.updateRegions(hop1Region = region)
                                broadcastTelemetry()
                                emitLog(LogLevel.TUNNEL, "[Direct Racer • Hop 1] Entry region: $region")
                            } else {
                                TunnelStateHolder.updateRegions(connectedRegion = region)
                                broadcastTelemetry()
                                emitLog(LogLevel.TUNNEL, "[Direct Racer] Connected exit region: $region")
                                val ghost = isGhostStandby.get()
                                updateNotification(isConnected = !ghost && isConnected.get(), isGhost = ghost)
                            }
                        }
                    }
                }
                PhoenixRacerService.EVENT_CLIENT_REGION -> {
                    val cr = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CLIENT_REGION).orEmpty()
                    if (cr.isNotBlank()) {
                        TunnelStateHolder.updateRegions(clientRegion = cr)
                        broadcastTelemetry()
                    }
                }
                PhoenixRacerService.EVENT_CLIENT_ADDRESS -> {
                    val ca = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CLIENT_ADDRESS).orEmpty()
                    if (ca.isNotBlank()) {
                        TunnelStateHolder.updateRegions(clientAddress = ca)
                        broadcastTelemetry()
                    }
                }
                PhoenixRacerService.EVENT_BYTES -> {
                    if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER && !activeParams.isTwoHop) {
                        val sent = intent.getLongExtra(PhoenixVpnIpc.EXTRA_BYTES_SENT, 0L)
                        val recv = intent.getLongExtra(PhoenixVpnIpc.EXTRA_BYTES_RECEIVED, 0L)
                        TunnelStateHolder.updateBytesTransferred(sent, recv)
                        broadcastTelemetry()
                    }
                }
                PhoenixRacerService.EVENT_CONNECTING -> {
                    if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) {
                        isHop1Connected.set(false)
                        if (!activeParams.isTwoHop) isConnected.set(false)
                        if (isGhostStandby.get()) {
                            scheduleGhostDropWatchdog("Ghost Mode killed automatically: Direct Racer disconnected.")
                            return
                        }
                        TunnelStateHolder.updateHop2Connecting(false)
                        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                        broadcastTelemetry()
                        updateNotification(isConnected = false, isGhost = false)
                    }
                }
                PhoenixRacerService.EVENT_CONNECTED -> {
                    val wonNow = activeWinner.compareAndSet(ActiveEngineWinner.NONE, ActiveEngineWinner.DIRECT_RACER)
                    val isDirectWinner = activeWinner.get() == ActiveEngineWinner.DIRECT_RACER
                    if (!wonNow && !isDirectWinner) {
                        stopDirectRacerService()
                        return
                    }
                    val (fallbackRacerSocks, fallbackRacerHttp) = PsiphonConfigBuilder.resolveRacerPorts(
                        activeParams.socksPort,
                        activeParams.httpPort,
                    )
                    val sPort = intent.getIntExtra(PhoenixVpnIpc.EXTRA_ACTIVE_SOCKS_PORT, 0)
                        .takeIf { it > 0 } ?: listeningRacerSocksPort.get().takeIf { it > 0 } ?: fallbackRacerSocks
                    val hPort = intent.getIntExtra(PhoenixVpnIpc.EXTRA_ACTIVE_HTTP_PORT, 0)
                        .takeIf { it > 0 } ?: listeningRacerHttpPort.get().takeIf { it > 0 } ?: fallbackRacerHttp
                    listeningRacerSocksPort.set(sPort)
                    listeningRacerHttpPort.set(hPort)

                    if (wonNow) {
                        emitLog(
                            LogLevel.TUNNEL,
                            "Race Winner: Non-Auto / Direct engine connected FIRST (SOCKS :$sPort) — stopping Auto Mode engine.",
                        )
                        serviceScope.launch {
                            tunnelLifecycleMutex.lock()
                            try {
                                stopPrimaryPsiphonOnly()
                            } finally {
                                tunnelLifecycleMutex.unlock()
                            }
                        }
                    }

                    isHop1Connected.set(true)
                    if (lastRacerRegion.isNotBlank()) {
                        if (activeParams.isTwoHop) {
                            TunnelStateHolder.updateRegions(hop1Region = lastRacerRegion)
                        } else {
                            TunnelStateHolder.updateRegions(connectedRegion = lastRacerRegion)
                        }
                    }

                    if (activeParams.psiphonCloudflare) {
                        if (isGhostStandby.get()) {
                            if (isHop2Connected.get() && cfBridge?.isRunning() == true) {
                                ghostDropWatchdogJob?.cancel()
                                ghostDropWatchdogJob = null
                            }
                            return
                        }
                        if (isHop2Connected.get() && cfBridge?.isRunning() == true) {
                            isConnected.set(true)
                            TunnelStateHolder.updateHop2Connecting(false)
                            TunnelStateHolder.updateStatus(TunnelStatus.CONNECTED)
                            broadcastTelemetry()
                            updateNotification(isConnected = true, isGhost = false)
                            return
                        }
                        TunnelStateHolder.updateHop2Connecting(true)
                        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                        broadcastTelemetry()
                        emitLog(LogLevel.TUNNEL, "[Direct Racer • Hop 1] Connected! Starting CloudFlare Worker bridge over 127.0.0.1:$sPort…")
                        startCloudflareBridge(sPort)
                        return
                    }

                    if (activeParams.psiphonInPsiphon) {
                        if (isGhostStandby.get()) {
                            if (isHop2Connected.get()) {
                                ghostDropWatchdogJob?.cancel()
                                ghostDropWatchdogJob = null
                            }
                            return
                        }
                        if (isHop2Connected.get()) {
                            isConnected.set(true)
                            TunnelStateHolder.updateHop2Connecting(false)
                            TunnelStateHolder.updateStatus(TunnelStatus.CONNECTED)
                            broadcastTelemetry()
                            updateNotification(isConnected = true, isGhost = false)
                            return
                        }
                        TunnelStateHolder.updateHop2Connecting(true)
                        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                        broadcastTelemetry()
                        emitLog(
                            LogLevel.TUNNEL,
                            "[Direct Racer • Hop 1] Connected! Launching Hop 2 Psiphon (:vpn_hop2) via 127.0.0.1:$hPort…",
                        )
                        startHop2PsiphonService(hPort)
                        return
                    }

                    isConnected.set(true)
                    ghostDropWatchdogJob?.cancel()
                    ghostDropWatchdogJob = null
                    TunnelStateHolder.updatePorts(socksPort = sPort, httpPort = hPort)
                    if (isGhostStandby.get()) {
                        TunnelStateHolder.updateStatus(TunnelStatus.GHOST_STANDBY)
                        broadcastTelemetry()
                        updateNotification(isConnected = false, isGhost = true)
                        return
                    }
                    TunnelStateHolder.updateStatus(TunnelStatus.CONNECTED)
                    broadcastTelemetry()
                    updateNotification(isConnected = true, isGhost = false)
                    serviceScope.launch {
                        runCatching { ensureVpnInterfaceActive(activeParams, sPort, hPort) }
                            .onFailure { e -> emitLog(LogLevel.WARN, "[Direct Racer] VPN bind notice: ${e.message}") }
                    }
                }
                PhoenixRacerService.EVENT_ERROR -> {
                    val err = intent.getStringExtra(PhoenixVpnIpc.EXTRA_LAST_ERROR).orEmpty()
                    emitLog(LogLevel.WARN, "[Direct Racer] Notice: $err")
                    if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) {
                        if (isGhostStandby.get()) {
                            stopTunnelAndSelf("Ghost Mode killed automatically due to Direct Racer error: $err")
                        } else {
                            TunnelStateHolder.updateStatus(TunnelStatus.ERROR, err)
                            broadcastTelemetry()
                        }
                    }
                }
                PhoenixRacerService.EVENT_EXITING -> {
                    isRacerStarted.set(false)
                    if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) {
                        if (isGhostStandby.get()) {
                            scheduleGhostDropWatchdog("Ghost Mode killed automatically: Direct Racer exited.")
                        } else if (isRunning.get() && !isRestarting.get()) {
                            stopTunnelAndSelf("Direct Racer Psiphon core exited.")
                        }
                    }
                }
            }
        }
    }

    // ---- IPC Receiver for Isolated Hop 2 Psiphon Service (`:vpn_hop2`) ----

    private val hop2Receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != PhoenixVpnIpc.ACTION_HOP2_EVENT) return
            val aid = intent.getLongExtra(PhoenixVpnIpc.EXTRA_ATTEMPT_ID, 0L)
            if (aid != activeParams.attemptId || !activeParams.psiphonInPsiphon || !isRunning.get()) return
            when (intent.getStringExtra(PhoenixVpnIpc.EXTRA_HOP2_EVENT_TYPE)) {
                PhoenixHop2Service.EVENT_LOG -> {
                    val lvl = PhoenixVpnIpc.readLogLevel(intent)
                    val msg = intent.getStringExtra(PhoenixVpnIpc.EXTRA_LOG_MESSAGE).orEmpty()
                    if (msg.isNotBlank()) emitLog(lvl, msg)
                }
                PhoenixHop2Service.EVENT_PORTS -> {
                    val sPort = intent.getIntExtra(PhoenixVpnIpc.EXTRA_ACTIVE_SOCKS_PORT, 0)
                    val hPort = intent.getIntExtra(PhoenixVpnIpc.EXTRA_ACTIVE_HTTP_PORT, 0)
                    if (sPort > 0) listeningHop2SocksPort.set(sPort)
                    if (hPort > 0) listeningHop2HttpPort.set(hPort)
                    if (sPort > 0 || hPort > 0) {
                        TunnelStateHolder.updatePorts(
                            socksPort = sPort.takeIf { it > 0 },
                            httpPort = hPort.takeIf { it > 0 },
                        )
                        broadcastTelemetry()
                    }
                }
                PhoenixHop2Service.EVENT_CONNECTING -> {
                    if (!isGhostStandby.get()) {
                        TunnelStateHolder.updateHop2Connecting(true)
                        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                        broadcastTelemetry()
                    }
                }
                PhoenixHop2Service.EVENT_CONNECTED -> {
                    val sPort = intent.getIntExtra(PhoenixVpnIpc.EXTRA_ACTIVE_SOCKS_PORT, 0)
                        .takeIf { it > 0 } ?: listeningHop2SocksPort.get().takeIf { it > 0 } ?: activeParams.socksPort
                    val hPort = intent.getIntExtra(PhoenixVpnIpc.EXTRA_ACTIVE_HTTP_PORT, 0)
                        .takeIf { it > 0 } ?: listeningHop2HttpPort.get().takeIf { it > 0 } ?: activeParams.httpPort
                    listeningHop2SocksPort.set(sPort)
                    listeningHop2HttpPort.set(hPort)
                    isHop2Connected.set(true)
                    isConnected.set(true)
                    ghostDropWatchdogJob?.cancel()
                    ghostDropWatchdogJob = null
                    TunnelStateHolder.updateHop2Connecting(false)
                    TunnelStateHolder.updatePorts(socksPort = sPort, httpPort = hPort)

                    if (isGhostStandby.get()) {
                        TunnelStateHolder.updateStatus(TunnelStatus.GHOST_STANDBY)
                        broadcastTelemetry()
                        updateNotification(isConnected = false, isGhost = true)
                        return
                    }
                    TunnelStateHolder.updateStatus(TunnelStatus.CONNECTED)
                    broadcastTelemetry()
                    updateNotification(isConnected = true, isGhost = false)
                    serviceScope.launch {
                        runCatching { ensureVpnInterfaceActive(activeParams, sPort, hPort) }
                            .onFailure { e -> emitLog(LogLevel.WARN, "[Hop 2] VPN bind notice: ${e.message}") }
                    }
                }
                PhoenixHop2Service.EVENT_REGION -> {
                    val region = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CONNECTED_REGION).orEmpty()
                    if (region.isNotBlank()) {
                        TunnelStateHolder.updateRegions(connectedRegion = region)
                        broadcastTelemetry()
                        val ghost = isGhostStandby.get()
                        updateNotification(isConnected = !ghost && isConnected.get(), isGhost = ghost)
                    }
                }
                PhoenixHop2Service.EVENT_BYTES -> {
                    val sent = intent.getLongExtra(PhoenixVpnIpc.EXTRA_BYTES_SENT, 0L)
                    val recv = intent.getLongExtra(PhoenixVpnIpc.EXTRA_BYTES_RECEIVED, 0L)
                    TunnelStateHolder.updateBytesTransferred(sent, recv)
                    broadcastTelemetry()
                }
                PhoenixHop2Service.EVENT_ERROR -> {
                    val err = intent.getStringExtra(PhoenixVpnIpc.EXTRA_LAST_ERROR).orEmpty()
                    isHop2Connected.set(false)
                    TunnelStateHolder.updateHop2Connecting(false)
                    emitLog(LogLevel.ERROR, "[Hop 2] Failed: $err")
                    if (isGhostStandby.get()) {
                        stopTunnelAndSelf("Ghost Mode killed automatically due to Hop 2 error: $err")
                    } else {
                        TunnelStateHolder.updateStatus(TunnelStatus.ERROR, err)
                        broadcastTelemetry()
                    }
                }
                PhoenixHop2Service.EVENT_EXITING -> {
                    isHop2Connected.set(false)
                    isHop2Started.set(false)
                    if (isGhostStandby.get()) {
                        scheduleGhostDropWatchdog("Ghost Mode killed automatically: Hop 2 exited.")
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        ContextCompat.registerReceiver(
            this,
            hop2Receiver,
            IntentFilter(PhoenixVpnIpc.ACTION_HOP2_EVENT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this,
            racerReceiver,
            IntentFilter(PhoenixVpnIpc.ACTION_RACER_EVENT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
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
            ACTION_SWITCH_CF_COUNTRY -> {
                val targetCountry = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CF_SELECTED_COUNTRY).orEmpty()
                val targetSingleIp = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CF_SELECTED_PROXY_IP).orEmpty()
                activeParams = activeParams.copy(
                    cfSelectedCountry = targetCountry,
                    cfSelectedProxyIp = targetSingleIp,
                )
                val bridge = cfBridge
                if (bridge != null && bridge.isRunning()) {
                    serviceScope.launch {
                        val (_, regionCode) = bridge.switchSelectedCountry(targetCountry, targetSingleIp)
                        if (regionCode.isNotBlank()) {
                            TunnelStateHolder.updateRegions(connectedRegion = regionCode)
                            broadcastTelemetry()
                        }
                    }
                }
                return if (isRunning.get()) START_STICKY else START_NOT_STICKY
            }
            ACTION_SWITCH_HOP2_REGION -> {
                val targetRegion = intent.getStringExtra(PhoenixVpnIpc.EXTRA_EGRESS_REGION).orEmpty().trim().uppercase()
                val hop2Cfg = intent.getStringExtra(PhoenixVpnIpc.EXTRA_HOP2_CONFIG_FILE_PATH).orEmpty()
                val hop2Entries = intent.getStringExtra(PhoenixVpnIpc.EXTRA_HOP2_ENTRIES_FILE_PATH).orEmpty()
                if (isRunning.get() && activeParams.psiphonInPsiphon && isHop1Connected.get()) {
                    activeParams = activeParams.copy(
                        egressRegion = targetRegion,
                        hop2ConfigFilePath = hop2Cfg.ifBlank { activeParams.hop2ConfigFilePath },
                        hop2EntriesFilePath = hop2Entries.ifBlank { activeParams.hop2EntriesFilePath },
                    )
                    val hop1Http = if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) {
                        val (_, fallbackRacerHttp) = PsiphonConfigBuilder.resolveRacerPorts(
                            activeParams.socksPort,
                            activeParams.httpPort,
                        )
                        listeningRacerHttpPort.get().takeIf { it > 0 } ?: fallbackRacerHttp
                    } else {
                        val (_, fallbackHop1Http) = PsiphonConfigBuilder.resolveHop1InternalPorts(
                            activeParams.socksPort,
                            activeParams.httpPort,
                        )
                        listeningHttpPort.get().takeIf { it > 0 } ?: fallbackHop1Http
                    }
                    isHop2Connected.set(false)
                    isHop2Started.set(false)
                    TunnelStateHolder.updateHop2Connecting(true)
                    if (!isGhostStandby.get()) {
                        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                    }
                    broadcastTelemetry()
                    emitLog(
                        LogLevel.TUNNEL,
                        "[Hop 2] Switching locked country to ${targetRegion.ifBlank { "AUTO" }} over live Hop 1 (127.0.0.1:$hop1Http)…",
                    )
                    startHop2PsiphonService(hop1Http, forceRestart = true)
                }
                return if (isRunning.get()) START_STICKY else START_NOT_STICKY
            }
            ACTION_UPDATE_NOTIFICATION_ICON -> {
                val enabled = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_NOTIFICATION_FLAG_ICON, true)
                activeParams = activeParams.copy(notificationFlagIconEnabled = enabled)
                if (isRunning.get()) {
                    val ghost = isGhostStandby.get()
                    updateNotification(isConnected = isConnected.get() && !ghost, isGhost = ghost)
                }
                return if (isRunning.get()) START_STICKY else START_NOT_STICKY
            }
            ACTION_RECONNECT -> {
                serviceScope.launch {
                    if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) {
                        emitLog(LogLevel.INFO, "Reconnecting Direct Racer Psiphon tunnel…")
                        runCatching {
                            startService(
                                Intent(this@PhoenixVpnService, PhoenixRacerService::class.java).apply {
                                    action = PhoenixRacerService.ACTION_RECONNECT_RACER
                                },
                            )
                        }
                    } else {
                        emitLog(LogLevel.INFO, "Reconnecting Psiphon tunnel…")
                        try {
                            psiphonTunnel?.reconnectPsiphon()
                        } catch (e: Exception) {
                            emitLog(LogLevel.ERROR, "Reconnect failed: ${e.message}")
                        }
                    }
                }
                return START_STICKY
            }
            ACTION_START_DIRECT_RACE -> {
                val params = extractRunParams(intent)
                promoteToForeground(isConnected = false, isGhost = false)
                startDirectRaceOnlyAsync(params)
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
        val rawDpi = intent.getStringExtra(PhoenixVpnIpc.EXTRA_DPI_EVASION_MODE)
        val dpiMode = DpiEvasionMode.entries.firstOrNull {
            it.key.equals(rawDpi, ignoreCase = true) || it.name.equals(rawDpi, ignoreCase = true)
        } ?: DpiEvasionMode.FRAGMENT
        val rawNat64 = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CF_NAT64_PRESET)
        val nat64 = Nat64Preset.entries.firstOrNull {
            it.key.equals(rawNat64, ignoreCase = true) || it.name.equals(rawNat64, ignoreCase = true)
        } ?: Nat64Preset.DISABLED
        return ActiveRunParams(
            configFilePath = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CONFIG_FILE_PATH).orEmpty(),
            serverEntriesFilePath = intent.getStringExtra(PhoenixVpnIpc.EXTRA_SERVER_ENTRIES_FILE_PATH).orEmpty(),
            hop2ConfigFilePath = intent.getStringExtra(PhoenixVpnIpc.EXTRA_HOP2_CONFIG_FILE_PATH).orEmpty(),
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
            psiphonCloudflare = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_PSIPHON_CLOUDFLARE, false),
            cfWorkerUrl = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CF_WORKER_URL).orEmpty().trim(),
            cfWorkerSecret = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CF_WORKER_SECRET).orEmpty().trim(),
            cfCleanIp = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CF_CLEAN_IP).orEmpty(),
            cfProxyIpDomain = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CF_PROXYIP_DOMAIN)
                ?.takeIf { it.isNotBlank() } ?: CloudflareWorkerBridge.DEFAULT_PROXYIP_DOMAIN,
            cfSelectedCountry = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CF_SELECTED_COUNTRY).orEmpty(),
            cfSelectedProxyIp = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CF_SELECTED_PROXY_IP).orEmpty(),
            cfNat64Preset = nat64,
            muxEnabled = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_MUX_ENABLED, true),
            muxConcurrency = intent.getIntExtra(PhoenixVpnIpc.EXTRA_MUX_CONCURRENCY, 8).coerceIn(2, 32),
            dpiEvasionMode = dpiMode,
            dpiFragmentSize = intent.getIntExtra(PhoenixVpnIpc.EXTRA_DPI_FRAGMENT_SIZE, 12).coerceIn(1, 64),
            dpiJitterMs = intent.getIntExtra(PhoenixVpnIpc.EXTRA_DPI_JITTER_MS, 2).coerceIn(0, 15),
            dpiMultiRace = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_DPI_MULTI_RACE, false),
            notificationFlagIconEnabled = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_NOTIFICATION_FLAG_ICON, true),
            frontingSummary = intent.getStringExtra(PhoenixVpnIpc.EXTRA_FRONTING_SUMMARY) ?: "Fronting=OFF",
            attemptId = PhoenixVpnIpc.readAttemptId(intent),
            racerConfigFilePath = intent.getStringExtra(PhoenixVpnIpc.EXTRA_RACER_CONFIG_FILE_PATH).orEmpty(),
            racerEntriesFilePath = intent.getStringExtra(PhoenixVpnIpc.EXTRA_RACER_ENTRIES_FILE_PATH).orEmpty(),
            raceSessionId = intent.getLongExtra(PhoenixVpnIpc.EXTRA_RACE_SESSION_ID, 0L),
            keepDirectRacerAlive = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_KEEP_DIRECT_RACER_ALIVE, false),
        )
    }

    private fun readFileText(path: String): String {
        if (path.isBlank()) return ""
        return runCatching {
            val f = File(path)
            if (f.exists() && f.isFile) f.readText(Charsets.UTF_8) else ""
        }.getOrDefault("")
    }

    /**
     * Launches ONLY the isolated Non-Auto / Direct Racer (`:vpn_racer`) at t = 0ms so it races
     * immediately while Auto Mode is preparing/scanning Engine 2 in parallel!
     */
    private fun startDirectRaceOnlyAsync(params: ActiveRunParams) {
        serviceScope.launch {
            tunnelLifecycleMutex.lock()
            try {
                if (isRunning.get() || psiphonTunnel != null || isRacerStarted.get()) {
                    isRestarting.set(true)
                    stopTunnelCoreOnly()
                }
                isRunning.set(true)
                isRestarting.set(false)
                isGhostStandby.set(false)
                ghostDropWatchdogJob?.cancel()
                ghostDropWatchdogJob = null
                activeParams = params
                activeRaceSessionId = params.raceSessionId
                activeWinner.set(ActiveEngineWinner.NONE)
                lastRacerRegion = ""
                isConnected.set(false)
                isHop1Connected.set(false)
                isHop2Connected.set(false)
                isHop2Started.set(false)
                listeningSocksPort.set(0)
                listeningHttpPort.set(0)
                listeningRacerSocksPort.set(0)
                listeningRacerHttpPort.set(0)
                listeningHop2SocksPort.set(0)
                listeningHop2HttpPort.set(0)
                TunnelStateHolder.resetSessionCounters()
                TunnelStateHolder.updateLanIp(NetworkUtils.detectLanIpv4Address())
                TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                broadcastTelemetry()

                if (params.hasBootstrapServers && params.racerConfigFilePath.isNotBlank()) {
                    startDirectRacerService(params)
                }
            } finally {
                tunnelLifecycleMutex.unlock()
            }
        }
    }

    private fun startTunnelAsync(params: ActiveRunParams) {
        serviceScope.launch {
            tunnelLifecycleMutex.lock()
            try {
                // If the parallel Direct Racer ALREADY won this exact Auto Mode session, do NOT disturb it!
                if (params.keepDirectRacerAlive &&
                    params.raceSessionId != 0L &&
                    params.raceSessionId == activeRaceSessionId &&
                    activeWinner.get() == ActiveEngineWinner.DIRECT_RACER &&
                    (isConnected.get() || isHop1Connected.get())
                ) {
                    activeParams = activeParams.copy(attemptId = params.attemptId)
                    broadcastTelemetry()
                    emitLog(LogLevel.INFO, "Direct Racer already connected on this session; skipping Auto engine launch.")
                    return@launch
                }

                val preserveLiveRacer = params.keepDirectRacerAlive &&
                    params.raceSessionId != 0L &&
                    params.raceSessionId == activeRaceSessionId &&
                    isRacerStarted.get() &&
                    activeWinner.get() == ActiveEngineWinner.NONE

                val wasRunning = isRunning.get() || psiphonTunnel != null
                if (preserveLiveRacer) {
                    isRestarting.set(true)
                    stopPrimaryPsiphonOnly()
                } else if (wasRunning) {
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
                if (!preserveLiveRacer) {
                    activeRaceSessionId = params.raceSessionId
                    activeWinner.set(ActiveEngineWinner.NONE)
                    lastRacerRegion = ""
                    isHop2Connected.set(false)
                    isHop2Started.set(false)
                    listeningRacerSocksPort.set(0)
                    listeningRacerHttpPort.set(0)
                    listeningHop2SocksPort.set(0)
                    listeningHop2HttpPort.set(0)
                    TunnelStateHolder.resetSessionCounters()
                }
                isConnected.set(false)
                isHop1Connected.set(false)
                listeningSocksPort.set(0)
                listeningHttpPort.set(0)
                TunnelStateHolder.updateLanIp(NetworkUtils.detectLanIpv4Address())
                TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                broadcastTelemetry()

                val modeTag = when {
                    params.psiphonCloudflare -> "Psiphon + CloudFlare"
                    params.psiphonInPsiphon -> "Psiphon in Psiphon (Country Lock)"
                    else -> "Single-Hop"
                }
                val regionSummary = when {
                    params.psiphonInPsiphon -> "Hop1=AUTO -> Hop2=${params.egressRegion.ifBlank { "AUTO" }}"
                    params.psiphonCloudflare -> "Hop1=AUTO -> CloudFlare"
                    else -> "Region=${params.egressRegion.ifBlank { "AUTO" }}"
                }
                val raceTag = if (preserveLiveRacer || (params.keepDirectRacerAlive && params.racerConfigFilePath.isNotBlank())) {
                    " | ParallelRace=Auto||Direct"
                } else {
                    ""
                }
                emitLog(
                    LogLevel.INFO,
                    "Starting Phoenix ($modeTag) | $regionSummary | Anti-DPI=${params.dpiEvasionMode.name} | ${params.frontingSummary}$raceTag",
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

                if (params.psiphonCloudflare && params.cfWorkerUrl.isBlank()) {
                    val missingWorker = "CloudFlare Worker URL is empty. Set your Worker URL in Settings → Network & Proxy."
                    emitLog(LogLevel.ERROR, missingWorker)
                    TunnelStateHolder.updateStatus(TunnelStatus.ERROR, missingWorker)
                    broadcastTelemetry()
                    isRunning.set(false)
                    isConnected.set(false)
                    stopForegroundCompat()
                    stopSelf()
                    return@launch
                }

                if (!preserveLiveRacer && params.keepDirectRacerAlive && params.racerConfigFilePath.isNotBlank()) {
                    startDirectRacerService(params)
                }

                // Launch Anti-DPI Fragmentation Proxy when enabled (or Multi-Profile Race is active) and no custom external upstream proxy is configured
                if ((params.dpiEvasionMode != DpiEvasionMode.OFF || params.dpiMultiRace) && !params.upstreamEnabled) {
                    val proxy = PhoenixDpiEvasionProxy(
                        mode = params.dpiEvasionMode,
                        fragmentSize = params.dpiFragmentSize,
                        jitterMs = params.dpiJitterMs,
                        multiProfileRace = params.dpiMultiRace,
                        protectSocket = { sock -> protect(sock) },
                        onLog = { lvl, msg -> emitLog(lvl, msg) },
                    )
                    activeDpiProxyPort = runCatching { proxy.start() }.getOrDefault(0)
                    dpiEvasionProxy = if (activeDpiProxyPort > 0) proxy else null
                } else {
                    activeDpiProxyPort = 0
                }

                val serverEntries = readFileText(params.serverEntriesFilePath)
                val tunnel = PsiphonTunnel.newPsiphonTunnel(this@PhoenixVpnService)
                tunnel.setVpnMode(true)
                psiphonTunnel = tunnel

                tunnel.startTunneling(serverEntries)
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                emitLog(LogLevel.ERROR, "Failed to start Psiphon tunnel: $msg")
                if (activeWinner.get() != ActiveEngineWinner.DIRECT_RACER) {
                    TunnelStateHolder.updateStatus(TunnelStatus.ERROR, msg)
                    broadcastTelemetry()
                    isRunning.set(false)
                    isRestarting.set(false)
                    isConnected.set(false)
                    stopDpiProxy()
                    stopDirectRacerService()
                    stopCloudflareBridge()
                    stopHop2PsiphonService()
                    closeVpnInterface()
                    stopForegroundCompat()
                    stopSelf()
                }
            } finally {
                tunnelLifecycleMutex.unlock()
            }
        }
    }

    private fun startDirectRacerService(params: ActiveRunParams) {
        if (params.racerConfigFilePath.isBlank() || params.raceSessionId == 0L) return
        isRacerStarted.set(true)
        if (!isRacerBound.get()) {
            val bindIntent = Intent(this, PhoenixRacerService::class.java)
            val bound = runCatching {
                bindService(bindIntent, racerServiceConnection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
            }.getOrDefault(false)
            isRacerBound.set(bound)
        }
        val intent = Intent(this, PhoenixRacerService::class.java).apply {
            action = PhoenixRacerService.ACTION_START_RACER
            putExtra(PhoenixVpnIpc.EXTRA_RACER_CONFIG_FILE_PATH, params.racerConfigFilePath)
            putExtra(PhoenixVpnIpc.EXTRA_RACER_ENTRIES_FILE_PATH, params.racerEntriesFilePath)
            putExtra(PhoenixVpnIpc.EXTRA_RACE_SESSION_ID, params.raceSessionId)
            putExtra(PhoenixVpnIpc.EXTRA_DPI_EVASION_MODE, params.dpiEvasionMode.key)
            putExtra(PhoenixVpnIpc.EXTRA_DPI_FRAGMENT_SIZE, params.dpiFragmentSize)
            putExtra(PhoenixVpnIpc.EXTRA_DPI_JITTER_MS, params.dpiJitterMs)
            putExtra(PhoenixVpnIpc.EXTRA_UPSTREAM_ENABLED, params.upstreamEnabled)
            putExtra(PhoenixVpnIpc.EXTRA_PSIPHON_IN_PSIPHON, params.psiphonInPsiphon)
            putExtra(PhoenixVpnIpc.EXTRA_PSIPHON_CLOUDFLARE, params.psiphonCloudflare)
        }
        runCatching { startService(intent) }.onFailure { e ->
            isRacerStarted.set(false)
            emitLog(LogLevel.WARN, "[Direct Racer] Could not launch parallel Direct engine: ${e.message}")
        }
    }

    private fun stopDirectRacerService() {
        isRacerStarted.set(false)
        listeningRacerSocksPort.set(0)
        listeningRacerHttpPort.set(0)
        if (isRacerBound.compareAndSet(true, false)) {
            runCatching { unbindService(racerServiceConnection) }
        }
        val intent = Intent(this, PhoenixRacerService::class.java).apply {
            action = PhoenixRacerService.ACTION_STOP_RACER
        }
        runCatching { startService(intent) }
        runCatching { stopService(Intent(this, PhoenixRacerService::class.java)) }
    }

    private fun stopPrimaryPsiphonOnly() {
        listeningSocksPort.set(0)
        listeningHttpPort.set(0)
        val existing = psiphonTunnel
        psiphonTunnel = null
        runCatching { existing?.stop() }
        stopDpiProxy()
    }

    private fun startHop2PsiphonService(hop1HttpPort: Int, forceRestart: Boolean = false) {
        val params = activeParams
        if (!isRunning.get() || !params.psiphonInPsiphon || hop1HttpPort <= 0) return
        if (forceRestart) {
            isHop2Started.set(true)
        } else if (!isHop2Started.compareAndSet(false, true)) {
            return
        }
        val intent = Intent(this, PhoenixHop2Service::class.java).apply {
            action = PhoenixHop2Service.ACTION_START_HOP2
            putExtra(PhoenixVpnIpc.EXTRA_HOP2_CONFIG_FILE_PATH, params.hop2ConfigFilePath)
            putExtra(PhoenixVpnIpc.EXTRA_HOP2_ENTRIES_FILE_PATH, params.hop2EntriesFilePath)
            putExtra(PhoenixVpnIpc.EXTRA_HOP1_HTTP_PORT, hop1HttpPort)
            putExtra(PhoenixVpnIpc.EXTRA_ATTEMPT_ID, params.attemptId)
        }
        runCatching { startService(intent) }.onFailure { e ->
            isHop2Started.set(false)
            emitLog(LogLevel.ERROR, "[Hop 2] Could not launch Hop 2 service: ${e.message}")
        }
    }

    private fun stopHop2PsiphonService() {
        isHop2Started.set(false)
        isHop2Connected.set(false)
        val intent = Intent(this, PhoenixHop2Service::class.java).apply {
            action = PhoenixHop2Service.ACTION_STOP_HOP2
        }
        runCatching { startService(intent) }
        runCatching { stopService(Intent(this, PhoenixHop2Service::class.java)) }
    }

    private fun stopDpiProxy() {
        activeDpiProxyPort = 0
        val existing = dpiEvasionProxy
        dpiEvasionProxy = null
        runCatching { existing?.stop() }
    }

    private fun startCloudflareBridge(hop1SocksPort: Int) {
        val params = activeParams
        if (!isRunning.get() || !params.psiphonCloudflare || hop1SocksPort <= 0) return

        cfBridgeJob?.cancel()
        cfBridge?.stop()
        cfBridge = null

        cfBridgeJob = serviceScope.launch {
            val bridge = CloudflareWorkerBridge(
                hop1SocksPort = hop1SocksPort,
                localSocksPort = params.socksPort,
                localHttpPort = params.httpPort,
                lanProxyEnabled = params.lanProxyEnabled,
                workerUrl = params.cfWorkerUrl,
                workerSecret = params.cfWorkerSecret,
                cleanCfIp = params.cfCleanIp,
                proxyIpDomain = params.cfProxyIpDomain,
                preferredRegionCode = params.egressRegion,
                selectedCountry = params.cfSelectedCountry,
                selectedSingleProxyIp = params.cfSelectedProxyIp,
                nat64Preset = params.cfNat64Preset,
                onProxyGroupsDiscovered = { groups ->
                    val json = com.example.model.CloudflareProxyCountryGroup.toJsonListString(groups)
                    runCatching {
                        val b = Intent(PhoenixVpnIpc.ACTION_CF_PROXY_GROUPS_UPDATE).apply {
                            setPackage(packageName)
                            putExtra(PhoenixVpnIpc.EXTRA_CF_PROXY_GROUPS_JSON, json)
                        }
                        sendBroadcast(b)
                    }
                },
                onLog = { lvl, msg -> emitLog(lvl, msg) },
                onBytesUpdate = { sent, recv ->
                    TunnelStateHolder.updateBytesTransferred(sent, recv)
                    broadcastTelemetry()
                },
            )
            cfBridge = bridge
            try {
                val result = bridge.start()
                if (!isRunning.get() || activeParams.attemptId != params.attemptId) {
                    bridge.stop()
                    return@launch
                }
                listeningHop2SocksPort.set(result.actualSocksPort)
                listeningHop2HttpPort.set(result.actualHttpPort)
                isHop2Connected.set(true)
                isConnected.set(true)
                ghostDropWatchdogJob?.cancel()
                ghostDropWatchdogJob = null
                TunnelStateHolder.updateHop2Connecting(false)
                TunnelStateHolder.updateRegions(connectedRegion = result.resolvedRegionCode)
                TunnelStateHolder.updatePorts(
                    socksPort = result.actualSocksPort,
                    httpPort = result.actualHttpPort,
                )

                if (isGhostStandby.get()) {
                    TunnelStateHolder.updateStatus(TunnelStatus.GHOST_STANDBY)
                    broadcastTelemetry()
                    updateNotification(isConnected = false, isGhost = true)
                    return@launch
                }

                TunnelStateHolder.updateStatus(TunnelStatus.CONNECTED)
                broadcastTelemetry()
                updateNotification(isConnected = true, isGhost = false)
                emitLog(
                    LogLevel.TUNNEL,
                    "Psiphon + CloudFlare CONNECTED (${result.resolvedCountryLabel} • ${result.activeProxyCount} ProxyIPs -> SOCKS :${result.actualSocksPort} / HTTP :${result.actualHttpPort}).",
                )
                if (isRunning.get() && result.actualSocksPort > 0) {
                    runCatching {
                        ensureVpnInterfaceActive(params, result.actualSocksPort, result.actualHttpPort)
                    }.onFailure { e ->
                        emitLog(LogLevel.WARN, "CloudFlare VPN bind notice: ${e.message}")
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                bridge.stop()
                throw e
            } catch (e: Exception) {
                bridge.stop()
                isHop2Connected.set(false)
                TunnelStateHolder.updateHop2Connecting(false)
                val msg = e.message ?: e.javaClass.simpleName
                emitLog(LogLevel.ERROR, "[CloudFlare] Bridge failed: $msg")
                if (isGhostStandby.get()) {
                    stopTunnelAndSelf("Ghost Mode killed automatically due to CloudFlare error: $msg")
                    return@launch
                }
                if (isRunning.get() && activeParams.attemptId == params.attemptId) {
                    TunnelStateHolder.updateStatus(TunnelStatus.ERROR, msg)
                    broadcastTelemetry()
                }
            }
        }
    }

    private fun stopCloudflareBridge() {
        cfBridgeJob?.cancel()
        cfBridgeJob = null
        isHop2Connected.set(false)
        val existing = cfBridge
        cfBridge = null
        runCatching { existing?.stop() }
    }

    private fun scheduleGhostDropWatchdog(killReason: String) {
        emitLog(LogLevel.WARN, "Ghost Mode: background server disconnected — checking liveness (2.5s)…")
        ghostDropWatchdogJob?.cancel()
        ghostDropWatchdogJob = serviceScope.launch {
            delay(2_500L)
            val alive = if (activeParams.isTwoHop) {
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
        if (vpnInterface != null) {
            if (activeBoundSocksPort.get() == socksProxyPort) return
            // Hop 2 rebound onto a different SOCKS port after live country switch: rebind Tun2Socks seamlessly
            val existingVpn = vpnInterface
            if (existingVpn != null) {
                tun2Socks?.stop()
                tun2Socks = PhoenixTun2Socks(
                    vpnInterface = existingVpn,
                    socksHost = "127.0.0.1",
                    socksPort = socksProxyPort,
                    muxEnabled = params.muxEnabled,
                    muxConcurrency = params.muxConcurrency,
                    onLog = { level, message -> emitLog(level, message) },
                ).also { it.start() }
                activeBoundSocksPort.set(socksProxyPort)
                emitLog(LogLevel.TUNNEL, "Tun2Socks switched live to 127.0.0.1:$socksProxyPort.")
                return
            }
        }

        val builder = Builder()
            .setSession("Phoenix")
            .setMtu(1400)
            .addAddress("10.10.0.2", 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("10.10.0.1")
            .addDnsServer("1.1.1.1")
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setMetered(false)
                }
            }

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
        activeBoundSocksPort.set(socksProxyPort)
    }

    private fun pauseVpnForGhostMode() {
        serviceScope.launch {
            tunnelLifecycleMutex.lock()
            try {
                val hasActiveCore = psiphonTunnel != null ||
                    (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER && isRacerStarted.get())
                if (!isRunning.get() || !hasActiveCore) {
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
                val hasActiveCore = psiphonTunnel != null ||
                    (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER && isRacerStarted.get())
                if (!isRunning.get() || !hasActiveCore) {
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
                    val socksPort = when {
                        activeParams.isTwoHop -> listeningHop2SocksPort.get().takeIf { it > 0 } ?: activeParams.socksPort
                        activeWinner.get() == ActiveEngineWinner.DIRECT_RACER ->
                            listeningRacerSocksPort.get().takeIf { it > 0 } ?: activeParams.socksPort
                        else -> listeningSocksPort.get().takeIf { it > 0 } ?: activeParams.socksPort
                    }
                    val httpPort = when {
                        activeParams.isTwoHop -> listeningHop2HttpPort.get().takeIf { it > 0 } ?: activeParams.httpPort
                        activeWinner.get() == ActiveEngineWinner.DIRECT_RACER ->
                            listeningRacerHttpPort.get().takeIf { it > 0 } ?: activeParams.httpPort
                        else -> listeningHttpPort.get().takeIf { it > 0 } ?: activeParams.httpPort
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
        activeWinner.set(ActiveEngineWinner.NONE)
        activeRaceSessionId = 0L
        lastRacerRegion = ""
        ghostDropWatchdogJob?.cancel()
        ghostDropWatchdogJob = null
        listeningSocksPort.set(0)
        listeningHttpPort.set(0)
        listeningRacerSocksPort.set(0)
        listeningRacerHttpPort.set(0)
        listeningHop2SocksPort.set(0)
        listeningHop2HttpPort.set(0)
        stopCloudflareBridge()
        stopHop2PsiphonService()
        stopDirectRacerService()
        stopPrimaryPsiphonOnly()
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
        activeBoundSocksPort.set(0)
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
        runCatching { unregisterReceiver(hop2Receiver) }
        runCatching { unregisterReceiver(racerReceiver) }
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
        val raw = readFileText(activeParams.configFilePath).ifBlank {
            PsiphonConfigBuilder.buildConfigJson(applicationContext, com.example.model.PhoenixSettings())
        }
        val dpiPort = activeDpiProxyPort
        val needsUpstreamDpi = dpiPort > 0 && !activeParams.upstreamEnabled
        val forceHop1Auto = activeParams.isTwoHop
        val json = if (needsUpstreamDpi || forceHop1Auto) {
            runCatching {
                val obj = JSONObject(raw)
                if (needsUpstreamDpi) {
                    obj.put("UpstreamProxyURL", "http://127.0.0.1:$dpiPort")
                }
                // In Psiphon-in-Psiphon (and Psiphon+CF), Hop 1 MUST always use AUTO ("")
                // so the selected country applies strictly to Hop 2.
                if (forceHop1Auto) {
                    obj.put("EgressRegion", "")
                }
                obj.toString()
            }.getOrDefault(raw)
        } else {
            raw
        }
        val modeLabel = when {
            activeParams.psiphonCloudflare -> "Psiphon+CF (Hop1=AUTO)"
            activeParams.psiphonInPsiphon -> "Psiphon-in-Psiphon (Hop1=AUTO -> Hop2=${activeParams.egressRegion.ifBlank { "AUTO" }})"
            else -> "Direct"
        }
        val dpiLabel = if (activeParams.dpiMultiRace) "${activeParams.dpiEvasionMode.name}+RACE3x" else activeParams.dpiEvasionMode.name
        emitLog(
            LogLevel.INFO,
            "Loaded Psiphon config (Mode=$modeLabel, AntiDPI=$dpiLabel, SOCKS=${activeParams.socksPort}, HTTP=${activeParams.httpPort})",
        )
        return json
    }

    override fun bindToDevice(fileDescriptor: Long) {
        val protectedOk = protect(fileDescriptor.toInt())
        if (vpnInterface != null && !protectedOk) {
            throw PsiphonTunnel.Exception("VpnService.protect($fileDescriptor) failed")
        }
    }

    private val suppressedSkipCount = AtomicInteger(0)
    @Volatile
    private var lastSkipSummaryEmitMs: Long = 0L

    override fun onDiagnosticMessage(message: String) {
        // Dynamically learn carrier-restricted provider IDs and suppress repeated SkipServerEntry
        // Binder IPC broadcast floods (which previously fired 100+ cross-process broadcasts/sec!).
        if (message.startsWith("SkipServerEntry:")) {
            val restrictedId = RestrictedProviderRegistry.extractRestrictedProviderId(message)
            if (restrictedId != null) {
                val isNewlyDiscovered = RestrictedProviderRegistry.recordRestrictedId(applicationContext, restrictedId)
                if (isNewlyDiscovered) {
                    emitLog(
                        LogLevel.INFO,
                        "Auto-filtered restricted provider ID $restrictedId (will prioritize unrestricted servers).",
                    )
                    return
                }
            }
            val count = suppressedSkipCount.incrementAndGet()
            val now = System.currentTimeMillis()
            if (count == 1 || now - lastSkipSummaryEmitMs >= 3_500L) {
                val batch = suppressedSkipCount.getAndSet(0)
                lastSkipSummaryEmitMs = now
                if (batch > 1) {
                    emitLog(LogLevel.INFO, "Skipped $batch carrier-restricted server entries (dialing unrestricted pool)…")
                } else {
                    emitLog(LogLevel.INFO, message)
                }
            }
            return
        }

        when {
            message.startsWith("ClientRegion:") ||
                message.startsWith("Homepage:") ||
                message.startsWith("ServerTimestamp:") ||
                message.startsWith("ActiveAuthorizationIDs:") -> {
                TunnelStateHolder.updateHandshakeProgress(2)
                broadcastTelemetry()
            }
            message.startsWith("ApplicationParameters:") -> {
                TunnelStateHolder.updateHandshakeProgress(1)
                broadcastTelemetry()
            }
        }
        val level = when {
            message.contains("error", ignoreCase = true) || message.contains("failed", ignoreCase = true) -> LogLevel.WARN
            message.contains("tunnel", ignoreCase = true) || message.contains("connected", ignoreCase = true) -> LogLevel.TUNNEL
            else -> LogLevel.INFO
        }
        emitLog(level, message)
    }

    override fun onAvailableEgressRegions(regions: MutableList<String>) {
        val filtered = regions.filterNot {
            it.trim().equals("IL", ignoreCase = true) || it.trim().equals("IR", ignoreCase = true)
        }
        TunnelStateHolder.updateRegions(availableRegions = filtered)
        broadcastTelemetry()
        emitLog(LogLevel.INFO, "Available egress regions: ${filtered.joinToString(", ")}")
    }

    override fun onSocksProxyPortInUse(port: Int) {
        emitLog(LogLevel.WARN, "SOCKS5 port $port already in use; Psiphon will assign alternate port.")
    }

    override fun onHttpProxyPortInUse(port: Int) {
        emitLog(LogLevel.WARN, "HTTP port $port already in use; Psiphon will assign alternate port.")
    }

    override fun onListeningSocksProxyPort(port: Int) {
        if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) return
        listeningSocksPort.set(port)
        if (activeParams.isTwoHop) {
            emitLog(LogLevel.INFO, "[Hop 1] Internal SOCKS5 bridge listening on 127.0.0.1:$port")
            if (activeParams.psiphonCloudflare && isHop1Connected.get() && isRunning.get() && !isHop2Connected.get() && cfBridgeJob?.isActive != true) {
                startCloudflareBridge(port)
            }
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
        if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) return
        listeningHttpPort.set(port)
        if (activeParams.isTwoHop) {
            emitLog(LogLevel.INFO, "[Hop 1] Internal HTTP bridge listening on 127.0.0.1:$port")
            if (activeParams.psiphonInPsiphon && isHop1Connected.get() && isRunning.get() && !isHop2Connected.get()) {
                startHop2PsiphonService(port)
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
        // When no user Upstream Proxy is configured, UpstreamProxyURL points to Phoenix's internal
        // local Anti-DPI SNI splitter; transient remote server timeouts/resets are normal during
        // parallel dialing and must NOT be reported as an Upstream Proxy error.
        if (activeDpiProxyPort > 0 && !activeParams.upstreamEnabled) {
            return
        }
        emitLog(LogLevel.WARN, "Upstream proxy warning: $message")
        if (isGhostStandby.get()) {
            stopTunnelAndSelf("Ghost Mode killed automatically due to upstream proxy error: $message")
            return
        }
        TunnelStateHolder.updateStatus(TunnelStatus.ERROR, message)
        broadcastTelemetry()
    }

    override fun onConnecting() {
        if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) return
        isHop1Connected.set(false)
        if (!activeParams.isTwoHop) {
            isConnected.set(false)
        }
        if (isGhostStandby.get()) {
            scheduleGhostDropWatchdog("Ghost Mode killed automatically: background server disconnected.")
            return
        }
        TunnelStateHolder.updateHop2Connecting(false)
        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
        broadcastTelemetry()
        emitLog(LogLevel.TUNNEL, if (activeParams.isTwoHop) "[Hop 1] Connecting Psiphon transport…" else "Connecting to Psiphon network…")
        updateNotification(isConnected = false, isGhost = false)
    }

    override fun onConnected() {
        val wonNow = activeWinner.compareAndSet(ActiveEngineWinner.NONE, ActiveEngineWinner.AUTO_PRIMARY)
        val isAutoWinner = activeWinner.get() == ActiveEngineWinner.AUTO_PRIMARY
        if (!wonNow && !isAutoWinner) {
            // Direct Racer already won; ignore late callback from primary tunnel being stopped.
            return
        }
        if (wonNow && isRacerStarted.get()) {
            emitLog(LogLevel.TUNNEL, "Race Winner: Auto Mode engine connected FIRST — stopping Direct Racer.")
            stopDirectRacerService()
        }

        isHop1Connected.set(true)
        if (activeParams.psiphonCloudflare) {
            if (isGhostStandby.get()) {
                if (isHop2Connected.get() && cfBridge?.isRunning() == true) {
                    ghostDropWatchdogJob?.cancel()
                    ghostDropWatchdogJob = null
                }
                return
            }
            if (isHop2Connected.get() && cfBridge?.isRunning() == true) {
                isConnected.set(true)
                TunnelStateHolder.updateHop2Connecting(false)
                TunnelStateHolder.updateStatus(TunnelStatus.CONNECTED)
                broadcastTelemetry()
                updateNotification(isConnected = true, isGhost = false)
                return
            }
            val (fallbackHop1Socks, _) = PsiphonConfigBuilder.resolveHop1InternalPorts(
                activeParams.socksPort,
                activeParams.httpPort,
            )
            val hop1SocksPort = listeningSocksPort.get().takeIf { it > 0 } ?: fallbackHop1Socks
            TunnelStateHolder.updateHop2Connecting(true)
            TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
            broadcastTelemetry()
            emitLog(LogLevel.TUNNEL, "[Hop 1] Psiphon connected! Starting CloudFlare Worker bridge over 127.0.0.1:$hop1SocksPort…")
            startCloudflareBridge(hop1SocksPort)
            return
        }

        if (activeParams.psiphonInPsiphon) {
            if (isGhostStandby.get()) {
                if (isHop2Connected.get()) {
                    ghostDropWatchdogJob?.cancel()
                    ghostDropWatchdogJob = null
                }
                return
            }
            if (isHop2Connected.get()) {
                isConnected.set(true)
                TunnelStateHolder.updateHop2Connecting(false)
                TunnelStateHolder.updateStatus(TunnelStatus.CONNECTED)
                broadcastTelemetry()
                updateNotification(isConnected = true, isGhost = false)
                return
            }
            val (_, fallbackHop1Http) = PsiphonConfigBuilder.resolveHop1InternalPorts(
                activeParams.socksPort,
                activeParams.httpPort,
            )
            val hop1Http = listeningHttpPort.get().takeIf { it > 0 } ?: fallbackHop1Http
            TunnelStateHolder.updateHop2Connecting(true)
            TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
            broadcastTelemetry()
            emitLog(
                LogLevel.TUNNEL,
                "[Hop 1] Psiphon connected! Launching Hop 2 Psiphon (:vpn_hop2) to lock ${activeParams.egressRegion.ifBlank { "AUTO" }} via 127.0.0.1:$hop1Http…",
            )
            startHop2PsiphonService(hop1Http)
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
        if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) return
        if (activeParams.isTwoHop) {
            TunnelStateHolder.updateRegions(hop1Region = region)
            broadcastTelemetry()
            emitLog(LogLevel.TUNNEL, "[Hop 1] Psiphon entry region: $region")
            return
        }
        TunnelStateHolder.updateRegions(connectedRegion = region)
        broadcastTelemetry()
        emitLog(LogLevel.TUNNEL, "Connected exit region: $region")
        val ghost = isGhostStandby.get()
        updateNotification(isConnected = !ghost, isGhost = ghost)
    }

    override fun onClientRegion(region: String) {
        if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) return
        TunnelStateHolder.updateHandshakeProgress(2)
        TunnelStateHolder.updateRegions(clientRegion = region)
        broadcastTelemetry()
    }

    override fun onClientAddress(address: String) {
        if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) return
        TunnelStateHolder.updateRegions(clientAddress = address)
        broadcastTelemetry()
    }

    override fun onBytesTransferred(sent: Long, received: Long) {
        if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) return
        if (!activeParams.isTwoHop) {
            TunnelStateHolder.updateBytesTransferred(sent, received)
            broadcastTelemetry()
        }
    }

    override fun onStartedWaitingForNetworkConnectivity() {
        if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) return
        if (isGhostStandby.get()) {
            stopTunnelAndSelf("Ghost Mode killed automatically: network connectivity lost.")
            return
        }
        TunnelStateHolder.updateStatus(TunnelStatus.WAITING_FOR_NETWORK)
        broadcastTelemetry()
        emitLog(LogLevel.WARN, "Waiting for network connectivity…")
    }

    override fun onStoppedWaitingForNetworkConnectivity() {
        if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) return
        if (!isGhostStandby.get()) {
            TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
            broadcastTelemetry()
        }
        emitLog(LogLevel.INFO, "Network connectivity restored.")
    }

    override fun onExiting() {
        emitLog(LogLevel.INFO, "Psiphon core exiting.")
        if (activeWinner.get() == ActiveEngineWinner.DIRECT_RACER) return
        if (isRacerStarted.get() && activeWinner.get() == ActiveEngineWinner.NONE) return
        if (isRunning.get() && !isRestarting.get()) {
            val wasGhost = isGhostStandby.get()
            isRunning.set(false)
            isConnected.set(false)
            isHop1Connected.set(false)
            isGhostStandby.set(false)
            ghostDropWatchdogJob?.cancel()
            ghostDropWatchdogJob = null
            stopCloudflareBridge()
            stopHop2PsiphonService()
            stopDirectRacerService()
            stopDpiProxy()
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

    @Volatile
    private var cachedFlagRegion: String = ""

    @Volatile
    private var cachedSmallBadgeBitmap: Bitmap? = null

    @Volatile
    private var cachedLargeFlagBitmap: Bitmap? = null

    private fun getOrCreateFlagNotificationBitmaps(regionCode: String): Pair<Bitmap?, Bitmap?> {
        val code = regionCode.trim().uppercase()
        if (code.length != 2 || code.any { it !in 'A'..'Z' }) return null to null
        if (cachedFlagRegion == code && cachedSmallBadgeBitmap != null && cachedLargeFlagBitmap != null) {
            return cachedSmallBadgeBitmap to cachedLargeFlagBitmap
        }
        val smallBmp = runCatching {
            com.example.ui.components.HighResFlagRenderer.renderStatusBarFlagBitmap(code, size = 72)
        }.getOrNull()

        val largeBmp = runCatching {
            com.example.ui.components.HighResFlagRenderer.renderNotificationLargeFlag(code, size = 128)
        }.getOrNull()

        cachedFlagRegion = code
        cachedSmallBadgeBitmap = smallBmp
        cachedLargeFlagBitmap = largeBmp
        return smallBmp to largeBmp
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
        val connectedCode = telemetry.connectedRegion.trim().uppercase()
        val hasValidCountry = connectedCode.length == 2 && connectedCode.all { it in 'A'..'Z' }
        val useFlagIcon = activeParams.notificationFlagIconEnabled && (isConnected || isGhost) && hasValidCountry
        val flagPrefix = if (useFlagIcon) "${EgressRegions.flagForCode(connectedCode)} " else ""

        val regionSuffix = when {
            telemetry.hop1Region.isNotBlank() && telemetry.connectedRegion.isNotBlank() ->
                " • ${telemetry.hop1Region}→${telemetry.connectedRegion}"
            telemetry.connectedRegion.isNotBlank() -> " • ${telemetry.connectedRegion}"
            else -> ""
        }
        val title = when {
            isGhost -> flagPrefix + getString(R.string.vpn_notification_ghost) + regionSuffix
            isConnected -> flagPrefix + getString(R.string.vpn_notification_connected) + regionSuffix
            else -> getString(R.string.vpn_notification_connecting)
        }

        val actionLabel = if (isGhost) {
            getString(R.string.vpn_notification_kill_action)
        } else {
            getString(R.string.vpn_notification_disconnect_action)
        }

        val contentText = buildString {
            when {
                activeParams.psiphonCloudflare -> append("Psiphon+CF")
                activeParams.psiphonInPsiphon -> append("Psiphon×2")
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

        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, actionLabel, killIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (useFlagIcon) {
            val (smallBadge, largeFlag) = getOrCreateFlagNotificationBitmaps(connectedCode)
            if (smallBadge != null) {
                builder.setSmallIcon(IconCompat.createWithBitmap(smallBadge))
            } else {
                builder.setSmallIcon(R.mipmap.ic_launcher)
            }
            if (largeFlag != null) {
                builder.setLargeIcon(largeFlag)
            }
        } else {
            builder.setSmallIcon(R.mipmap.ic_launcher)
        }

        return builder.build()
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
