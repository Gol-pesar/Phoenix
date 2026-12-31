package com.example.vpn

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import ca.psiphon.PsiphonTunnel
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
 * Isolated Hop 2 Psiphon service running in its own process (`android:process=":vpn_hop2"`).
 *
 * Why a separate process?
 * `ca.psiphon:psiphontunnel` (`libgojni.so`) maintains a single Go tunnel controller per OS process.
 * Running Hop 2 in `:vpn_hop2` gives it a completely independent Go runtime and datastore
 * (`psiphon_hop2_core`) that chains cleanly over Hop 1's local HTTP proxy (`127.0.0.1:<hop1HttpPort>`),
 * allowing Hop 2 to reliably lock onto the user's desired country even when Hop 1 cannot reach it directly!
 */
class PhoenixHop2Service : Service(), PsiphonTunnel.HostService {

    companion object {
        const val ACTION_START_HOP2 = "com.example.vpn.ACTION_START_HOP2"
        const val ACTION_STOP_HOP2 = "com.example.vpn.ACTION_STOP_HOP2"

        const val EVENT_CONNECTING = "CONNECTING"
        const val EVENT_CONNECTED = "CONNECTED"
        const val EVENT_REGION = "REGION"
        const val EVENT_PORTS = "PORTS"
        const val EVENT_BYTES = "BYTES"
        const val EVENT_ERROR = "ERROR"
        const val EVENT_EXITING = "EXITING"
        const val EVENT_LOG = "LOG"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = kotlinx.coroutines.sync.Mutex()

    private var hop2Tunnel: PsiphonTunnel? = null
    private val running = AtomicBoolean(false)
    private val socksPort = AtomicInteger(0)
    private val httpPort = AtomicInteger(0)

    @Volatile
    private var configFilePath: String = ""

    @Volatile
    private var entriesFilePath: String = ""

    @Volatile
    private var hop1HttpPort: Int = 24081

    @Volatile
    private var attemptId: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_HOP2 -> {
                stopHop2AndSelf()
                return START_NOT_STICKY
            }
            ACTION_START_HOP2 -> {
                val cfg = intent.getStringExtra(PhoenixVpnIpc.EXTRA_HOP2_CONFIG_FILE_PATH).orEmpty()
                val entries = intent.getStringExtra(PhoenixVpnIpc.EXTRA_HOP2_ENTRIES_FILE_PATH).orEmpty()
                val h1Http = intent.getIntExtra(PhoenixVpnIpc.EXTRA_HOP1_HTTP_PORT, 24081)
                val aid = intent.getLongExtra(PhoenixVpnIpc.EXTRA_ATTEMPT_ID, 0L)
                startHop2Async(cfg, entries, h1Http, aid)
                return START_NOT_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun startHop2Async(cfgPath: String, entriesPath: String, h1Http: Int, aid: Long) {
        scope.launch {
            lifecycleMutex.lock()
            try {
                stopTunnelOnly()
                configFilePath = cfgPath
                entriesFilePath = entriesPath
                hop1HttpPort = h1Http
                attemptId = aid
                socksPort.set(0)
                httpPort.set(0)
                running.set(true)

                sendHop2Log(LogLevel.TUNNEL, "[Hop 2] Starting isolated Psiphon core via Hop 1 (127.0.0.1:$h1Http)…")
                val entries = readFileText(entriesPath)
                val tunnel = PsiphonTunnel.newPsiphonTunnel(this@PhoenixHop2Service)
                tunnel.setVpnMode(false)
                hop2Tunnel = tunnel
                tunnel.startTunneling(entries)
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                sendHop2Event(EVENT_ERROR) {
                    putExtra(PhoenixVpnIpc.EXTRA_LAST_ERROR, msg)
                }
                stopTunnelOnly()
                stopSelf()
            } finally {
                lifecycleMutex.unlock()
            }
        }
    }

    private fun stopHop2AndSelf() {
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
        val existing = hop2Tunnel
        hop2Tunnel = null
        runCatching { existing?.stop() }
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

    private fun sendHop2Event(type: String, block: Intent.() -> Unit = {}) {
        val intent = Intent(PhoenixVpnIpc.ACTION_HOP2_EVENT).apply {
            setPackage(packageName)
            putExtra(PhoenixVpnIpc.EXTRA_HOP2_EVENT_TYPE, type)
            putExtra(PhoenixVpnIpc.EXTRA_ATTEMPT_ID, attemptId)
            block()
        }
        sendBroadcast(intent)
    }

    private fun sendHop2Log(level: LogLevel, message: String) {
        sendHop2Event(EVENT_LOG) {
            putExtra(PhoenixVpnIpc.EXTRA_LOG_LEVEL, level.name)
            putExtra(PhoenixVpnIpc.EXTRA_LOG_MESSAGE, message)
        }
    }

    // ---- PsiphonTunnel.HostService (Hop 2) ----

    override fun getContext(): Context = applicationContext

    override fun getPsiphonConfig(): String {
        val raw = readFileText(configFilePath)
        if (raw.isBlank()) return "{}"
        // Ensure UpstreamProxyURL always matches Hop 1's actual bound HTTP port
        return runCatching {
            val json = JSONObject(raw)
            if (hop1HttpPort in 1024..65535) {
                json.put("UpstreamProxyURL", "http://127.0.0.1:$hop1HttpPort")
            }
            json.toString()
        }.getOrDefault(raw)
    }

    override fun onDiagnosticMessage(message: String) {
        if (message.contains("error", true) || message.contains("failed", true)) {
            sendHop2Log(LogLevel.WARN, "[Hop 2] $message")
        }
    }

    override fun onListeningSocksProxyPort(port: Int) {
        socksPort.set(port)
        sendHop2Event(EVENT_PORTS) {
            putExtra(PhoenixVpnIpc.EXTRA_ACTIVE_SOCKS_PORT, port)
            putExtra(PhoenixVpnIpc.EXTRA_ACTIVE_HTTP_PORT, httpPort.get())
        }
        sendHop2Log(LogLevel.TUNNEL, "[Hop 2] SOCKS5 ready on :$port")
    }

    override fun onListeningHttpProxyPort(port: Int) {
        httpPort.set(port)
        sendHop2Event(EVENT_PORTS) {
            putExtra(PhoenixVpnIpc.EXTRA_ACTIVE_SOCKS_PORT, socksPort.get())
            putExtra(PhoenixVpnIpc.EXTRA_ACTIVE_HTTP_PORT, port)
        }
        sendHop2Log(LogLevel.TUNNEL, "[Hop 2] HTTP ready on :$port")
    }

    override fun onUpstreamProxyError(message: String) {
        sendHop2Log(LogLevel.WARN, "[Hop 2] Upstream Hop 1 link warning: $message")
    }

    override fun onConnecting() {
        if (!running.get()) return
        sendHop2Event(EVENT_CONNECTING)
        sendHop2Log(LogLevel.TUNNEL, "[Hop 2] Connecting to locked country through Hop 1…")
    }

    override fun onConnected() {
        if (!running.get()) return
        sendHop2Event(EVENT_CONNECTED) {
            putExtra(PhoenixVpnIpc.EXTRA_ACTIVE_SOCKS_PORT, socksPort.get())
            putExtra(PhoenixVpnIpc.EXTRA_ACTIVE_HTTP_PORT, httpPort.get())
        }
        sendHop2Log(LogLevel.TUNNEL, "[Hop 2] Psiphon in Psiphon CONNECTED!")
    }

    override fun onConnectedServerRegion(region: String) {
        if (!running.get()) return
        sendHop2Event(EVENT_REGION) {
            putExtra(PhoenixVpnIpc.EXTRA_CONNECTED_REGION, region)
        }
        sendHop2Log(LogLevel.TUNNEL, "[Hop 2] Locked egress country: $region")
    }

    override fun onBytesTransferred(sent: Long, received: Long) {
        if (!running.get()) return
        sendHop2Event(EVENT_BYTES) {
            putExtra(PhoenixVpnIpc.EXTRA_BYTES_SENT, sent)
            putExtra(PhoenixVpnIpc.EXTRA_BYTES_RECEIVED, received)
        }
    }

    override fun onExiting() {
        if (running.get()) {
            running.set(false)
            sendHop2Event(EVENT_EXITING)
        }
    }
}
