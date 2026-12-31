package com.example.vpn

import com.example.model.LogEntry
import com.example.model.LogLevel
import com.example.model.TunnelStatus
import com.example.model.TunnelTelemetry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

object TunnelStateHolder {
    private const val MAX_LOG_ENTRIES = 400

    private val _telemetry = MutableStateFlow(TunnelTelemetry())
    val telemetry: StateFlow<TunnelTelemetry> = _telemetry.asStateFlow()

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val logIdGen = AtomicLong(1L)
    private var lastSampleTimeMs = 0L
    private var lastSentBytes = 0L
    private var lastReceivedBytes = 0L

    fun updateStatus(status: TunnelStatus, error: String? = null) {
        _telemetry.update { current ->
            val connectedSince = when (status) {
                TunnelStatus.CONNECTED -> if (current.connectedSinceMs > 0L) current.connectedSinceMs else System.currentTimeMillis()
                TunnelStatus.DISCONNECTED, TunnelStatus.ERROR -> 0L
                else -> current.connectedSinceMs
            }
            if (status == TunnelStatus.DISCONNECTED || status == TunnelStatus.ERROR) {
                lastSampleTimeMs = 0L
                lastSentBytes = 0L
                lastReceivedBytes = 0L
            }
            current.copy(
                status = status,
                connectedSinceMs = connectedSince,
                lastError = error ?: if (
                    status == TunnelStatus.CONNECTED ||
                    status == TunnelStatus.CONNECTING ||
                    status == TunnelStatus.GHOST_STANDBY
                ) null else current.lastError,
                activeSocksPort = if (status == TunnelStatus.DISCONNECTED) 0 else current.activeSocksPort,
                activeHttpPort = if (status == TunnelStatus.DISCONNECTED) 0 else current.activeHttpPort,
                speedUpBps = if (status == TunnelStatus.DISCONNECTED || status == TunnelStatus.GHOST_STANDBY) 0L else current.speedUpBps,
                speedDownBps = if (status == TunnelStatus.DISCONNECTED || status == TunnelStatus.GHOST_STANDBY) 0L else current.speedDownBps,
                speedHistory = if (status == TunnelStatus.DISCONNECTED) List(24) { 0f } else current.speedHistory,
            )
        }
    }

    fun updatePorts(socksPort: Int? = null, httpPort: Int? = null) {
        _telemetry.update { current ->
            current.copy(
                activeSocksPort = socksPort ?: current.activeSocksPort,
                activeHttpPort = httpPort ?: current.activeHttpPort,
            )
        }
    }

    fun updateLanIp(ip: String) {
        _telemetry.update { it.copy(lanIpAddress = ip) }
    }

    fun updateRegions(
        connectedRegion: String? = null,
        hop1Region: String? = null,
        clientRegion: String? = null,
        clientAddress: String? = null,
        availableRegions: List<String>? = null,
    ) {
        _telemetry.update { current ->
            current.copy(
                connectedRegion = connectedRegion ?: current.connectedRegion,
                hop1Region = hop1Region ?: current.hop1Region,
                clientRegion = clientRegion ?: current.clientRegion,
                clientAddress = clientAddress ?: current.clientAddress,
                availableRegions = availableRegions ?: current.availableRegions,
            )
        }
    }

    fun updateHop2Connecting(connecting: Boolean) {
        _telemetry.update { it.copy(hop2Connecting = connecting) }
    }

    fun updateHandshakeProgress(stage: Int) {
        _telemetry.update { current ->
            if (stage > current.handshakeProgress) current.copy(handshakeProgress = stage) else current
        }
    }

    fun updateBytesTransferred(sentDelta: Long, receivedDelta: Long) {
        val now = System.currentTimeMillis()
        _telemetry.update { current ->
            val newSent = current.bytesSent + sentDelta.coerceAtLeast(0L)
            val newRecv = current.bytesReceived + receivedDelta.coerceAtLeast(0L)
            val elapsedMs = if (lastSampleTimeMs > 0L) (now - lastSampleTimeMs).coerceAtLeast(200L) else 1000L
            val upBps = if (lastSampleTimeMs > 0L) ((newSent - lastSentBytes).coerceAtLeast(0L) * 1000L) / elapsedMs else sentDelta
            val downBps = if (lastSampleTimeMs > 0L) ((newRecv - lastReceivedBytes).coerceAtLeast(0L) * 1000L) / elapsedMs else receivedDelta
            lastSampleTimeMs = now
            lastSentBytes = newSent
            lastReceivedBytes = newRecv
            val totalKbps = ((upBps + downBps) / 1024f).coerceAtLeast(0f)
            val nextHistory = (current.speedHistory.drop(1) + totalKbps)
            current.copy(
                bytesSent = newSent,
                bytesReceived = newRecv,
                speedUpBps = upBps,
                speedDownBps = downBps,
                speedHistory = nextHistory,
            )
        }
    }

    fun resetSessionCounters() {
        lastSampleTimeMs = 0L
        lastSentBytes = 0L
        lastReceivedBytes = 0L
        _telemetry.update {
            it.copy(
                bytesSent = 0L,
                bytesReceived = 0L,
                speedUpBps = 0L,
                speedDownBps = 0L,
                connectedRegion = "",
                hop1Region = "",
                hop2Connecting = false,
                handshakeProgress = 0,
                clientAddress = "",
                speedHistory = List(24) { 0f },
            )
        }
    }

    fun appendLog(level: LogLevel, message: String) {
        val formatter = SimpleDateFormat("HH:mm:ss", Locale.US)
        val entry = LogEntry(
            id = logIdGen.getAndIncrement(),
            timestamp = formatter.format(Date()),
            level = level,
            message = message,
        )
        _logs.update { existing ->
            val updated = existing + entry
            if (updated.size > MAX_LOG_ENTRIES) updated.takeLast(MAX_LOG_ENTRIES) else updated
        }
    }

    fun applySnapshot(snapshot: TunnelTelemetry) {
        _telemetry.value = snapshot
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }
}
