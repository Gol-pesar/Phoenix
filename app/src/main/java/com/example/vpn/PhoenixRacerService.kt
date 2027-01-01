package com.example.vpn

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import ca.psiphon.PsiphonTunnel
import com.example.model.DpiEvasionMode
import com.example.model.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Isolated Direct / Non-Auto Psiphon racer running in its own OS process (`android:process=":vpn_racer"`).
 *
 * Why a dedicated process?
 * `ca.psiphon:psiphontunnel` (`libgojni.so`) holds a single Go tunnel controller per OS process.
 * Running the Non-Auto / Direct engine in `:vpn_racer` allows Phoenix Auto Mode to run BOTH:
 *   1. Engine 1 (`:vpn_racer` — Non-Auto / Direct: native QUIC/UDP + Inproxy WebRTC + OSSH/TLS + user's manual settings)
 *   2. Engine 2 (`:vpn` — Auto Mode: Akamai Clean IPs + Iran BuiltWith SNIs + Anti-DPI)
 * at the EXACT same time! Whichever connects first immediately takes over the Android VPN interface
 * while the losing engine is shut down cleanly.
 */
class PhoenixRacerService : Service(), PsiphonTunnel.HostService {

    companion object {
        const val ACTION_START_RACER = "com.example.vpn.ACTION_START_RACER"
        const val ACTION_STOP_RACER = "com.example.vpn.ACTION_STOP_RACER"
        const val ACTION_RECONNECT_RACER = "com.example.vpn.ACTION_RECONNECT_RACER"

        const val EVENT_CONNECTING = "CONNECTING"
        const val EVENT_CONNECTED = "CONNECTED"
        const val EVENT_REGION = "REGION"
        const val EVENT_CLIENT_REGION = "CLIENT_REGION"
        const val EVENT_CLIENT_ADDRESS = "CLIENT_ADDRESS"
        const val EVENT_AVAILABLE_REGIONS = "AVAILABLE_REGIONS"
        const val EVENT_PORTS = "PORTS"
        const val EVENT_BYTES = "BYTES"
        const val EVENT_HANDSHAKE = "HANDSHAKE"
        const val EVENT_ERROR = "ERROR"
        const val EVENT_EXITING = "EXITING"
        const val EVENT_LOG = "LOG"
    }

    private val localBinder = Binder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = kotlinx.coroutines.sync.Mutex()

    private var racerTunnel: PsiphonTunnel? = null
    private var dpiEvasionProxy: PhoenixDpiEvasionProxy? = null
    private val running = AtomicBoolean(false)
    private val socksPort = AtomicInteger(0)
    private val httpPort = AtomicInteger(0)
    private val suppressedSkipCount = AtomicInteger(0)

    @Volatile
    private var lastSkipSummaryEmitMs: Long = 0L

    @Volatile
    private var configFilePath: String = ""

    @Volatile
    private var entriesFilePath: String = ""

    @Volatile
    private var raceSessionId: Long = 0L

    @Volatile
    private var activeDpiProxyPort: Int = 0

    @Volatile
    private var upstreamEnabled: Boolean = false

    @Volatile
    private var forceHop1Auto: Boolean = false

    override fun onBind(intent: Intent?): IBinder = localBinder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_RACER -> {
                stopRacerAndSelf()
                return START_NOT_STICKY
            }
            ACTION_RECONNECT_RACER -> {
                scope.launch {
                    sendRacerLog(LogLevel.INFO, "[Direct Racer] Reconnecting Psiphon tunnel…")
                    runCatching { racerTunnel?.reconnectPsiphon() }
                        .onFailure { e -> sendRacerLog(LogLevel.WARN, "[Direct Racer] Reconnect notice: ${e.message}") }
                }
                return START_NOT_STICKY
            }
            ACTION_START_RACER -> {
                val cfg = intent.getStringExtra(PhoenixVpnIpc.EXTRA_RACER_CONFIG_FILE_PATH).orEmpty()
                val entries = intent.getStringExtra(PhoenixVpnIpc.EXTRA_RACER_ENTRIES_FILE_PATH).orEmpty()
                val rsid = intent.getLongExtra(PhoenixVpnIpc.EXTRA_RACE_SESSION_ID, 0L)
                val rawDpi = intent.getStringExtra(PhoenixVpnIpc.EXTRA_DPI_EVASION_MODE)
                val dpiMode = DpiEvasionMode.entries.firstOrNull {
                    it.key.equals(rawDpi, ignoreCase = true) || it.name.equals(rawDpi, ignoreCase = true)
                } ?: DpiEvasionMode.OFF
                val fragSize = intent.getIntExtra(PhoenixVpnIpc.EXTRA_DPI_FRAGMENT_SIZE, 16).coerceIn(1, 64)
                val jitterMs = intent.getIntExtra(PhoenixVpnIpc.EXTRA_DPI_JITTER_MS, 0).coerceIn(0, 15)
                val hasUpstream = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_UPSTREAM_ENABLED, false)
                val twoHop = intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_PSIPHON_IN_PSIPHON, false) ||
                    intent.getBooleanExtra(PhoenixVpnIpc.EXTRA_PSIPHON_CLOUDFLARE, false)
                startRacerAsync(
                    cfgPath = cfg,
                    entriesPath = entries,
                    sessionId = rsid,
                    dpiMode = dpiMode,
                    fragSize = fragSize,
                    jitterMs = jitterMs,
                    hasUpstream = hasUpstream,
                    isTwoHop = twoHop,
                )
                return START_NOT_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun startRacerAsync(
        cfgPath: String,
        entriesPath: String,
        sessionId: Long,
        dpiMode: DpiEvasionMode,
        fragSize: Int,
        jitterMs: Int,
        hasUpstream: Boolean,
        isTwoHop: Boolean,
    ) {
        scope.launch {
            lifecycleMutex.lock()
            try {
                stopTunnelOnly()
                configFilePath = cfgPath
                entriesFilePath = entriesPath
                raceSessionId = sessionId
                upstreamEnabled = hasUpstream
                forceHop1Auto = isTwoHop
                socksPort.set(0)
                httpPort.set(0)
                suppressedSkipCount.set(0)
                lastSkipSummaryEmitMs = 0L
                running.set(true)

                if (dpiMode != DpiEvasionMode.OFF && !hasUpstream) {
                    val proxy = PhoenixDpiEvasionProxy(
                        mode = dpiMode,
                        fragmentSize = fragSize,
                        jitterMs = jitterMs,
                        multiProfileRace = false,
                        protectSocket = { true }, // Self-package is excluded from Android VPN via addDisallowedApplication
                        onLog = { lvl, msg -> sendRacerLog(lvl, "[Direct Racer] $msg") },
                    )
                    activeDpiProxyPort = runCatching { proxy.start() }.getOrDefault(0)
                    dpiEvasionProxy = if (activeDpiProxyPort > 0) proxy else null
                } else {
                    activeDpiProxyPort = 0
                }

                sendRacerLog(
                    LogLevel.INFO,
                    "[Direct Racer] Starting Non-Auto Psiphon core in parallel (Anti-DPI=${dpiMode.name}, All Protocols)…",
                )
                val tunnel = PsiphonTunnel.newPsiphonTunnel(this@PhoenixRacerService)
                tunnel.setVpnMode(false)
                racerTunnel = tunnel
                tunnel.startTunneling(readFileText(entriesPath))
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                sendRacerEvent(EVENT_ERROR) {
                    putExtra(PhoenixVpnIpc.EXTRA_LAST_ERROR, msg)
                }
                stopTunnelOnly()
                stopSelf()
            } finally {
                lifecycleMutex.unlock()
            }
        }
    }

    private fun stopRacerAndSelf() {
        scope.launch {
            lifecycleMutex.lock()
            try {
                stopTunnelOnly()
                stopSelf()
            } finally {
                lifecycleMutex.unlock()
            }
        }
    }

    private fun stopTunnelOnly() {
        running.set(false)
        val existing = racerTunnel
        racerTunnel = null
        runCatching { existing?.stop() }
        activeDpiProxyPort = 0
        val existingProxy = dpiEvasionProxy
        dpiEvasionProxy = null
        runCatching { existingProxy?.stop() }
        socksPort.set(0)
        httpPort.set(0)
    }

    override fun onDestroy() {
        stopTunnelOnly()
        scope.cancel()
        super.onDestroy()
    }

    private fun readFileText(path: String): String {
        if (path.isBlank()) return ""
        return runCatching {
            val f = File(path)
            if (f.exists() && f.isFile) f.readText(Charsets.UTF_8) else ""
        }.getOrDefault("")
    }

    private fun sendRacerEvent(type: String, block: Intent.() -> Unit = {}) {
        val intent = Intent(PhoenixVpnIpc.ACTION_RACER_EVENT).apply {
            setPackage(packageName)
            putExtra(PhoenixVpnIpc.EXTRA_RACER_EVENT_TYPE, type)
            putExtra(PhoenixVpnIpc.EXTRA_RACE_SESSION_ID, raceSessionId)
            block()
        }
        sendBroadcast(intent)
    }

    private fun sendRacerLog(level: LogLevel, message: String) {
        sendRacerEvent(EVENT_LOG) {
            putExtra(PhoenixVpnIpc.EXTRA_LOG_LEVEL, level.name)
            putExtra(PhoenixVpnIpc.EXTRA_LOG_MESSAGE, message)
        }
    }

    // ---- PsiphonTunnel.HostService (Direct / Non-Auto Racer) ----

    override fun getContext(): Context = applicationContext

    override fun getPsiphonConfig(): String {
        val raw = readFileText(configFilePath)
        if (raw.isBlank()) return "{}"
        val dpiPort = activeDpiProxyPort
        val needsUpstreamDpi = dpiPort > 0 && !upstreamEnabled
        if (!needsUpstreamDpi && !forceHop1Auto) return raw
        return runCatching {
            val json = JSONObject(raw)
            if (needsUpstreamDpi) {
                json.put("UpstreamProxyURL", "http://127.0.0.1:$dpiPort")
            }
            if (forceHop1Auto) {
                json.put("EgressRegion", "")
            }
            json.toString()
        }.getOrDefault(raw)
    }

    override fun onDiagnosticMessage(message: String) {
        if (!running.get()) return
        if (message.startsWith("SkipServerEntry:")) {
            val restrictedId = RestrictedProviderRegistry.extractRestrictedProviderId(message)
            if (restrictedId != null) {
                val newlyFound = RestrictedProviderRegistry.recordRestrictedId(applicationContext, restrictedId)
                if (newlyFound) {
                    sendRacerLog(
                        LogLevel.INFO,
                        "[Direct Racer] Auto-filtered restricted provider ID $restrictedId.",
                    )
                    return
                }
            }
            val count = suppressedSkipCount.incrementAndGet()
            val now = System.currentTimeMillis()
            if (count == 1 || now - lastSkipSummaryEmitMs >= 4_500L) {
                val batch = suppressedSkipCount.getAndSet(0)
                lastSkipSummaryEmitMs = now
                if (batch > 1) {
                    sendRacerLog(LogLevel.INFO, "[Direct Racer] Skipped $batch carrier-restricted entries…")
                }
            }
            return
        }
        when {
            message.startsWith("ClientRegion:") ||
                message.startsWith("Homepage:") ||
                message.startsWith("ServerTimestamp:") ||
                message.startsWith("ActiveAuthorizationIDs:") -> {
                sendRacerEvent(EVENT_HANDSHAKE) {
                    putExtra(PhoenixVpnIpc.EXTRA_HANDSHAKE_PROGRESS, 2)
                }
            }
            message.startsWith("ApplicationParameters:") -> {
                sendRacerEvent(EVENT_HANDSHAKE) {
                    putExtra(PhoenixVpnIpc.EXTRA_HANDSHAKE_PROGRESS, 1)
                }
            }
        }
        if (message.contains("error", true) || message.contains("failed", true)) {
            sendRacerLog(LogLevel.WARN, "[Direct Racer] $message")
        }
    }

    override fun onAvailableEgressRegions(regions: MutableList<String>) {
        if (!running.get()) return
        val filtered = regions.filterNot {
            it.trim().equals("IL", ignoreCase = true) || it.trim().equals("IR", ignoreCase = true)
        }
        sendRacerEvent(EVENT_AVAILABLE_REGIONS) {
            putStringArrayListExtra(PhoenixVpnIpc.EXTRA_AVAILABLE_REGIONS, ArrayList(filtered))
        }
    }

    override fun onListeningSocksProxyPort(port: Int) {
        if (!running.get()) return
        socksPort.set(port)
        sendRacerEvent(EVENT_PORTS) {
            putExtra(PhoenixVpnIpc.EXTRA_ACTIVE_SOCKS_PORT, port)
            putExtra(PhoenixVpnIpc.EXTRA_ACTIVE_HTTP_PORT, httpPort.get())
        }
    }

    override fun onListeningHttpProxyPort(port: Int) {
        if (!running.get()) return
        httpPort.set(port)
        sendRacerEvent(EVENT_PORTS) {
            putExtra(PhoenixVpnIpc.EXTRA_ACTIVE_SOCKS_PORT, socksPort.get())
            putExtra(PhoenixVpnIpc.EXTRA_ACTIVE_HTTP_PORT, port)
        }
    }

    override fun onUpstreamProxyError(message: String) {
        if (activeDpiProxyPort > 0 && !upstreamEnabled) return
        sendRacerLog(LogLevel.WARN, "[Direct Racer] Upstream proxy warning: $message")
    }

    override fun onConnecting() {
        if (!running.get()) return
        sendRacerEvent(EVENT_CONNECTING)
    }

    override fun onConnected() {
        if (!running.get()) return
        sendRacerLog(
            LogLevel.TUNNEL,
            "[Direct Racer] Connected (SOCKS :${socksPort.get()}, HTTP :${httpPort.get()})!",
        )
        sendRacerEvent(EVENT_CONNECTED) {
            putExtra(PhoenixVpnIpc.EXTRA_ACTIVE_SOCKS_PORT, socksPort.get())
            putExtra(PhoenixVpnIpc.EXTRA_ACTIVE_HTTP_PORT, httpPort.get())
        }
    }

    override fun onConnectedServerRegion(region: String) {
        if (!running.get()) return
        sendRacerEvent(EVENT_REGION) {
            putExtra(PhoenixVpnIpc.EXTRA_CONNECTED_REGION, region)
        }
    }

    override fun onClientRegion(region: String) {
        if (!running.get()) return
        sendRacerEvent(EVENT_CLIENT_REGION) {
            putExtra(PhoenixVpnIpc.EXTRA_CLIENT_REGION, region)
        }
    }

    override fun onClientAddress(address: String) {
        if (!running.get()) return
        sendRacerEvent(EVENT_CLIENT_ADDRESS) {
            putExtra(PhoenixVpnIpc.EXTRA_CLIENT_ADDRESS, address)
        }
    }

    override fun onBytesTransferred(sent: Long, received: Long) {
        if (!running.get()) return
        sendRacerEvent(EVENT_BYTES) {
            putExtra(PhoenixVpnIpc.EXTRA_BYTES_SENT, sent)
            putExtra(PhoenixVpnIpc.EXTRA_BYTES_RECEIVED, received)
        }
    }

    override fun onExiting() {
        if (running.get()) {
            running.set(false)
            sendRacerEvent(EVENT_EXITING)
        }
    }
}
