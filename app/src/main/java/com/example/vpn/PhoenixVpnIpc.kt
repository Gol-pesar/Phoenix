package com.example.vpn

import android.content.Intent
import com.example.model.LogLevel
import com.example.model.PerAppMode
import com.example.model.TunnelStatus
import com.example.model.TunnelTelemetry

object PhoenixVpnIpc {
    const val ACTION_TELEMETRY_UPDATE = "com.example.vpn.IPC_TELEMETRY_UPDATE"
    const val ACTION_LOG_APPEND = "com.example.vpn.IPC_LOG_APPEND"
    const val ACTION_LOGS_CLEARED = "com.example.vpn.IPC_LOGS_CLEARED"
    const val ACTION_CF_PROXY_GROUPS_UPDATE = "com.example.vpn.IPC_CF_PROXY_GROUPS_UPDATE"
    const val ACTION_HOP2_EVENT = "com.example.vpn.IPC_HOP2_EVENT"

    // Start intent extras (UI process -> :vpn process)
    const val EXTRA_CONFIG_FILE_PATH = "extra_config_file_path"
    const val EXTRA_SERVER_ENTRIES_FILE_PATH = "extra_server_entries_file_path"
    const val EXTRA_HAS_BOOTSTRAP_SERVERS = "extra_has_bootstrap_servers"
    const val EXTRA_PER_APP_MODE = "extra_per_app_mode"
    const val EXTRA_SELECTED_PACKAGES = "extra_selected_packages"
    const val EXTRA_LAN_PROXY_ENABLED = "extra_lan_proxy_enabled"
    const val EXTRA_SOCKS_PORT = "extra_socks_port"
    const val EXTRA_HTTP_PORT = "extra_http_port"
    const val EXTRA_EGRESS_REGION = "extra_egress_region"
    const val EXTRA_UPSTREAM_ENABLED = "extra_upstream_enabled"
    const val EXTRA_UPSTREAM_PROTOCOL = "extra_upstream_protocol"
    const val EXTRA_UPSTREAM_HOST = "extra_upstream_host"
    const val EXTRA_UPSTREAM_PORT = "extra_upstream_port"
    const val EXTRA_UPSTREAM_SECRET = "extra_upstream_secret"
    const val EXTRA_MTPROTO_ROUTING_MODE = "extra_mtproto_routing_mode"
    const val EXTRA_CUSTOM_DNS_ENABLED = "extra_custom_dns_enabled"
    const val EXTRA_CUSTOM_DNS_SERVERS = "extra_custom_dns_servers"
    const val EXTRA_FRONTING_SUMMARY = "extra_fronting_summary"
    const val EXTRA_ATTEMPT_ID = "extra_attempt_id"
    const val EXTRA_PSIPHON_IN_PSIPHON = "extra_psiphon_in_psiphon"
    const val EXTRA_HOP2_CONFIG_FILE_PATH = "extra_hop2_config_file_path"
    const val EXTRA_HOP2_ENTRIES_FILE_PATH = "extra_hop2_entries_file_path"
    const val EXTRA_HOP1_HTTP_PORT = "extra_hop1_http_port"
    const val EXTRA_HOP2_EVENT_TYPE = "extra_hop2_event_type"
    const val EXTRA_PSIPHON_CLOUDFLARE = "extra_psiphon_cloudflare"
    const val EXTRA_CF_WORKER_URL = "extra_cf_worker_url"
    const val EXTRA_CF_WORKER_SECRET = "extra_cf_worker_secret"
    const val EXTRA_CF_CLEAN_IP = "extra_cf_clean_ip"
    const val EXTRA_CF_PROXYIP_DOMAIN = "extra_cf_proxyip_domain"
    const val EXTRA_CF_SELECTED_COUNTRY = "extra_cf_selected_country"
    const val EXTRA_CF_SELECTED_PROXY_IP = "extra_cf_selected_proxy_ip"
    const val EXTRA_CF_NAT64_PRESET = "extra_cf_nat64_preset"
    const val EXTRA_CF_PROXY_GROUPS_JSON = "extra_cf_proxy_groups_json"
    const val EXTRA_MUX_ENABLED = "extra_mux_enabled"
    const val EXTRA_MUX_CONCURRENCY = "extra_mux_concurrency"
    const val EXTRA_DPI_EVASION_MODE = "extra_dpi_evasion_mode"
    const val EXTRA_DPI_FRAGMENT_SIZE = "extra_dpi_fragment_size"
    const val EXTRA_DPI_JITTER_MS = "extra_dpi_jitter_ms"
    const val EXTRA_DPI_MULTI_RACE = "extra_dpi_multi_race"
    const val EXTRA_NOTIFICATION_FLAG_ICON = "extra_notification_flag_icon"

    // Telemetry broadcast extras (:vpn process -> UI process)
    const val EXTRA_STATUS = "extra_status"
    const val EXTRA_CONNECTED_REGION = "extra_connected_region"
    const val EXTRA_HOP1_REGION = "extra_hop1_region"
    const val EXTRA_HOP2_CONNECTING = "extra_hop2_connecting"
    const val EXTRA_HANDSHAKE_PROGRESS = "extra_handshake_progress"
    const val EXTRA_CLIENT_REGION = "extra_client_region"
    const val EXTRA_CLIENT_ADDRESS = "extra_client_address"
    const val EXTRA_ACTIVE_SOCKS_PORT = "extra_active_socks_port"
    const val EXTRA_ACTIVE_HTTP_PORT = "extra_active_http_port"
    const val EXTRA_LAN_IP = "extra_lan_ip"
    const val EXTRA_BYTES_SENT = "extra_bytes_sent"
    const val EXTRA_BYTES_RECEIVED = "extra_bytes_received"
    const val EXTRA_SPEED_UP = "extra_speed_up"
    const val EXTRA_SPEED_DOWN = "extra_speed_down"
    const val EXTRA_CONNECTED_SINCE = "extra_connected_since"
    const val EXTRA_AVAILABLE_REGIONS = "extra_available_regions"
    const val EXTRA_LAST_ERROR = "extra_last_error"
    const val EXTRA_SPEED_HISTORY = "extra_speed_history"

