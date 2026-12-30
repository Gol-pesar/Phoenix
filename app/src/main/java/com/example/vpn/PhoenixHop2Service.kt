package com.example.vpn

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import ca.psiphon.PsiphonTunnel
import com.example.model.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Isolated second Android process (:vpn_hop2) running an independent PsiphonTunnel core
 * for "Psiphon in Psiphon" (سایفون در سایفون) double-hop sanction bypass.
 *
 * Bound directly by PhoenixVpnService (:vpn) via BIND_AUTO_CREATE | BIND_IMPORTANT so it shares
 * foreground priority while active and terminates automatically when Hop 1 stops.
 */
class PhoenixHop2Service : Service(), PsiphonTunnel.HostService {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()

    private var hop2Tunnel: PsiphonTunnel? = null
    private val isRunning = AtomicBoolean(false)
    private val isRestarting = AtomicBoolean(false)
    private val socksPortRef = AtomicInteger(0)
    private val httpPortRef = AtomicInteger(0)

    @Volatile
    private var activeConfigPath: String = ""

    @Volatile
    private var replyMessenger: Messenger? = null

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                PhoenixVpnIpc.MSG_HOP2_START -> {
                    msg.replyTo?.let { replyMessenger = it }
                    val configPath = msg.data.getString(PhoenixVpnIpc.BUNDLE_CONFIG_PATH).orEmpty()
                    val entriesPath = msg.data.getString(PhoenixVpnIpc.BUNDLE_ENTRIES_PATH).orEmpty()
                    startHop2Async(configPath, entriesPath)
                }
                PhoenixVpnIpc.MSG_HOP2_STOP -> {
                    stopHop2Async()
                }
                else -> super.handleMessage(msg)
            }
        }
    }

    private val serviceMessenger = Messenger(incomingHandler)

    override fun onBind(intent: Intent?): IBinder = serviceMessenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        stopHop2Sync()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopHop2Sync()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startHop2Async(configPath: String, entriesPath: String) {
        serviceScope.launch {
            lifecycleMutex.lock()
            try {
                if (isRunning.get() || hop2Tunnel != null) {
                    isRestarting.set(true)
                    stopHop2Sync()
                }
                isRestarting.set(false)
                isRunning.set(true)
                socksPortRef.set(0)
                httpPortRef.set(0)
                activeConfigPath = configPath

                sendLog(LogLevel.TUNNEL, "[Hop 2] Starting second Psiphon tunnel chained through Hop 1…")
                val entries = readFileText(entriesPath)
                val tunnel = PsiphonTunnel.newPsiphonTunnel(this@PhoenixHop2Service)
                tunnel.setVpnMode(false)
                hop2Tunnel = tunnel
                tunnel.startTunneling(entries)
            } catch (e: Exception) {
                val err = e.message ?: e.javaClass.simpleName
                isRunning.set(false)
                sendLog(LogLevel.ERROR, "[Hop 2] Failed to start: $err")
                sendReply(PhoenixVpnIpc.MSG_HOP2_ERROR) {
                    putString(PhoenixVpnIpc.BUNDLE_MESSAGE, err)
                }
            } finally {
                lifecycleMutex.unlock()
            }
        }
    }

    private fun stopHop2Async() {
        serviceScope.launch {
            lifecycleMutex.lock()
            try {
                isRestarting.set(true)
                stopHop2Sync()
            } finally {
                lifecycleMutex.unlock()
            }
        }
    }

    private fun stopHop2Sync() {
        isRunning.set(false)
        socksPortRef.set(0)
        httpPortRef.set(0)
        val existing = hop2Tunnel
        hop2Tunnel = null
        runCatching { existing?.stop() }
    }

    private fun readFileText(path: String): String {
        if (path.isBlank()) return ""
        return runCatching {
            val f = File(path)
            if (f.exists() && f.isFile) f.readText(Charsets.UTF_8) else ""
        }.getOrDefault("")
    }

    private fun sendReply(what: Int, fill: Bundle.() -> Unit = {}) {
        val target = replyMessenger ?: return
        val msg = Message.obtain(null, what).apply {
            data = Bundle().apply(fill)
        }
        runCatching { target.send(msg) }
    }

    private fun sendLog(level: LogLevel, text: String) {
        sendReply(PhoenixVpnIpc.MSG_HOP2_LOG) {
            putString(PhoenixVpnIpc.BUNDLE_LEVEL, level.name)
            putString(PhoenixVpnIpc.BUNDLE_MESSAGE, text)
        }
    }

    // ---- PsiphonTunnel.HostService Implementation ----

    override fun getContext(): Context = applicationContext

    override fun getPsiphonConfig(): String = readFileText(activeConfigPath)

    override fun onDiagnosticMessage(message: String) {
        if (message.contains("error", ignoreCase = true) || message.contains("failed", ignoreCase = true)) {
            sendLog(LogLevel.WARN, "[Hop 2] $message")
        }
    }

    override fun onListeningSocksProxyPort(port: Int) {
        socksPortRef.set(port)
        sendReply(PhoenixVpnIpc.MSG_HOP2_PORTS) {
            putInt(PhoenixVpnIpc.BUNDLE_SOCKS_PORT, port)
            putInt(PhoenixVpnIpc.BUNDLE_HTTP_PORT, httpPortRef.get())
        }
        sendLog(LogLevel.TUNNEL, "[Hop 2] SOCKS5 proxy listening on :$port")
    }

    override fun onListeningHttpProxyPort(port: Int) {
        httpPortRef.set(port)
        sendReply(PhoenixVpnIpc.MSG_HOP2_PORTS) {
            putInt(PhoenixVpnIpc.BUNDLE_SOCKS_PORT, socksPortRef.get())
            putInt(PhoenixVpnIpc.BUNDLE_HTTP_PORT, port)
        }
        sendLog(LogLevel.TUNNEL, "[Hop 2] HTTP proxy listening on :$port")
    }

    override fun onConnecting() {
        sendReply(PhoenixVpnIpc.MSG_HOP2_CONNECTING)
        sendLog(LogLevel.INFO, "[Hop 2] Handshaking with second Psiphon server over Hop 1…")
    }

    override fun onConnected() {
        sendReply(PhoenixVpnIpc.MSG_HOP2_CONNECTED) {
            putInt(PhoenixVpnIpc.BUNDLE_SOCKS_PORT, socksPortRef.get())
            putInt(PhoenixVpnIpc.BUNDLE_HTTP_PORT, httpPortRef.get())
        }
        sendLog(LogLevel.TUNNEL, "[Hop 2] Second Psiphon tunnel CONNECTED (double-hop active).")
    }

    override fun onConnectedServerRegion(region: String) {
        sendReply(PhoenixVpnIpc.MSG_HOP2_REGION) {
            putString(PhoenixVpnIpc.BUNDLE_REGION, region)
        }
        sendLog(LogLevel.TUNNEL, "[Hop 2] Double-hop exit country: $region")
    }

    override fun onBytesTransferred(sent: Long, received: Long) {
        sendReply(PhoenixVpnIpc.MSG_HOP2_BYTES) {
            putLong(PhoenixVpnIpc.BUNDLE_BYTES_SENT, sent)
            putLong(PhoenixVpnIpc.BUNDLE_BYTES_RECV, received)
        }
    }

    override fun onUpstreamProxyError(message: String) {
        sendLog(LogLevel.ERROR, "[Hop 2] Upstream Hop-1 bridge error: $message")
        sendReply(PhoenixVpnIpc.MSG_HOP2_ERROR) {
            putString(PhoenixVpnIpc.BUNDLE_MESSAGE, message)
        }
    }

    override fun onExiting() {
        sendLog(LogLevel.INFO, "[Hop 2] Core exiting.")
        if (isRunning.get() && !isRestarting.get()) {
            isRunning.set(false)
            sendReply(PhoenixVpnIpc.MSG_HOP2_EXITED)
        }
    }
}