    // Log broadcast extras
    const val EXTRA_LOG_LEVEL = "extra_log_level"
    const val EXTRA_LOG_MESSAGE = "extra_log_message"

    fun putTelemetryExtras(intent: Intent, telemetry: TunnelTelemetry, attemptId: Long = 0L): Intent {
        return intent.apply {
            putExtra(EXTRA_ATTEMPT_ID, attemptId)
            putExtra(EXTRA_STATUS, telemetry.status.name)
            putExtra(EXTRA_CONNECTED_REGION, telemetry.connectedRegion)
            putExtra(EXTRA_HOP1_REGION, telemetry.hop1Region)
            putExtra(EXTRA_HOP2_CONNECTING, telemetry.hop2Connecting)
            putExtra(EXTRA_HANDSHAKE_PROGRESS, telemetry.handshakeProgress)
            putExtra(EXTRA_CLIENT_REGION, telemetry.clientRegion)
            putExtra(EXTRA_CLIENT_ADDRESS, telemetry.clientAddress)
            putExtra(EXTRA_ACTIVE_SOCKS_PORT, telemetry.activeSocksPort)
            putExtra(EXTRA_ACTIVE_HTTP_PORT, telemetry.activeHttpPort)
            putExtra(EXTRA_LAN_IP, telemetry.lanIpAddress)
            putExtra(EXTRA_BYTES_SENT, telemetry.bytesSent)
            putExtra(EXTRA_BYTES_RECEIVED, telemetry.bytesReceived)
            putExtra(EXTRA_SPEED_UP, telemetry.speedUpBps)
            putExtra(EXTRA_SPEED_DOWN, telemetry.speedDownBps)
            putExtra(EXTRA_CONNECTED_SINCE, telemetry.connectedSinceMs)
            putStringArrayListExtra(EXTRA_AVAILABLE_REGIONS, ArrayList(telemetry.availableRegions))
            putExtra(EXTRA_LAST_ERROR, telemetry.lastError)
            putExtra(EXTRA_SPEED_HISTORY, telemetry.speedHistory.toFloatArray())
        }
    }

    fun readAttemptId(intent: Intent): Long = intent.getLongExtra(EXTRA_ATTEMPT_ID, 0L)

    fun readTelemetryExtras(intent: Intent): TunnelTelemetry {
        val statusName = intent.getStringExtra(EXTRA_STATUS) ?: TunnelStatus.DISCONNECTED.name
        val status = runCatching { TunnelStatus.valueOf(statusName) }.getOrDefault(TunnelStatus.DISCONNECTED)
        val history = intent.getFloatArrayExtra(EXTRA_SPEED_HISTORY)?.toList() ?: List(24) { 0f }
        return TunnelTelemetry(
            status = status,
            connectedRegion = intent.getStringExtra(EXTRA_CONNECTED_REGION).orEmpty(),
            hop1Region = intent.getStringExtra(EXTRA_HOP1_REGION).orEmpty(),
            hop2Connecting = intent.getBooleanExtra(EXTRA_HOP2_CONNECTING, false),
            handshakeProgress = intent.getIntExtra(EXTRA_HANDSHAKE_PROGRESS, 0),
            clientRegion = intent.getStringExtra(EXTRA_CLIENT_REGION).orEmpty(),
            clientAddress = intent.getStringExtra(EXTRA_CLIENT_ADDRESS).orEmpty(),
            activeSocksPort = intent.getIntExtra(EXTRA_ACTIVE_SOCKS_PORT, 0),
            activeHttpPort = intent.getIntExtra(EXTRA_ACTIVE_HTTP_PORT, 0),
            lanIpAddress = intent.getStringExtra(EXTRA_LAN_IP).orEmpty(),
            bytesSent = intent.getLongExtra(EXTRA_BYTES_SENT, 0L),
            bytesReceived = intent.getLongExtra(EXTRA_BYTES_RECEIVED, 0L),
            speedUpBps = intent.getLongExtra(EXTRA_SPEED_UP, 0L),
            speedDownBps = intent.getLongExtra(EXTRA_SPEED_DOWN, 0L),
            connectedSinceMs = intent.getLongExtra(EXTRA_CONNECTED_SINCE, 0L),
            availableRegions = intent.getStringArrayListExtra(EXTRA_AVAILABLE_REGIONS)?.toList().orEmpty(),
            lastError = intent.getStringExtra(EXTRA_LAST_ERROR),
            speedHistory = history,
        )
    }

    fun putLogExtras(intent: Intent, level: LogLevel, message: String): Intent {
        return intent.apply {
            putExtra(EXTRA_LOG_LEVEL, level.name)
            putExtra(EXTRA_LOG_MESSAGE, message)
        }
    }

    fun readPerAppMode(intent: Intent): PerAppMode {
        val raw = intent.getStringExtra(EXTRA_PER_APP_MODE) ?: PerAppMode.ALL_APPS.name
        return runCatching { PerAppMode.valueOf(raw) }.getOrDefault(PerAppMode.ALL_APPS)
    }

    fun readLogLevel(intent: Intent): LogLevel {
        val raw = intent.getStringExtra(EXTRA_LOG_LEVEL) ?: LogLevel.INFO.name
        return runCatching { LogLevel.valueOf(raw) }.getOrDefault(LogLevel.INFO)
    }
}
