package com.example.viewmodel

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AutoModeOptimizer
import com.example.data.CountryRaceSummary
import com.example.data.DnsHunterConfig
import com.example.data.DnsHunterEngine
import com.example.data.DnsHunterProgress
import com.example.data.FrontingIpScanner
import com.example.data.FrontingScanConfig
import com.example.data.InstalledAppsRepository
import com.example.data.MtprotoProxyUtils
import com.example.data.NetworkQualityGrade
import com.example.data.NetworkUtils
import com.example.data.ParallelCountryTester
import com.example.data.ParsedMtprotoLink
import com.example.data.ProxyTestResult
import com.example.data.SettingsRepository
import com.example.model.CachedAutoStrategy
import com.example.model.CfProxyScanState
import com.example.model.CloudflareProxyCountryGroup
import com.example.model.ConnectionStage
import com.example.model.CountryRaceState
import com.example.model.DpiEvasionMode
import com.example.model.EgressRegions
import com.example.model.FrontingCdnProvider
import com.example.model.InstalledAppInfo
import com.example.model.IpScanProgress
import com.example.model.LanguagePreference
import com.example.model.LogEntry
import com.example.model.LogLevel
import com.example.model.MtprotoRoutingMode
import com.example.model.Nat64Preset
import com.example.model.PerAppMode
import com.example.model.PhoenixColorPalette
import com.example.model.PhoenixSettings
import com.example.model.RealDelayState
import com.example.model.ScannedIpResult
import com.example.model.ThemeMode
import com.example.model.TlsProfilePreset
import com.example.model.TunnelProtocolPreset
import com.example.model.TunnelStatus
import com.example.model.TunnelTelemetry
import com.example.model.UpstreamProxyProtocol
import com.example.vpn.BootstrapConfigStatus
import com.example.vpn.CloudflareWorkerBridge
import com.example.vpn.PhoenixVpnIpc
import com.example.vpn.PhoenixVpnService
import com.example.vpn.PsiphonConfigBuilder
import com.example.vpn.TunnelStateHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream

sealed class UpstreamTestState {
    data object Idle : UpstreamTestState()
    data object Testing : UpstreamTestState()
    data class Success(val latencyMs: Long) : UpstreamTestState()
    data class Failure(val reason: String) : UpstreamTestState()
}

data class ConnectTimingBanner(
    val id: Long,
    val durationMs: Long,
    val previousDurationMs: Long?,
)

class PhoenixViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepository = SettingsRepository(application)
    private val appsRepository = InstalledAppsRepository(application)

    val settings: StateFlow<PhoenixSettings> = settingsRepository.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = PhoenixSettings(),
    )

    val telemetry: StateFlow<TunnelTelemetry> = TunnelStateHolder.telemetry
    val logs: StateFlow<List<LogEntry>> = TunnelStateHolder.logs

    private val _installedApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppInfo>> = _installedApps.asStateFlow()

    private val _isLoadingApps = MutableStateFlow(true)
    val isLoadingApps: StateFlow<Boolean> = _isLoadingApps.asStateFlow()

    private val _lanIp = MutableStateFlow("127.0.0.1")
    val lanIp: StateFlow<String> = _lanIp.asStateFlow()

    private val _elapsedSeconds = MutableStateFlow(0L)
    val elapsedSeconds: StateFlow<Long> = _elapsedSeconds.asStateFlow()

    private val _upstreamTestState = MutableStateFlow<UpstreamTestState>(UpstreamTestState.Idle)
    val upstreamTestState: StateFlow<UpstreamTestState> = _upstreamTestState.asStateFlow()

    private val _scanProgress = MutableStateFlow(IpScanProgress())
    val scanProgress: StateFlow<IpScanProgress> = _scanProgress.asStateFlow()

    private val _bootstrapStatus = MutableStateFlow(
        BootstrapConfigStatus(
            hasRemoteServerList = false,
            hasTargetServerEntry = false,
            hasEmbeddedEntries = false,
            hasCachedDatastore = false,
        ),
    )
    val bootstrapStatus: StateFlow<BootstrapConfigStatus> = _bootstrapStatus.asStateFlow()

    private val _connectionStage = MutableStateFlow<ConnectionStage>(ConnectionStage.Idle)
    val connectionStage: StateFlow<ConnectionStage> = _connectionStage.asStateFlow()

    private val _realDelayState = MutableStateFlow<RealDelayState>(RealDelayState.Idle)
    val realDelayState: StateFlow<RealDelayState> = _realDelayState.asStateFlow()

    private val _cfProxyScanState = MutableStateFlow<CfProxyScanState>(CfProxyScanState.Idle)
    val cfProxyScanState: StateFlow<CfProxyScanState> = _cfProxyScanState.asStateFlow()

    private val _countryRaceState = MutableStateFlow(CountryRaceState())
    val countryRaceState: StateFlow<CountryRaceState> = _countryRaceState.asStateFlow()

    private val _connectTimingBanner = MutableStateFlow<ConnectTimingBanner?>(null)
    val connectTimingBanner: StateFlow<ConnectTimingBanner?> = _connectTimingBanner.asStateFlow()

    private val _dnsHunterProgress = MutableStateFlow(DnsHunterProgress())
    val dnsHunterProgress: StateFlow<DnsHunterProgress> = _dnsHunterProgress.asStateFlow()

    private var scanJob: Job? = null
    private var dnsHunterJob: Job? = null
    private var cfProxyScanJob: Job? = null
    private var countryRaceJob: Job? = null
    private var uploadBatchJob: Job? = null
    private var autoConnectJob: Job? = null
    private var errorRecoveryJob: Job? = null
    private var realDelayJob: Job? = null
    private var connectBannerDismissJob: Job? = null

    private val attemptIdCounter = AtomicLong(0L)
    private val connectStartedAtMs = AtomicLong(0L)

    @Volatile
    private var activeAttemptId: Long = 0L

    @Volatile
    private var lastConnectedFromCache: Boolean = false

    @Volatile
    private var userCancelledConnect: Boolean = false

    fun dismissConnectTimingBanner() {
        connectBannerDismissJob?.cancel()
        connectBannerDismissJob = null
        _connectTimingBanner.value = null
    }

    private val vpnIpcReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                PhoenixVpnIpc.ACTION_TELEMETRY_UPDATE -> {
                    val broadcastAttemptId = PhoenixVpnIpc.readAttemptId(intent)
                    val currentAttempt = activeAttemptId
                    if (broadcastAttemptId > 0L && currentAttempt > 0L && broadcastAttemptId < currentAttempt) {
                        // Ignore stale telemetry from superseded VPN strategy attempts
                        return
                    }
                    TunnelStateHolder.applySnapshot(PhoenixVpnIpc.readTelemetryExtras(intent))
                }
                PhoenixVpnIpc.ACTION_LOG_APPEND -> {
                    val level = PhoenixVpnIpc.readLogLevel(intent)
                    val message = intent.getStringExtra(PhoenixVpnIpc.EXTRA_LOG_MESSAGE).orEmpty()
                    if (message.isNotEmpty()) {
                        TunnelStateHolder.appendLog(level, message)
                    }
                }
                PhoenixVpnIpc.ACTION_LOGS_CLEARED -> {
                    TunnelStateHolder.clearLogs()
                }
                PhoenixVpnIpc.ACTION_CF_PROXY_GROUPS_UPDATE -> {
                    val json = intent.getStringExtra(PhoenixVpnIpc.EXTRA_CF_PROXY_GROUPS_JSON).orEmpty()
                    if (json.isNotBlank()) {
                        viewModelScope.launch(Dispatchers.IO) {
                            settingsRepository.saveCfCachedProxyGroupsJson(json)
                            val parsed = CloudflareProxyCountryGroup.fromJsonListString(json)
                            if (parsed.isNotEmpty()) {
                                _cfProxyScanState.value = CfProxyScanState.Success(
                                    totalIps = parsed.sumOf { it.proxies.size },
                                    countryCount = parsed.size,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    init {
        registerVpnIpcReceiver()
        refreshLanIp()
        loadInstalledApps()
        startSessionTicker()
        observeBootstrapReadiness()
        observeConnectedRegion()
        prewarmAutoModeEngine()
    }

    private fun prewarmAutoModeEngine() {
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            // Pre-warm thread pools & load bundled config/entries into RAM (ZERO unsolicited network
            // scan traffic on app launch so mobile carriers NEVER throttle us before Connect is tapped!)
            AutoModeOptimizer.prewarmPools(ctx, settings.value.ipScanConcurrency)
            PsiphonConfigBuilder.loadBundledConfigJson(ctx)
            PsiphonConfigBuilder.loadBundledServerEntries(ctx)
        }
    }

    private fun observeConnectedRegion() {
        viewModelScope.launch(Dispatchers.IO) {
            var lastSavedRegion = ""
            telemetry.collect { state ->
                val region = state.connectedRegion.trim().uppercase()
                when (state.status) {
                    TunnelStatus.CONNECTING -> {
                        if (state.hop2Connecting) {
                            _connectionStage.value = ConnectionStage.ConnectingHop2(
                                hop1Region = state.hop1Region.trim().uppercase(),
                                targetRegion = settings.value.egressRegion.trim().uppercase(),
                            )
                        }
                    }
                    TunnelStatus.CONNECTED -> {
                        if (region.isNotBlank() && region != lastSavedRegion) {
                            lastSavedRegion = region
                            settingsRepository.saveLastConnectedRegion(region)
                        }
                        val startedAt = connectStartedAtMs.getAndSet(0L)
                        if (startedAt > 0L) {
                            val durationMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(100L)
                            val prevMs = settingsRepository.getLastConnectDurationMs()
                            settingsRepository.saveLastConnectDurationMs(durationMs)
                            val event = ConnectTimingBanner(
                                id = System.currentTimeMillis(),
                                durationMs = durationMs,
                                previousDurationMs = prevMs,
                            )
                            _connectTimingBanner.value = event
                            connectBannerDismissJob?.cancel()
                            connectBannerDismissJob = viewModelScope.launch {
                                delay(4_800L)
                                if (_connectTimingBanner.value?.id == event.id) {
                                    _connectTimingBanner.value = null
                                }
                            }
                        }
                        val s = settings.value
                        val tunnels = if (s.multiConnectionEnabled) s.multiConnectionCount else 1
                        _connectionStage.value = ConnectionStage.Connected(
                            regionCode = region,
                            tunnels = tunnels,
                            fromCache = lastConnectedFromCache,
                            hop1Region = state.hop1Region.trim().uppercase(),
                        )
                    }
                    TunnelStatus.GHOST_STANDBY -> {
                        val s = settings.value
                        val tunnels = if (s.multiConnectionEnabled) s.multiConnectionCount else 1
                        _connectionStage.value = ConnectionStage.GhostStandby(
                            regionCode = region,
                            tunnels = tunnels,
                            hop1Region = state.hop1Region.trim().uppercase(),
                        )
                    }
                    TunnelStatus.DISCONNECTED -> {
                        _realDelayState.value = RealDelayState.Idle
                        dismissConnectTimingBanner()
                        if (autoConnectJob?.isActive != true && errorRecoveryJob?.isActive != true) {
                            _connectionStage.value = ConnectionStage.Idle
                        }
                    }
                    TunnelStatus.ERROR -> {
                        _realDelayState.value = RealDelayState.Idle
                        if (!userCancelledConnect && autoConnectJob?.isActive != true && errorRecoveryJob?.isActive != true) {
                            errorRecoveryJob = viewModelScope.launch(Dispatchers.IO) {
                                _connectionStage.value = ConnectionStage.Retrying(
                                    round = 1,
                                    reason = state.lastError.orEmpty(),
                                )
                                TunnelStateHolder.appendLog(
                                    LogLevel.INFO,
                                    "Connection interrupted (${state.lastError ?: "error"}); retrying automatically…",
                                )
                                delay(600L)
                                if (!userCancelledConnect && autoConnectJob?.isActive != true) {
                                    startVpnService(bypassAutoCache = true)
                                }
                            }
                        }
                    }
                    TunnelStatus.STOPPING -> {
                        _realDelayState.value = RealDelayState.Idle
                        _connectionStage.value = ConnectionStage.Disconnecting
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun observeBootstrapReadiness() {
        viewModelScope.launch {
            settings.collect { current ->
                refreshBootstrapStatus(current)
            }
        }
    }

    fun refreshBootstrapStatus(current: PhoenixSettings = settings.value) {
        viewModelScope.launch(Dispatchers.IO) {
            _bootstrapStatus.value = PsiphonConfigBuilder.analyzeBootstrapReadiness(
                context = getApplication(),
                settings = current,
            )
        }
    }

    private fun registerVpnIpcReceiver() {
        val ctx = getApplication<Application>()
        val filter = IntentFilter().apply {
            addAction(PhoenixVpnIpc.ACTION_TELEMETRY_UPDATE)
            addAction(PhoenixVpnIpc.ACTION_LOG_APPEND)
            addAction(PhoenixVpnIpc.ACTION_LOGS_CLEARED)
            addAction(PhoenixVpnIpc.ACTION_CF_PROXY_GROUPS_UPDATE)
        }
        ContextCompat.registerReceiver(
            ctx,
            vpnIpcReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onCleared() {
        runCatching { getApplication<Application>().unregisterReceiver(vpnIpcReceiver) }
        scanJob?.cancel()
        cfProxyScanJob?.cancel()
        countryRaceJob?.cancel()
        uploadBatchJob?.cancel()
        autoConnectJob?.cancel()
        errorRecoveryJob?.cancel()
        realDelayJob?.cancel()
        super.onCleared()
    }

    /**
     * Launches ONE dedicated coordinator thread per available country simultaneously AND tests ALL
     * servers of every country in parallel, updating [countryRaceState] live as probes complete.
     */
    fun testAllCountriesNow() {
        val ctx = getApplication<Application>()
        countryRaceJob?.cancel()
        countryRaceJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val current = settings.value
                val extraRegions = telemetry.value.availableRegions
                TunnelStateHolder.appendLog(
                    LogLevel.INFO,
                    "Country Race: launching parallel threads for all available countries & all servers…",
                )
                val summary = ParallelCountryTester.testAllCountriesInParallel(
                    context = ctx,
                    settings = current,
                    extraAvailableRegions = extraRegions,
                    connectTimeoutMs = 1_150,
                    onProgress = { state ->
                        _countryRaceState.value = state
                    },
                )
                val topPreview = summary.results
                    .filter { it.reachable }
                    .take(5)
                    .joinToString(", ") { "${it.regionCode}(${it.latencyMs}ms,${it.reachableServerCount}/${it.serverCount})" }
                    .ifBlank { "none" }
                TunnelStateHolder.appendLog(
                    LogLevel.TUNNEL,
                    "Country Race complete in ${summary.durationMs}ms: ${summary.rankedReachableRegions.size}/${summary.results.size} countries • ${summary.reachableServersCount}/${summary.totalServersTested} servers reachable → Top: $topPreview",
                )
            } catch (_: CancellationException) {
                _countryRaceState.update { it.copy(isTesting = false) }
            } catch (e: Exception) {
                _countryRaceState.update { it.copy(isTesting = false) }
                TunnelStateHolder.appendLog(
                    LogLevel.WARN,
                    "Country Race error: ${e.message}",
                )
            }
        }
    }

    /**
     * Tests ALL servers of a SINGLE country simultaneously in parallel (up to 48 concurrent threads),
     * updating [countryRaceState] live with per-server latency and reachable count.
     */
    fun testCountryServersNow(regionCode: String) {
        val cleanRegion = regionCode.trim().uppercase()
        if (cleanRegion.length != 2) return
        val ctx = getApplication<Application>()
        countryRaceJob?.cancel()
        countryRaceJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val current = settings.value
                TunnelStateHolder.appendLog(
                    LogLevel.INFO,
                    "Server Race [$cleanRegion]: testing ALL servers of $cleanRegion simultaneously in parallel…",
                )
                val summary = ParallelCountryTester.testAllServersOfCountryInParallel(
                    context = ctx,
                    settings = current,
                    regionCode = cleanRegion,
                    connectTimeoutMs = 1_150,
                    existingResults = _countryRaceState.value.resultsByRegion,
                    onProgress = { state ->
                        _countryRaceState.value = state
                    },
                )
                val bestMs = summary.results.firstOrNull()?.takeIf { it.reachable }?.latencyMs ?: 0L
                val bestSuffix = if (bestMs > 0L) " • best ${bestMs}ms" else ""
                TunnelStateHolder.appendLog(
                    LogLevel.TUNNEL,
                    "Server Race [$cleanRegion] complete in ${summary.durationMs}ms: ${summary.reachableServersCount}/${summary.totalServersTested} servers reachable$bestSuffix",
                )
            } catch (_: CancellationException) {
                _countryRaceState.update { it.copy(isTesting = false) }
            } catch (e: Exception) {
                _countryRaceState.update { it.copy(isTesting = false) }
                TunnelStateHolder.appendLog(
                    LogLevel.WARN,
                    "Server Race [$cleanRegion] error: ${e.message}",
                )
            }
        }
    }

    private fun startSessionTicker() {
        viewModelScope.launch {
            while (true) {
                val state = telemetry.value
                val isCoreAlive = state.status == TunnelStatus.CONNECTED || state.status == TunnelStatus.GHOST_STANDBY
                _elapsedSeconds.value = if (isCoreAlive && state.connectedSinceMs > 0L) {
                    ((System.currentTimeMillis() - state.connectedSinceMs) / 1000L).coerceAtLeast(0L)
                } else {
                    0L
                }
                delay(1000L)
            }
        }
    }

    fun refreshLanIp() {
        viewModelScope.launch(Dispatchers.IO) {
            val detected = NetworkUtils.detectLanIpv4Address()
            _lanIp.value = detected
            TunnelStateHolder.updateLanIp(detected)
        }
    }

    fun loadInstalledApps() {
        viewModelScope.launch {
            _isLoadingApps.value = true
            val manual = settings.value.manualPackages
            _installedApps.value = appsRepository.loadLaunchableApps(manual)
            _isLoadingApps.value = false
        }
    }

    fun startVpnService(
        bypassAutoCache: Boolean = false,
        overrideSettings: PhoenixSettings? = null,
        isExplicitDnsBridgeConnect: Boolean = false,
    ) {
        val ctx = getApplication<Application>()
        refreshLanIp()

        userCancelledConnect = false
        connectStartedAtMs.set(SystemClock.elapsedRealtime())
        dismissConnectTimingBanner()
        errorRecoveryJob?.cancel()
        errorRecoveryJob = null
        autoConnectJob?.cancel()
        autoConnectJob = null

        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)

        // MTProto Direct Mode (No Psiphon): bypass Auto Mode / Akamai scanning completely and launch full-device direct VPN
        val initialSettingsSnapshot = overrideSettings ?: settings.value
        if (initialSettingsSnapshot.isMtprotoDirectMode && !isExplicitDnsBridgeConnect) {
            lastConnectedFromCache = false
            autoConnectJob = viewModelScope.launch(Dispatchers.IO) {
                try {
                    val freshSettings = overrideSettings ?: settingsRepository.settingsFlow.first()
                    _connectionStage.value = ConnectionStage.ConnectingRegion(
                        regionCode = "MT",
                        tunnels = 1,
                        ipCount = 1,
                    )
                    TunnelStateHolder.appendLog(
                        LogLevel.TUNNEL,
                        "[MTProto Direct] Bypassing Psiphon — starting full-device tunnel via ${freshSettings.upstreamHost}:${freshSettings.upstreamPort}…",
                    )
                    launchVpnWithSettings(
                        ctx = ctx,
                        effectiveSettings = freshSettings,
                        autoStrategyTag = "MTProto Direct (No Psiphon)",
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val msg = e.message ?: e.javaClass.simpleName
                    TunnelStateHolder.appendLog(LogLevel.ERROR, "[MTProto Direct] Launch failed: $msg")
                    TunnelStateHolder.updateStatus(TunnelStatus.ERROR, msg)
                    _connectionStage.value = ConnectionStage.Idle
                }
            }
            return
        }

        val initialAutoMode = overrideSettings?.autoModeEnabled ?: settings.value.autoModeEnabled
        if (!initialAutoMode) {
            lastConnectedFromCache = false
            autoConnectJob = viewModelScope.launch(Dispatchers.IO) {
                var round = 1
                try {
                    while (isActive && !userCancelledConnect) {
                        val currentSettings = if (round == 1 && overrideSettings != null) {
                            overrideSettings
                        } else {
                            settingsRepository.settingsFlow.first()
                        }
                        val lastRegion = settingsRepository.getLastConnectedRegion()
                        val explicitRegion = currentSettings.egressRegion.trim().uppercase()

                        // Direct DNS-to-Akamai Bridge fast-path (triggered when user taps "Connect via this DNS"
                        // or "Connect via Best DNS → Akamai"): cycles rapidly across 3 DNS-routed strategies
                        // (13s each) with 4x Anti-DPI racing so a single blocked IP/profile never hangs forever!
                        if (round == 1 && isExplicitDnsBridgeConnect && overrideSettings != null) {
                            val bridgeDns = overrideSettings.parsedCustomDnsServers().firstOrNull().orEmpty()
                            val bridgeEdges = overrideSettings.parsedCleanFrontingIps()
                            val bridgeSnis = overrideSettings.frontingSniDomain
                                .ifBlank { DnsHunterEngine.DEFAULT_AKAMAI_SNI_SUITE.joinToString(",") }

                            val dnsBridgeStages = buildList {
                                if (bridgeEdges.isNotEmpty()) {
                                    add(
                                        Triple(
                                            "DNS→Akamai IPs ($bridgeDns • ${bridgeEdges.size} IPs)",
                                            overrideSettings.copy(
                                                domainFrontingEnabled = true,
                                                ipFrontingEnabled = true,
                                                multiConnectionEnabled = bridgeEdges.size >= 2,
                                                multiConnectionCount = bridgeEdges.size.coerceIn(1, 8),
                                                dpiEvasionMode = overrideSettings.dpiEvasionMode.takeIf { it != DpiEvasionMode.OFF }
                                                    ?: DpiEvasionMode.STEALTH,
                                                networkLatencyMultiplier = AutoModeOptimizer.MAX_LATENCY_MULTIPLIER,
                                                disableTimeouts = true,
                                            ),
                                            13_000L,
                                        ),
                                    )
                                }
                                add(
                                    Triple(
                                        "DNS→Akamai Live Fronting ($bridgeDns)",
                                        overrideSettings.copy(
                                            domainFrontingEnabled = true,
                                            ipFrontingEnabled = false,
                                            frontingSniDomain = bridgeSnis,
                                            frontingEmptySni = false,
                                            multiConnectionEnabled = false,
                                            multiConnectionCount = 1,
                                            tunnelProtocolPreset = TunnelProtocolPreset.AUTO,
                                            dpiEvasionMode = DpiEvasionMode.STEALTH,
                                            dpiFragmentSize = 4,
                                            dpiFragmentJitterMs = 3,
                                            networkLatencyMultiplier = AutoModeOptimizer.MAX_LATENCY_MULTIPLIER,
                                            disableTimeouts = true,
                                        ),
                                        13_000L,
                                    ),
                                )
                                add(
                                    Triple(
                                        "DNS→Akamai ANF Meek ($bridgeDns)",
                                        overrideSettings.copy(
                                            domainFrontingEnabled = true,
                                            ipFrontingEnabled = bridgeEdges.isNotEmpty(),
                                            frontingSniDomain = "EMPTY,$bridgeSnis",
                                            frontingEmptySni = false,
                                            multiConnectionEnabled = bridgeEdges.size >= 2,
                                            multiConnectionCount = bridgeEdges.size.coerceIn(1, 6),
                                            tunnelProtocolPreset = TunnelProtocolPreset.FRONTED_MEEK,
                                            dpiEvasionMode = DpiEvasionMode.ANF,
                                            dpiFragmentSize = 2,
                                            dpiFragmentJitterMs = 3,
                                            networkLatencyMultiplier = AutoModeOptimizer.MAX_LATENCY_MULTIPLIER,
                                            disableTimeouts = true,
                                        ),
                                        14_000L,
                                    ),
                                )
                            }

                            var bridgeConnected = false
                            for ((stageLabel, stageSettings, stageTimeoutMs) in dnsBridgeStages) {
                                if (!isActive || userCancelledConnect) return@launch
                                val stageEdges = stageSettings.parsedCleanFrontingIps()
                                val stageCylinders = if (stageSettings.ipFrontingEnabled && stageEdges.size >= 2) {
                                    stageEdges.size.coerceIn(2, 8)
                                } else {
                                    1
                                }
                                _connectionStage.value = ConnectionStage.ConnectingRegion(
                                    regionCode = if (stageSettings.isDoubleHopActive) "" else explicitRegion,
                                    tunnels = stageCylinders,
                                    ipCount = stageEdges.size,
                                )
                                TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                                TunnelStateHolder.appendLog(
                                    LogLevel.TUNNEL,
                                    "DNS Bridge Stage: $stageLabel (DPI-RACE4x + Custom DNS)…",
                                )
                                launchVpnWithSettings(
                                    ctx = ctx,
                                    effectiveSettings = stageSettings,
                                    autoStrategyTag = stageLabel,
                                    prioritizedRegions = listOfNotNull(explicitRegion.takeIf { it.isNotBlank() }),
                                    prioritizedServerIps = emptyList(),
                                    forceDpiMultiRace = true,
                                )
                                when (awaitAutoAttemptOutcome(timeoutMs = stageTimeoutMs)) {
                                    AutoAttemptOutcome.CONNECTED -> {
                                        bridgeConnected = true
                                        val actualRegion = telemetry.value.connectedRegion.trim().uppercase()
                                        val winningStrategy = CachedAutoStrategy.fromSettings(
                                            name = stageLabel,
                                            s = stageSettings,
                                            connectedRegion = actualRegion,
                                        )
                                        viewModelScope.launch(Dispatchers.IO) {
                                            settingsRepository.saveLastSuccessfulAutoStrategy(winningStrategy)
                                            if (stageEdges.isNotEmpty()) {
                                                settingsRepository.recordSuccessfulScannedIps(
                                                    winningIps = stageEdges,
                                                    provider = FrontingCdnProvider.AKAMAI,
                                                    syncFrontingEnabled = true,
                                                )
                                            }
                                            if (actualRegion.isNotBlank()) {
                                                settingsRepository.saveLastConnectedRegion(actualRegion)
                                            }
                                        }
                                        return@launch
                                    }
                                    AutoAttemptOutcome.CANCELLED -> return@launch
                                    AutoAttemptOutcome.FAILED_OR_TIMEOUT -> {
                                        TunnelStateHolder.appendLog(
                                            LogLevel.WARN,
                                            "DNS Bridge stage ($stageLabel) timed out; rotating to next DNS→Akamai strategy…",
                                        )
                                    }
                                }
                            }
                            if (!bridgeConnected) {
                                round++
                                TunnelStateHolder.appendLog(
                                    LogLevel.WARN,
                                    "DNS→Akamai direct stages finished; escalating to round #$round with full Akamai + DNS rescue…",
                                )
                                continue
                            }
                        }

                        if (round > 1) {
                            _connectionStage.value = ConnectionStage.Retrying(round = round)
                            TunnelStateHolder.appendLog(
                                LogLevel.INFO,
                                "Manual connect attempt #$round: re-scanning diverse Akamai ranges & escalating weak-net resilience…",
                            )
                            delay(1_200L)
                            if (!isActive || userCancelledConnect) return@launch
                        }

                        // Manual Mode ALSO scans diverse Akamai IP ranges and harnesses ALL discovered clean IPs
                        // as multi-cylinder parallel engines, while keeping the user's own DPI/SNI/Country/Protocol choices!
                        val manualScanCount = currentSettings.ipScanConcurrency.coerceIn(20, 1000)
                        val manualBaseTimeout = currentSettings.ipScanTimeoutMs.coerceIn(0, 10_000)
                        val effectiveManualTimeout = if (round >= 2 && manualBaseTimeout in 1..2_000) {
                            (manualBaseTimeout + round * 1_200).coerceAtMost(6_000)
                        } else {
                            manualBaseTimeout
                        }
                        val manualWorkers = manualScanCount.coerceIn(48, 128)
                        val akamai = FrontingCdnProvider.AKAMAI
                        val customCidr = currentSettings.frontingCustomCidr.trim()
                        val manualCidrs = if (customCidr.isNotBlank() && FrontingIpScanner.isValidCidr(customCidr)) {
                            listOf(customCidr)
                        } else {
                            akamai.priorityCidrs.shuffled()
                        }
                        val trimmedSni = currentSettings.frontingSniDomain.trim()
                        val manualSnis = if (currentSettings.frontingEmptySni) {
                            emptyList()
                        } else if (trimmedSni.isBlank() || trimmedSni.equals("ALL", ignoreCase = true)) {
                            akamai.allScanSnis
                        } else {
                            FrontingIpScanner.parseSniCandidates(trimmedSni, akamai.defaultSni)
                        }
                        val directNetwork = NetworkUtils.findDirectPhysicalNetwork(ctx)
                        val deviceHasIpv6 = NetworkUtils.hasGlobalIpv6Connectivity(ctx)
                        val effectiveIpv6 = currentSettings.useIpv6Enabled && deviceHasIpv6
                        val prioritizeIpv6 = effectiveIpv6 && currentSettings.prioritizeIpv6Enabled

                        // First check durable memory of previously successful scanned IPs (IPv4 + IPv6 when enabled & available) on Round 1!
                        val savedSuccessfulIps = settingsRepository.getSavedSuccessfulIps()
                        val existingSavedIps = (savedSuccessfulIps + currentSettings.parsedCleanFrontingIps())
                            .map { NetworkUtils.normalizeIpLiteral(it) }
                            .filter { it.isNotEmpty() && (effectiveIpv6 || !NetworkUtils.isIpv6Literal(it)) }
                            .distinct()
                            .let { list ->
                                if (prioritizeIpv6) list.sortedByDescending { NetworkUtils.isIpv6Literal(it) } else list
                            }
                        val liveSavedHits = if (round == 1 && !bypassAutoCache && existingSavedIps.isNotEmpty()) {
                            _connectionStage.value = ConnectionStage.CheckingCacheIps(
                                ipCount = existingSavedIps.size,
                                bgScoutThreads = manualWorkers,
                            )
                            TunnelStateHolder.appendLog(
                                LogLevel.INFO,
                                "Manual Mode [R$round]: testing ${existingSavedIps.size} saved successful IPs from memory${if (effectiveIpv6) if (prioritizeIpv6) " (IPv6-Priority)" else " (IPv4+IPv6)" else ""}…",
                            )
                            AutoModeOptimizer.probeCachedIpsFast(
                                ips = existingSavedIps,
                                provider = akamai,
                                sniDomain = manualSnis.firstOrNull() ?: akamai.defaultSni,
                                emptySni = currentSettings.frontingEmptySni,
                                context = ctx,
                                allowIpv6 = currentSettings.useIpv6Enabled,
                                prioritizeIpv6 = prioritizeIpv6,
                            )
                        } else {
                            emptyList()
                        }
                        if (!isActive || userCancelledConnect) return@launch

                        val liveSavedIpList = liveSavedHits.map { it.ip }.distinct()
                        val skipFreshScan = liveSavedIpList.size >= 3 ||
                            (liveSavedIpList.isNotEmpty() && liveSavedIpList.size == existingSavedIps.size)

                        val scannedResults = mutableListOf<ScannedIpResult>()
                        if (skipFreshScan) {
                            if (scanJob?.isActive != true) {
                                _scanProgress.value = IpScanProgress(
                                    isScanning = false,
                                    scannedCount = existingSavedIps.size,
                                    totalCount = existingSavedIps.size,
                                    cleanCount = liveSavedHits.size,
                                    currentIp = "",
                                    results = liveSavedHits,
                                )
                            }
                            TunnelStateHolder.appendLog(
                                LogLevel.TUNNEL,
                                "Manual Mode [R$round]: reusing ${liveSavedIpList.size} live saved IPs from previous successful connections (best ${liveSavedHits.first().latencyMs}ms)!",
                            )
                        } else {
                            _connectionStage.value = ConnectionStage.ScanningAkamai(
                                scanned = 0,
                                total = manualScanCount,
                                cleanFound = liveSavedIpList.size,
                                threads = manualWorkers,
                                bestLatencyMs = liveSavedHits.firstOrNull()?.latencyMs ?: 0L,
                            )
                            TunnelStateHolder.appendLog(
                                LogLevel.INFO,
                                "Manual Mode [R$round]: scanning $manualScanCount diverse Akamai IPs${if (effectiveIpv6) if (prioritizeIpv6) " [IPv6 Priority]" else " + IPv6" else ""} (${if (effectiveManualTimeout == 0) "0ms ∞" else "${effectiveManualTimeout}ms"}) for multi-cylinder power…",
                            )

                            val manualScanStartMs = SystemClock.elapsedRealtime()
                            val manualScanBudgetMs = if (effectiveManualTimeout == 0) {
                                10_000L
                            } else {
                                val waves = ((manualScanCount + manualWorkers - 1) / manualWorkers).coerceIn(1, 4)
                                (effectiveManualTimeout.toLong() * waves.toLong() + 900L).coerceIn(2_400L, 14_000L)
                            }
                            val activeManualDnsResolvers = when {
                                currentSettings.customDnsEnabled && currentSettings.parsedCustomDnsServers().isNotEmpty() ->
                                    currentSettings.parsedCustomDnsServers()
                                currentSettings.dnsHunterAutoResolveEnabled ->
                                    DnsHunterEngine.DEFAULT_RESOLVERS.take(16).map { it.ip }
                                else -> emptyList()
                            }
                            kotlinx.coroutines.withTimeoutOrNull(manualScanBudgetMs) {
                                kotlinx.coroutines.coroutineScope {
                                    val scanCollectJob = launch {
                                        FrontingIpScanner.scan(
                                            FrontingScanConfig(
                                                provider = akamai,
                                                cidrs = manualCidrs,
                                                sniDomain = manualSnis.firstOrNull() ?: akamai.defaultSni,
                                                emptySni = currentSettings.frontingEmptySni,
                                                meekFrontingHost = currentSettings.frontingMeekHost,
                                                maxTargets = manualScanCount,
                                                timeoutMs = effectiveManualTimeout,
                                                concurrency = manualWorkers,
                                                directNetwork = directNetwork,
                                                sniCandidates = manualSnis,
                                                includeIpv6 = effectiveIpv6,
                                                prioritizeIpv6 = prioritizeIpv6,
                                                dnsResolvers = activeManualDnsResolvers,
                                                useDpiFragmentation = true,
                                            ),
                                        ).collect { prog ->
                                            if (scanJob?.isActive != true) {
                                                _scanProgress.value = prog
                                            }
                                            scannedResults.clear()
                                            scannedResults.addAll(prog.results)
                                            _connectionStage.value = ConnectionStage.ScanningAkamai(
                                                scanned = prog.scannedCount,
                                                total = prog.totalCount,
                                                cleanFound = prog.cleanCount + liveSavedIpList.size,
                                                threads = manualWorkers,
                                                bestLatencyMs = prog.results.firstOrNull()?.latencyMs
                                                    ?: liveSavedHits.firstOrNull()?.latencyMs ?: 0L,
                                            )
                                            // Progressive poor-network early-exit in Manual Mode so Psiphon starts seconds sooner!
                                            val elapsedScan = SystemClock.elapsedRealtime() - manualScanStartMs
                                            val totalFoundNow = prog.cleanCount + liveSavedIpList.size
                                            if (totalFoundNow >= 12 ||
                                                (elapsedScan >= 700L && totalFoundNow >= 6) ||
                                                (elapsedScan >= 1_200L && totalFoundNow >= 3) ||
                                                (elapsedScan >= 1_800L && totalFoundNow >= 1)
                                            ) {
                                                throw CancellationException("Manual fast-harvest reached")
                                            }
                                        }
                                    }
                                    scanCollectJob.join()
                                }
                            }
                        }
                        if (!isActive || userCancelledConnect) return@launch

                        // SNI-First DNS-to-Akamai Bridge Discovery in Manual Mode when enabled:
                        // Probes Akamai SNIs across ISP/anti-sanction DNS servers to discover which DNS
                        // servers have a live path to Akamai and binds them automatically!
                        val dnsBridge = if (currentSettings.dnsHunterAutoResolveEnabled && !skipFreshScan) {
                            val customDns = if (currentSettings.customDnsEnabled) {
                                currentSettings.parsedCustomDnsServers()
                            } else {
                                emptyList()
                            }
                            DnsHunterEngine.discoverDnsAkamaiBridge(
                                sniDomains = listOf(currentSettings.frontingSniDomain) + DnsHunterEngine.DEFAULT_AKAMAI_SNI_SUITE,
                                customResolvers = customDns,
                                includeIpv6 = effectiveIpv6,
                                prioritizeIpv6 = prioritizeIpv6,
                                directNetwork = NetworkUtils.findDirectPhysicalNetwork(ctx),
                                maxBudgetMs = 1_850L,
                            )
                        } else {
                            null
                        }
                        val dnsHarvestedIps = dnsBridge?.verifiedEdges?.map { it.ip }.orEmpty()
                        val dnsWinningResolvers = dnsBridge?.winningDnsResolvers.orEmpty()
                        val dnsWinningSnis = dnsBridge?.winningSnis.orEmpty()

                        // Combine live verified saved IPs + DNS Hunter harvested IPs + freshly discovered clean IPs
                        val freshIps = (dnsHarvestedIps + scannedResults.map { it.ip }).distinct()
                        val allCylinderIps = (
                            if (skipFreshScan) {
                                liveSavedIpList
                            } else {
                                (liveSavedIpList + freshIps + existingSavedIps).distinct()
                            }
                        ).let { list ->
                            if (prioritizeIpv6) list.sortedByDescending { NetworkUtils.isIpv6Literal(it) } else list
                        }
                        val cylinderCount = when {
                            allCylinderIps.size >= 2 -> allCylinderIps.size.coerceIn(2, 8)
                            currentSettings.multiConnectionEnabled -> currentSettings.multiConnectionCount.coerceIn(2, 8)
                            else -> 1
                        }
                        val useDnsDirectBridge = allCylinderIps.isEmpty() && dnsWinningResolvers.isNotEmpty()
                        val effectiveCustomDnsEnabled = currentSettings.customDnsEnabled || dnsWinningResolvers.isNotEmpty()
                        val effectiveCustomDnsServers = if (currentSettings.customDnsEnabled && currentSettings.parsedCustomDnsServers().isNotEmpty()) {
                            currentSettings.customDnsServers
                        } else if (dnsWinningResolvers.isNotEmpty()) {
                            dnsWinningResolvers.take(3).joinToString("\n") { it.ip }
                        } else {
                            currentSettings.customDnsServers
                        }

                        if (allCylinderIps.isNotEmpty()) {
                            TunnelStateHolder.appendLog(
                                LogLevel.TUNNEL,
                                "Manual Mode [R$round]: engaged ALL ${allCylinderIps.size} clean Akamai IPs (${cylinderCount}-cylinder multi-tunnel power)${if (dnsWinningResolvers.isNotEmpty()) " + DNS Bridge (${dnsWinningResolvers.first().ip})" else ""}.",
                            )
                        } else if (useDnsDirectBridge) {
                            TunnelStateHolder.appendLog(
                                LogLevel.TUNNEL,
                                "Manual Mode [R$round]: 0 direct CIDR IPs replied, routing Akamai SNIs (${dnsWinningSnis.take(3).joinToString()}) directly through winning DNS ${dnsWinningResolvers.first().ip} (${dnsWinningResolvers.first().latencyMs}ms)!",
                            )
                        } else {
                            TunnelStateHolder.appendLog(
                                LogLevel.WARN,
                                "Manual Mode [R$round]: 0 fresh IPs replied on this link; engaging Trash-Net resilient fallback (No-Timeout + LatMult=3.0x)…",
                            )
                        }

                        val existingRace = _countryRaceState.value.resultsByRegion
                        val rankedRegions = buildList {
                            if (explicitRegion.isNotBlank()) add(explicitRegion)
                            if (lastRegion.isNotBlank() && existingRace[lastRegion]?.reachable == true && lastRegion !in this) {
                                add(lastRegion)
                            }
                            existingRace.values
                                .filter { it.reachable }
                                .sortedBy { it.latencyMs }
                                .forEach { r ->
                                    if (r.regionCode !in this) add(r.regionCode)
                                }
                        }

                        val useWeakNetBoost = round >= 2 || allCylinderIps.isEmpty()
                        val mergedSniDomain = if (dnsWinningSnis.isNotEmpty() && !currentSettings.frontingEmptySni) {
                            val existingSnis = currentSettings.frontingSniDomain
                                .split(',', ';', '\n')
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                            (dnsWinningSnis + existingSnis).distinct().take(6).joinToString(",")
                        } else {
                            currentSettings.frontingSniDomain
                        }
                        val effectiveManual = currentSettings.copy(
                            egressRegion = if (explicitRegion.isBlank() && !currentSettings.isDoubleHopActive) "" else currentSettings.egressRegion,
                            domainFrontingEnabled = if (allCylinderIps.isNotEmpty() || useDnsDirectBridge) true else currentSettings.domainFrontingEnabled,
                            ipFrontingEnabled = allCylinderIps.isNotEmpty(),
                            frontingSniDomain = mergedSniDomain,
                            frontingCleanIp = allCylinderIps.joinToString("\n"),
                            multiConnectionEnabled = allCylinderIps.size >= 2 || currentSettings.multiConnectionEnabled,
                            multiConnectionCount = cylinderCount,
                            networkLatencyMultiplier = if (useWeakNetBoost) AutoModeOptimizer.MAX_LATENCY_MULTIPLIER else currentSettings.networkLatencyMultiplier.coerceAtLeast(2.5f),
                            disableTimeouts = currentSettings.disableTimeouts || useWeakNetBoost,
                            customDnsEnabled = effectiveCustomDnsEnabled,
                            customDnsServers = effectiveCustomDnsServers,
                        )

                        _connectionStage.value = ConnectionStage.ConnectingRegion(
                            regionCode = if (effectiveManual.isDoubleHopActive) "" else effectiveManual.egressRegion.trim().uppercase(),
                            tunnels = cylinderCount,
                            ipCount = allCylinderIps.size,
                        )
                        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                        launchVpnWithSettings(
                            ctx = ctx,
                            effectiveSettings = effectiveManual,
                            autoStrategyTag = when {
                                allCylinderIps.isNotEmpty() -> "Manual:${allCylinderIps.size}IPs/${cylinderCount}Cyl"
                                useDnsDirectBridge -> "DNS→Akamai:${dnsWinningResolvers.first().ip}"
                                else -> null
                            },
                            prioritizedRegions = rankedRegions,
                            prioritizedServerIps = emptyList(),
                            forceDpiMultiRace = effectiveCustomDnsEnabled || effectiveManual.dpiEvasionMode != DpiEvasionMode.OFF,
                        )

                        when (awaitAutoAttemptOutcome(timeoutMs = Long.MAX_VALUE)) {
                            AutoAttemptOutcome.CONNECTED -> {
                                val winningIpsToSave = (liveSavedIpList + freshIps).distinct().ifEmpty { allCylinderIps }
                                val actualRegion = telemetry.value.connectedRegion.trim().uppercase()
                                val winningManualStrategy = CachedAutoStrategy.fromSettings(
                                    name = "Manual Winning Route",
                                    s = effectiveManual,
                                    connectedRegion = actualRegion,
                                )
                                viewModelScope.launch(Dispatchers.IO) {
                                    settingsRepository.saveLastSuccessfulAutoStrategy(winningManualStrategy)
                                    if (winningIpsToSave.isNotEmpty()) {
                                        val totalSaved = settingsRepository.recordSuccessfulScannedIps(
                                            winningIps = winningIpsToSave,
                                            provider = akamai,
                                            syncFrontingEnabled = true,
                                        )
                                        TunnelStateHolder.appendLog(
                                            LogLevel.TUNNEL,
                                            "Manual Mode: saved ${winningIpsToSave.size} winning IPs + full connection profile to memory (${totalSaved.size} total IPs stored).",
                                        )
                                    }
                                    if (actualRegion.isNotBlank()) {
                                        settingsRepository.saveLastConnectedRegion(actualRegion)
                                    }
                                }
                                return@launch
                            }
                            AutoAttemptOutcome.CANCELLED -> return@launch
                            AutoAttemptOutcome.FAILED_OR_TIMEOUT -> {
                                round++
                                TunnelStateHolder.appendLog(
                                    LogLevel.WARN,
                                    "Psiphon core stopped before establishing a tunnel; automatically starting retry #$round…",
                                )
                            }
                        }
                    }
                } catch (_: CancellationException) {
                    // Stopped cleanly by user
                }
            }
            return
        }

        // Auto Mode — Multi-Thread Internet Quality Assessor + Dual-Pool Akamai Discovery + Unstoppable Auto-Retry:
        // - Parallel Network Quality Assessor (4 concurrent threads) probes transport, DNS, edge RTT/jitter/loss,
        //   and DPI interference on Connect tap to determine optimal scan threads, timeouts, DPI profile, tunnels,
        //   and maximum NetworkLatencyMultiplier (3.0x).
        // - Pool A verifies cached clean IPs; Pool B sweeps Akamai ranges on pre-warmed threads.
        // - If every strategy in a round fails, Auto Mode NEVER gives up: it clears stale cache, re-assesses
        //   live internet quality, scans fresh IPs, and keeps retrying until connected or user cancels.
        autoConnectJob = viewModelScope.launch(Dispatchers.IO) {
            var round = 1
            while (isActive && !userCancelledConnect) {
                var netAssessDeferred: kotlinx.coroutines.Deferred<com.example.data.NetworkQualityReport>? = null
                var liveCachedHitsDeferred: kotlinx.coroutines.Deferred<List<com.example.model.ScannedIpResult>>? = null
                var freshScoutDeferred: kotlinx.coroutines.Deferred<com.example.data.AutoDiscoveryResult>? = null
                var countryRaceDeferred: kotlinx.coroutines.Deferred<CountryRaceSummary>? = null
                try {
                    val currentSettings = if (round == 1 && overrideSettings != null) {
                        overrideSettings
                    } else {
                        settingsRepository.settingsFlow.first()
                    }
                    val profile = AutoModeOptimizer.detectDeviceProfile(ctx)
                    val cached = if (round == 1) settingsRepository.getLastSuccessfulAutoStrategy() else null
                    val storedLastRegion = settingsRepository.getLastConnectedRegion()
                    val preferredRegion = currentSettings.egressRegion.trim().uppercase()
                        .ifBlank { cached?.lastConnectedRegion.orEmpty().trim().uppercase() }
                        .ifBlank { storedLastRegion }

                    val deviceHasIpv6 = NetworkUtils.hasGlobalIpv6Connectivity(ctx)
                    val effectiveIpv6 = currentSettings.useIpv6Enabled && deviceHasIpv6
                    val prioritizeIpv6 = effectiveIpv6 && currentSettings.prioritizeIpv6Enabled
                    val savedSuccessfulIps = settingsRepository.getSavedSuccessfulIps()
                    val savedManualIps = currentSettings.parsedCleanFrontingIps()
                    val cachedIps = (
                        savedSuccessfulIps +
                            savedManualIps +
                            cached?.frontingCleanIp
                                ?.split(',', '\n', ';', ' ')
                                ?.map { NetworkUtils.normalizeIpLiteral(it) }
                                ?.filter { it.isNotEmpty() }
                                .orEmpty()
                        )
                        .filter { effectiveIpv6 || !NetworkUtils.isIpv6Literal(it) }
                        .distinct()
                        .let { list ->
                            if (prioritizeIpv6) list.sortedByDescending { NetworkUtils.isIpv6Literal(it) } else list
                        }

                    val hasCachedDirectWin = cached != null && !cached.ipFrontingEnabled
                    val initialScanThreads = profile.probeThreads.coerceIn(16, 32)
                    val bgScoutScanned = AtomicInteger(0)
                    val bgScoutTotal = AtomicInteger(profile.akamaiSampleCount.coerceIn(64, 96))
                    val bgScoutFound = AtomicInteger(0)
                    val bgScoutBestMs = java.util.concurrent.atomic.AtomicLong(0L)
                    val useCacheThisRound = round == 1 && !bypassAutoCache && (cachedIps.isNotEmpty() || hasCachedDirectWin)
                    val showingFreshScan = java.util.concurrent.atomic.AtomicBoolean(!useCacheThisRound)

                    // Staged, carrier-friendly connect sequence (NO simultaneous 4-engine TCP flood at t=0ms):
                    // 1) Fast 340ms Network Quality Check (with instant early exit) + IPv6 detection
                    // 2) Pool A: Instant replay of the FULL saved winning profile (IPs + SNI + DPI + Protocol + TLS + Mux + Region)
                    // 3) Pool B: Run fresh Akamai IPv4+IPv6 scout ONLY if no saved profile/IPs exist or Pool A misses
                    _connectionStage.value = if (useCacheThisRound) {
                        ConnectionStage.CheckingCacheIps(
                            ipCount = cachedIps.size,
                            bgScoutThreads = initialScanThreads,
                        )
                    } else {
                        ConnectionStage.AssessingNetwork()
                    }

                    netAssessDeferred = async(Dispatchers.IO) {
                        AutoModeOptimizer.assessNetworkQuality(ctx, currentSettings)
                    }

                    val fallbackSni = (
                        FrontingCdnProvider.AKAMAI.iranSniPresets.take(4) +
                            listOf("EMPTY", "www.adobe.com", "www.apple.com", "www.microsoft.com")
                        ).distinct().joinToString(",")
                    val probeSniForCache = FrontingIpScanner.firstValidSni(
                        cached?.frontingSniDomain.orEmpty(),
                        FrontingCdnProvider.AKAMAI.defaultSni,
                    )

                    if (useCacheThisRound && cachedIps.isNotEmpty() && !hasCachedDirectWin) {
                        TunnelStateHolder.appendLog(
                            LogLevel.INFO,
                            "Auto Mode [Fast-Track R$round]: checking ${cachedIps.size} saved Akamai IPs${if (effectiveIpv6) if (prioritizeIpv6) " (IPv6-Priority)" else " (IPv4+IPv6)" else ""} with winning SNI ($probeSniForCache)…",
                        )
                        liveCachedHitsDeferred = async(Dispatchers.IO) {
                            AutoModeOptimizer.probeCachedIpsFast(
                                ips = cachedIps,
                                provider = FrontingCdnProvider.AKAMAI,
                                sniDomain = probeSniForCache,
                                emptySni = cached?.frontingEmptySni ?: false,
                                context = ctx,
                                allowIpv6 = currentSettings.useIpv6Enabled,
                                prioritizeIpv6 = prioritizeIpv6,
                            )
                        }
                    }

                    val freshPrescan = if (round == 1 && !bypassAutoCache) {
                        AutoModeOptimizer.getFreshPrescanResult(maxAgeMs = 45_000L)
                    } else {
                        null
                    }
                    val useIranSniFocusThisRound = round >= 2 && round % 2 == 0

                    // On Round 1, launch Pool B immediately in parallel with NetCheck & Pool A (0ms wasted wait!).
                    // On Round 2+, await NetCheck first so slow/throttled links use longer timeouts & calmer threads.
                    fun launchFreshScout(reportForScan: com.example.data.NetworkQualityReport?) = async(Dispatchers.IO) {
                        if (freshPrescan != null && freshPrescan.discoveredHits.isNotEmpty()) {
                            val topIps = freshPrescan.discoveredHits
                                .map { it.ip }
                                .filter { effectiveIpv6 || !NetworkUtils.isIpv6Literal(it) }
                                .take(20)
                            val liveHits = AutoModeOptimizer.probeCachedIpsFast(
                                ips = topIps,
                                provider = FrontingCdnProvider.AKAMAI,
                                sniDomain = FrontingCdnProvider.AKAMAI.defaultSni,
                                emptySni = false,
                                context = ctx,
                                allowIpv6 = currentSettings.useIpv6Enabled,
                                prioritizeIpv6 = prioritizeIpv6,
                            )
                            if (liveHits.size >= 4) {
                                val bestMs = liveHits.first().latencyMs
                                bgScoutFound.set(liveHits.size)
                                bgScoutBestMs.set(bestMs)
                                _scanProgress.value = IpScanProgress(
                                    isScanning = false,
                                    scannedCount = topIps.size,
                                    totalCount = topIps.size,
                                    cleanCount = liveHits.size,
                                    currentIp = "",
                                    results = liveHits,
                                )
                                val allPrescanIps = liveHits.map { it.ip }.distinct()
                                val prescanCylinders = allPrescanIps.size.coerceIn(1, 8)
                                val updatedIps = allPrescanIps.joinToString("\n")
                                val updatedStrategies = freshPrescan.strategies.map { st ->
                                    val usesIps = st.settings.ipFrontingEnabled
                                    st.copy(
                                        scoreMs = bestMs,
                                        discoveredCleanIps = if (usesIps) allPrescanIps.size else st.discoveredCleanIps,
                                        settings = st.settings.copy(
                                            frontingCleanIp = if (usesIps) updatedIps else st.settings.frontingCleanIp,
                                            multiConnectionEnabled = usesIps && allPrescanIps.size >= 2,
                                            multiConnectionCount = if (usesIps && allPrescanIps.size >= 2) prescanCylinders else 1,
                                            muxConcurrency = 8,
                                            networkLatencyMultiplier = AutoModeOptimizer.MAX_LATENCY_MULTIPLIER,
                                        ),
                                    )
                                }
                                return@async freshPrescan.copy(
                                    strategies = updatedStrategies,
                                    discoveredHits = liveHits,
                                    bestLatencyMs = bestMs,
                                )
                            }
                        }

                        AutoModeOptimizer.discoverRankedStrategies(
                            context = ctx,
                            baseSettings = currentSettings,
                            networkReport = reportForScan,
                            preferAlternateCdns = useIranSniFocusThisRound,
                            retryRound = round,
                            onScanProgress = { scanned, total, cleanFound, threads, bestMs, liveHits ->
                                bgScoutScanned.set(scanned)
                                bgScoutTotal.set(total)
                                bgScoutFound.set(cleanFound)
                                bgScoutBestMs.set(bestMs)
                                if (scanJob?.isActive != true) {
                                    _scanProgress.value = IpScanProgress(
                                        isScanning = scanned < total,
                                        scannedCount = scanned,
                                        totalCount = total,
                                        cleanCount = cleanFound,
                                        currentIp = liveHits.firstOrNull()?.ip.orEmpty(),
                                        results = liveHits,
                                    )
                                }
                                if (showingFreshScan.get()) {
                                    _connectionStage.value = ConnectionStage.ScanningAkamai(
                                        scanned = scanned,
                                        total = total,
                                        cleanFound = cleanFound,
                                        threads = threads,
                                        bestLatencyMs = bestMs,
                                    )
                                } else {
                                    _connectionStage.update { st ->
                                        if (st is ConnectionStage.ConnectingCached) {
                                            st.copy(bgScoutFound = cleanFound, bgScoutThreads = threads)
                                        } else {
                                            st
                                        }
                                    }
                                }
                            },
                        )
                    }

                    // Only launch Pool B right away if there are NO saved/cached IPs to fast-track.
                    // Never fire a port-443 scan wave in parallel with Pool A — doing so triggers carrier
                    // CGNAT rate-limiting right as Psiphon attempts to connect!
                    if (!useCacheThisRound && round == 1) {
                        freshScoutDeferred = launchFreshScout(reportForScan = null)
                    }

                    val netReport = netAssessDeferred.await()
                    if (!isActive || userCancelledConnect) return@launch

                    val effectiveScanThreads = netReport.recommendedScanThreads.coerceIn(24, 48)
                    TunnelStateHolder.appendLog(
                        LogLevel.INFO,
                        "Auto Mode [NetCheck R$round]: ${netReport.summaryLine()}",
                    )

                    if (netReport.grade == NetworkQualityGrade.OFFLINE) {
                        liveCachedHitsDeferred?.cancel()
                        freshScoutDeferred?.cancel()
                        countryRaceDeferred?.cancel()
                        _connectionStage.value = ConnectionStage.Retrying(
                            round = round,
                            reason = "Offline",
                        )
                        TunnelStateHolder.appendLog(
                            LogLevel.WARN,
                            "Auto Mode [R$round]: network appears offline; waiting 4s and re-checking…",
                        )
                        delay(4_000L)
                        round++
                        continue
                    }

                    if (!useCacheThisRound && freshScoutDeferred == null) {
                        freshScoutDeferred = launchFreshScout(reportForScan = netReport)
                    }

                    val explicitUserRegion = currentSettings.egressRegion.trim().uppercase()
                    val isDoubleHop = currentSettings.isDoubleHopActive
                    var countryRaceSummary: CountryRaceSummary? = null
                    var countryRaceLogged = false

                    suspend fun resolveCountryRaceIfReady(maxWaitMs: Long): CountryRaceSummary? {
                        if (countryRaceSummary != null) return countryRaceSummary
                        val def = countryRaceDeferred ?: return null
                        val res = runCatching {
                            kotlinx.coroutines.withTimeoutOrNull(maxWaitMs) { def.await() }
                        }.getOrNull()
                        if (res != null) {
                            countryRaceSummary = res
                            if (!countryRaceLogged) {
                                countryRaceLogged = true
                                val topPreview = res.results
                                    .filter { it.reachable }
                                    .take(5)
                                    .joinToString(", ") { "${it.regionCode}(${it.latencyMs}ms,${it.reachableServerCount}/${it.serverCount})" }
                                    .ifBlank { "none" }
                                TunnelStateHolder.appendLog(
                                    LogLevel.TUNNEL,
                                    "Auto Mode [Parallel Race R$round] finished in ${res.durationMs}ms: ${res.rankedReachableRegions.size}/${res.results.size} countries • ${res.reachableServersCount}/${res.totalServersTested} servers reachable → Top: $topPreview",
                                )
                            }
                        }
                        return countryRaceSummary
                    }

                    var liveSavedIpsForPoolB: List<String> = emptyList()

                    // Step 1 (Pool A): Ultra-fast FULL winning-profile replay (exact SNI, DPI, protocol, TLS, mux, region + live saved IPs!)
                    if (useCacheThisRound && isActive && !userCancelledConnect) {
                        val liveCachedHits = liveCachedHitsDeferred?.await().orEmpty()
                        if (!isActive || userCancelledConnect) return@launch

                        val canReplayDirect = hasCachedDirectWin && cached != null
                        if (liveCachedHits.isNotEmpty() || canReplayDirect) {
                            val liveIpList = liveCachedHits.map { it.ip }.distinct()
                            liveSavedIpsForPoolB = liveIpList
                            val bestCachedMs = liveCachedHits.firstOrNull()?.latencyMs ?: 0L
                            if (scanJob?.isActive != true && liveCachedHits.isNotEmpty()) {
                                _scanProgress.value = IpScanProgress(
                                    isScanning = false,
                                    scannedCount = cachedIps.size,
                                    totalCount = cachedIps.size,
                                    cleanCount = liveCachedHits.size,
                                    currentIp = "",
                                    results = liveCachedHits,
                                )
                            }
                            val baseCached = cached ?: CachedAutoStrategy.fromSettings(
                                name = "Saved Akamai IPs",
                                s = currentSettings,
                                connectedRegion = preferredRegion,
                            )
                            val cachedWeakNet = netReport.grade == NetworkQualityGrade.POOR ||
                                netReport.grade == NetworkQualityGrade.MODERATE ||
                                netReport.packetLossPercent >= 25
                            val refinedCached = if (canReplayDirect) {
                                // Preserve the EXACT winning non-IP Direct/Domain-Fronting strategy from last connection!
                                baseCached.copy(
                                    networkLatencyMultiplier = baseCached.networkLatencyMultiplier.coerceAtLeast(AutoModeOptimizer.MAX_LATENCY_MULTIPLIER),
                                    disableTimeouts = baseCached.disableTimeouts || cachedWeakNet,
                                )
                            } else {
                                val cachedCylinders = liveIpList.size.coerceIn(1, if (netReport.grade == NetworkQualityGrade.POOR) 4 else 8)
                                val cachedMultiOn = liveIpList.size >= 2
                                // Keep the EXACT winning SNI from last connection FIRST, with safe fallback SNIs behind it!
                                val preservedSni = baseCached.frontingSniDomain.trim().ifBlank { fallbackSni }
                                baseCached.copy(
                                    domainFrontingEnabled = baseCached.domainFrontingEnabled,
                                    ipFrontingEnabled = true,
                                    multiConnectionEnabled = cachedMultiOn,
                                    multiConnectionCount = if (cachedMultiOn) cachedCylinders else 1,
                                    frontingSniDomain = preservedSni,
                                    frontingEmptySni = baseCached.frontingEmptySni,
                                    frontingMeekHost = baseCached.frontingMeekHost,
                                    frontingCleanIp = liveIpList.joinToString("\n"),
                                    tunnelProtocolPreset = baseCached.tunnelProtocolPreset,
                                    tlsProfilePreset = baseCached.tlsProfilePreset,
                                    dpiEvasionMode = baseCached.dpiEvasionMode,
                                    dpiFragmentSize = baseCached.dpiFragmentSize.coerceIn(2, 32),
                                    dpiFragmentJitterMs = baseCached.dpiFragmentJitterMs.coerceIn(0, 10),
                                    dpiAutoTlsRotate = baseCached.dpiAutoTlsRotate,
                                    muxEnabled = baseCached.muxEnabled,
                                    muxConcurrency = baseCached.muxConcurrency.coerceIn(2, 32),
                                    networkLatencyMultiplier = AutoModeOptimizer.MAX_LATENCY_MULTIPLIER,
                                    disableTimeouts = baseCached.disableTimeouts || cachedWeakNet,
                                )
                            }

                            val cachedRace = resolveCountryRaceIfReady(maxWaitMs = 900L)
                            val cachedRankedRegions = buildList {
                                if (preferredRegion.isNotBlank() && cachedRace?.resultsByRegion?.get(preferredRegion)?.reachable == true) {
                                    add(preferredRegion)
                                }
                                cachedRace?.rankedReachableRegions?.forEach { r -> if (r !in this) add(r) }
                            }
                            val cachedVerifiedIps = cachedRace?.verifiedReachableServerIps.orEmpty()
                            val cachedBaseTimeout = netReport.recommendedAttemptTimeoutMs.coerceIn(10_500L, 15_000L)
                            val cachedPhases: List<Pair<String, Long>> = if (explicitUserRegion.isNotBlank() && !isDoubleHop) {
                                listOf(explicitUserRegion to cachedBaseTimeout, "" to cachedBaseTimeout)
                            } else if (isDoubleHop) {
                                // In Psiphon-in-Psiphon, Hop 1 is ALWAYS AUTO ("") while Hop 2 locks onto explicitUserRegion
                                listOf(explicitUserRegion to (cachedBaseTimeout + 4_000L))
                            } else {
                                listOf("" to cachedBaseTimeout)
                            }

                            var remainingSec = ((cachedPhases.sumOf { it.second }) / 1_000L).toInt().coerceAtLeast(3)
                            for ((phaseIdx, phase) in cachedPhases.withIndex()) {
                                if (!isActive || userCancelledConnect) return@launch
                                val (targetRegion, phaseTimeoutMs) = phase
                                if (phaseIdx > 0 && preferredRegion.isNotBlank() && !isDoubleHop) {
                                    _connectionStage.value = ConnectionStage.SwitchingCountry(preferredRegion)
                                }
                                // Hop 1 UI stage shows AUTO ("") when double-hop is active
                                val uiRegionCode = if (isDoubleHop) "" else targetRegion
                                val replayTunnels = if (refinedCached.multiConnectionEnabled) refinedCached.multiConnectionCount.coerceIn(2, 8) else 1
                                _connectionStage.value = ConnectionStage.ConnectingCached(
                                    regionCode = uiRegionCode,
                                    ipCount = liveIpList.size,
                                    tunnels = replayTunnels,
                                    timeoutSec = remainingSec,
                                    bgScoutFound = bgScoutFound.get(),
                                    bgScoutThreads = effectiveScanThreads,
                                )
                                val regionLogLabel = when {
                                    currentSettings.psiphonInPsiphonEnabled -> "Hop1=AUTO -> Hop2=${targetRegion.ifBlank { "AUTO" }}"
                                    currentSettings.psiphonCloudflareEnabled -> "Hop1=AUTO -> CF"
                                    else -> "Country=${targetRegion.ifBlank { "ANY" }}"
                                }
                                val tagRegion = if (isDoubleHop) "Hop1:AUTO" else targetRegion.ifBlank { "ANY" }
                                TunnelStateHolder.appendLog(
                                    LogLevel.INFO,
                                    "Auto Mode [Pool A]: replaying saved winning profile (${refinedCached.name} | ${liveIpList.size} IPs • ${replayTunnels}x • Proto=${refinedCached.tunnelProtocolPreset.name} • DPI=${refinedCached.dpiEvasionMode.name} ${refinedCached.dpiFragmentSize}B/${refinedCached.dpiFragmentJitterMs}ms | $regionLogLabel)…",
                                )
                                val cachedSettings = refinedCached.applyTo(
                                    baseSettings = currentSettings,
                                    regionOverride = targetRegion,
                                )
                                TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                                launchVpnWithSettings(
                                    ctx = ctx,
                                    effectiveSettings = cachedSettings,
                                    autoStrategyTag = "Cached:${refinedCached.name}[$tagRegion]",
                                    prioritizedRegions = cachedRankedRegions,
                                    prioritizedServerIps = cachedVerifiedIps,
                                )

                                when (awaitAutoAttemptOutcome(timeoutMs = phaseTimeoutMs)) {
                                    AutoAttemptOutcome.CONNECTED -> {
                                        freshScoutDeferred?.cancel()
                                        countryRaceDeferred?.cancel()
                                        lastConnectedFromCache = true
                                        val liveRegion = telemetry.value.connectedRegion.trim().uppercase()
                                            .ifBlank { targetRegion }
                                        val refreshedCache = refinedCached.copy(
                                            lastConnectedRegion = liveRegion,
                                            savedAtMs = System.currentTimeMillis(),
                                        )
                                        viewModelScope.launch(Dispatchers.IO) {
                                            settingsRepository.saveLastSuccessfulAutoStrategy(refreshedCache)
                                            settingsRepository.syncWinningAutoStrategyToSettings(refreshedCache)
                                            if (liveIpList.isNotEmpty()) {
                                                val totalSaved = settingsRepository.recordSuccessfulScannedIps(
                                                    winningIps = liveIpList,
                                                    provider = FrontingCdnProvider.AKAMAI,
                                                    syncFrontingEnabled = refinedCached.ipFrontingEnabled,
                                                )
                                                TunnelStateHolder.appendLog(
                                                    LogLevel.TUNNEL,
                                                    "Auto Mode: promoted ${liveIpList.size} live winning IPs + full profile in memory (${totalSaved.size} total stored).",
                                                )
                                            }
                                            if (liveRegion.isNotBlank()) {
                                                settingsRepository.saveLastConnectedRegion(liveRegion)
                                            }
                                        }
                                        _connectionStage.value = ConnectionStage.Connected(
                                            regionCode = liveRegion,
                                            tunnels = replayTunnels,
                                            fromCache = true,
                                            hop1Region = telemetry.value.hop1Region.trim().uppercase(),
                                        )
                                        TunnelStateHolder.appendLog(
                                            LogLevel.TUNNEL,
                                            "Auto Mode: instant cached connect (${liveIpList.size} IPs • ${bestCachedMs}ms | Proto=${refinedCached.tunnelProtocolPreset.name} | Country=${liveRegion.ifBlank { "AUTO" }}).",
                                        )
                                        return@launch
                                    }
                                    AutoAttemptOutcome.CANCELLED -> {
                                        freshScoutDeferred?.cancel()
                                        countryRaceDeferred?.cancel()
                                        return@launch
                                    }
                                    AutoAttemptOutcome.FAILED_OR_TIMEOUT -> {
                                        remainingSec = (remainingSec - (phaseTimeoutMs / 1000L).toInt()).coerceAtLeast(1)
                                    }
                                }
                            }

                            TunnelStateHolder.appendLog(
                                LogLevel.INFO,
                                "Auto Mode: cached fast-track missed; starting fresh Akamai scan ($effectiveScanThreads threads)…",
                            )
                        } else {
                            TunnelStateHolder.appendLog(
                                LogLevel.INFO,
                                "Auto Mode: cached IPs unreachable; handing off to live Akamai scan ($effectiveScanThreads warm threads)…",
                            )
                        }
                    }

                    if (!isActive || userCancelledConnect) return@launch
                    lastConnectedFromCache = false
                    showingFreshScan.set(true)

                    // Launch Pool B now if deferred during Pool A fast-track
                    if (freshScoutDeferred == null) {
                        freshScoutDeferred = launchFreshScout(reportForScan = netReport)
                    }

                    // Step 2 (Pool B): Show live Akamai IP scan + ping progress
                    _connectionStage.value = ConnectionStage.ScanningAkamai(
                        scanned = bgScoutScanned.get(),
                        total = bgScoutTotal.get(),
                        cleanFound = bgScoutFound.get(),
                        threads = effectiveScanThreads,
                        bestLatencyMs = bgScoutBestMs.get(),
                    )
                    val scoutJob = freshScoutDeferred!!
                    if (!scoutJob.isCompleted) {
                        val scanTargetLabel = if (round >= 2 && round % 2 == 0) {
                            "Akamai BuiltWith Iran SNIs + Empty-SNI"
                        } else {
                            "Akamai IPs, BuiltWith Iran SNIs & Direct/STEALTH latency"
                        }
                        TunnelStateHolder.appendLog(
                            LogLevel.INFO,
                            "Auto Mode [Pool B R$round]: scanning $scanTargetLabel on $effectiveScanThreads warm threads (${netReport.recommendedProbeTimeoutMs}ms timeout)…",
                        )
                    }

                    val discovery = scoutJob.await()
                    if (!isActive || userCancelledConnect) return@launch
                    // Minimal settle pause after scan sockets close so mobile NAT does not throttle Psiphon's first dial
                    delay(50L)
                    if (!isActive || userCancelledConnect) return@launch

                    // Preserve each strategy's multi-cylinder clean IP bank & DPI mode, and merge any
                    // live saved IPs from Pool A into IP-fronting strategies so proven IPs add cylinder power too!
                    val strategies = discovery.strategies.map { st ->
                        if (st.settings.ipFrontingEnabled && liveSavedIpsForPoolB.isNotEmpty()) {
                            val mergedIps = (st.settings.parsedCleanFrontingIps() + liveSavedIpsForPoolB).distinct()
                            val mergedCylinders = mergedIps.size.coerceIn(1, 8)
                            st.copy(
                                discoveredCleanIps = mergedIps.size,
                                settings = st.settings.copy(
                                    frontingCleanIp = mergedIps.joinToString("\n"),
                                    multiConnectionEnabled = mergedIps.size >= 2,
                                    multiConnectionCount = mergedCylinders,
                                    muxConcurrency = 8,
                                    networkLatencyMultiplier = AutoModeOptimizer.MAX_LATENCY_MULTIPLIER,
                                ),
                            )
                        } else {
                            st.copy(
                                settings = st.settings.copy(
                                    muxConcurrency = 8,
                                    networkLatencyMultiplier = AutoModeOptimizer.MAX_LATENCY_MULTIPLIER,
                                ),
                            )
                        }
                    }

                    if (scanJob?.isActive != true && discovery.discoveredHits.isNotEmpty()) {
                        _scanProgress.value = IpScanProgress(
                            isScanning = false,
                            scannedCount = discovery.scannedCount,
                            totalCount = discovery.totalCount,
                            cleanCount = discovery.discoveredHits.size,
                            currentIp = "",
                            results = discovery.discoveredHits,
                        )
                    }

                    strategies.firstOrNull()?.let { top ->
                        _connectionStage.value = ConnectionStage.SelectingBestRoute(
                            cleanFound = top.discoveredCleanIps,
                            tunnels = top.settings.multiConnectionCount,
                            bestLatencyMs = top.scoreMs,
                        )
                        val dpiInfo = discovery.optimalDpiProfile?.let {
                            " | DPI=${it.shortLabel()} (${it.latencyMs}ms)"
                        }.orEmpty()
                        TunnelStateHolder.appendLog(
                            LogLevel.TUNNEL,
                            "Auto Mode [Pool B R$round] ready: ${top.name} | CleanIPs=${top.discoveredCleanIps} | BestPing=${top.scoreMs}ms$dpiInfo | LatMult=${top.settings.networkLatencyMultiplier}x",
                        )
                    }

                    val poolBRace = resolveCountryRaceIfReady(maxWaitMs = 1_200L)
                    val poolBRankedRegions = buildList {
                        if (preferredRegion.isNotBlank() && poolBRace?.resultsByRegion?.get(preferredRegion)?.reachable == true) {
                            add(preferredRegion)
                        }
                        poolBRace?.rankedReachableRegions?.forEach { r -> if (r !in this) add(r) }
                    }
                    val poolBVerifiedIps = poolBRace?.verifiedReachableServerIps.orEmpty()

                    val baseAttemptTimeoutMs = netReport.recommendedAttemptTimeoutMs.coerceIn(11_000L, 16_000L)
                    for ((index, strategy) in strategies.withIndex()) {
                        if (!isActive || userCancelledConnect) return@launch
                        val isLastStrategy = index == strategies.lastIndex

                        val regionAttempts = when {
                            isDoubleHop -> listOf(explicitUserRegion)
                            explicitUserRegion.isNotBlank() && index == 0 -> listOf(explicitUserRegion, "")
                            else -> listOf("")
                        }

                        for ((regIdx, targetRegion) in regionAttempts.withIndex()) {
                            if (!isActive || userCancelledConnect) return@launch
                            val isFinalInRound = isLastStrategy && regIdx == regionAttempts.lastIndex
                            val attemptSettings = strategy.settings.copy(
                                egressRegion = targetRegion,
                                networkLatencyMultiplier = AutoModeOptimizer.MAX_LATENCY_MULTIPLIER,
                            )
                            val regionLogLabel = when {
                                currentSettings.psiphonInPsiphonEnabled -> "Hop1=AUTO -> Hop2=${targetRegion.ifBlank { "AUTO" }}"
                                currentSettings.psiphonCloudflareEnabled -> "Hop1=AUTO -> CF"
                                else -> "Country=${targetRegion.ifBlank { "ANY" }}"
                            }
                            val regionTag = if (isDoubleHop) "Hop1:AUTO" else targetRegion.ifBlank { "ANY" }

                            if (regIdx > 0 && explicitUserRegion.isNotBlank() && !isDoubleHop) {
                                _connectionStage.value = ConnectionStage.SwitchingCountry(explicitUserRegion)
                            }
                            _connectionStage.value = ConnectionStage.ConnectingRegion(
                                regionCode = if (isDoubleHop) "" else targetRegion,
                                tunnels = attemptSettings.multiConnectionCount,
                                ipCount = attemptSettings.parsedCleanFrontingIps().size,
                            )

                            TunnelStateHolder.appendLog(
                                LogLevel.INFO,
                                "Auto Mode [R$round • ${index + 1}/${strategies.size}]: ${strategy.name} | $regionLogLabel (${strategy.scoreMs}ms)",
                            )
                            TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                            launchVpnWithSettings(
                                ctx = ctx,
                                effectiveSettings = attemptSettings,
                                autoStrategyTag = "R$round:${strategy.name} [$regionTag]",
                                prioritizedRegions = poolBRankedRegions,
                                prioritizedServerIps = poolBVerifiedIps,
                            )

                            val attemptTimeoutMs = when {
                                isFinalInRound -> baseAttemptTimeoutMs + 4_000L
                                targetRegion.isNotBlank() && !isDoubleHop -> (baseAttemptTimeoutMs - 1_000L).coerceAtLeast(13_000L)
                                else -> baseAttemptTimeoutMs
                            }

                            when (awaitAutoAttemptOutcome(timeoutMs = attemptTimeoutMs)) {
                                AutoAttemptOutcome.CONNECTED -> {
                                    lastConnectedFromCache = false
                                    val actualRegion = telemetry.value.connectedRegion.trim().uppercase()
                                        .ifBlank { targetRegion }
                                    val winningCache = CachedAutoStrategy.fromSettings(
                                        name = strategy.name,
                                        s = attemptSettings,
                                        connectedRegion = actualRegion,
                                    )
                                    val winningScannedIps = (
                                        attemptSettings.parsedCleanFrontingIps() +
                                            discovery.discoveredHits.map { it.ip }
                                        ).distinct()
                                    viewModelScope.launch(Dispatchers.IO) {
                                        settingsRepository.saveLastSuccessfulAutoStrategy(winningCache)
                                        settingsRepository.syncWinningAutoStrategyToSettings(winningCache)
                                        if (winningScannedIps.isNotEmpty()) {
                                            val totalSaved = settingsRepository.recordSuccessfulScannedIps(
                                                winningIps = winningScannedIps,
                                                provider = FrontingCdnProvider.AKAMAI,
                                                syncFrontingEnabled = attemptSettings.ipFrontingEnabled,
                                            )
                                            TunnelStateHolder.appendLog(
                                                LogLevel.TUNNEL,
                                                "Auto Mode: saved ${winningScannedIps.size} scanned winning IPs to memory (${totalSaved.size} total stored for future connections).",
                                            )
                                        }
                                    }
                                    _connectionStage.value = ConnectionStage.Connected(
                                        regionCode = actualRegion,
                                        tunnels = attemptSettings.multiConnectionCount,
                                        fromCache = false,
                                        hop1Region = telemetry.value.hop1Region.trim().uppercase(),
                                    )
                                    TunnelStateHolder.appendLog(
                                        LogLevel.TUNNEL,
                                        "Auto Mode: connected & cached on Round $round (${strategy.name} | Country=${actualRegion.ifBlank { "AUTO" }}).",
                                    )
                                    return@launch
                                }
                                AutoAttemptOutcome.CANCELLED -> {
                                    return@launch
                                }
                                AutoAttemptOutcome.FAILED_OR_TIMEOUT -> {
                                    if (targetRegion.isNotBlank() && !isDoubleHop) {
                                        TunnelStateHolder.appendLog(
                                            LogLevel.INFO,
                                            "Auto Mode: country $targetRegion unavailable; switching immediately to fastest country…",
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // All strategies in this round failed — NEVER stop, but cool down gracefully so the
                    // mobile carrier rate-limiter resets instead of escalating to 100% packet loss.
                    AutoModeOptimizer.clearPrescanCache()
                    round++
                    val isThrottled = netReport.grade == NetworkQualityGrade.POOR || netReport.packetLossPercent >= 60
                    val cooldownMs = when {
                        round <= 2 -> if (isThrottled) 1_500L else 900L
                        round == 3 -> if (isThrottled) 2_500L else 1_500L
                        else -> if (isThrottled) 4_500L else 2_500L
                    }
                    _connectionStage.value = ConnectionStage.Retrying(
                        round = round,
                        reason = if (isThrottled) "Carrier throttle cooldown (${cooldownMs / 1000}s)" else "",
                    )
                    if (isThrottled) {
                        TunnelStateHolder.appendLog(
                            LogLevel.WARN,
                            "Auto Mode: carrier throttle detected (Loss=${netReport.packetLossPercent}%); cooling down ${cooldownMs / 1000}s before Round $round (tip: Wi-Fi or 30s Airplane Mode resets mobile IP)…",
                        )
                    } else {
                        TunnelStateHolder.appendLog(
                            LogLevel.WARN,
                            "Auto Mode: Round ${round - 1} missed — cooling down ${cooldownMs / 1000}s before Round $round…",
                        )
                    }
                    delay(cooldownMs)
                } catch (_: CancellationException) {
                    return@launch
                } catch (e: Exception) {
                    AutoModeOptimizer.clearPrescanCache()
                    round++
                    _connectionStage.value = ConnectionStage.Retrying(
                        round = round,
                        reason = e.message.orEmpty(),
                    )
                    TunnelStateHolder.appendLog(
                        LogLevel.WARN,
                        "Auto Mode encountered error (${e.message}); retrying automatically (Round $round)…",
                    )
                    delay(600L)
                } finally {
                    netAssessDeferred?.cancel()
                    liveCachedHitsDeferred?.cancel()
                    freshScoutDeferred?.cancel()
                    countryRaceDeferred?.cancel()
                }
            }
        }
    }

    private enum class AutoAttemptOutcome {
        CONNECTED,
        CANCELLED,
        FAILED_OR_TIMEOUT,
    }

    private suspend fun awaitAutoAttemptOutcome(timeoutMs: Long): AutoAttemptOutcome {
        var waitedMs = 0L
        var hop2BonusUsed = false
        var stage1BonusUsed = false
        var stage2BonusUsed = false
        var effectiveTimeout = timeoutMs
        val stepMs = 25L
        while (kotlin.coroutines.coroutineContext.isActive &&
            (effectiveTimeout == Long.MAX_VALUE || waitedMs < effectiveTimeout)
        ) {
            delay(stepMs)
            if (userCancelledConnect) return AutoAttemptOutcome.CANCELLED
            waitedMs += stepMs
            val snap = telemetry.value
            // Protect live connecting handshakes so we NEVER kill a tunnel right before it finishes!
            if (snap.handshakeProgress >= 1 && !stage1BonusUsed && effectiveTimeout != Long.MAX_VALUE) {
                stage1BonusUsed = true
                effectiveTimeout = maxOf(effectiveTimeout, waitedMs + 12_000L)
            }
            if (snap.handshakeProgress >= 2 && !stage2BonusUsed && effectiveTimeout != Long.MAX_VALUE) {
                stage2BonusUsed = true
                effectiveTimeout = maxOf(effectiveTimeout, waitedMs + 14_000L)
            }
            // Fast fail-over in Auto Mode if completely silent after 8.5s (no handshake progress at all)
            // while live handshakes (handshakeProgress >= 1) keep full +12s/+14s protection.
            if (waitedMs >= 8_500L && snap.handshakeProgress == 0 && !snap.hop2Connecting && effectiveTimeout != Long.MAX_VALUE) {
                return AutoAttemptOutcome.FAILED_OR_TIMEOUT
            }
            // When Hop 1 succeeds and Hop 2 starts chaining in Psiphon-in-Psiphon mode, grant Hop 2 a full 18s window
            if (snap.hop2Connecting && !hop2BonusUsed && effectiveTimeout != Long.MAX_VALUE) {
                hop2BonusUsed = true
                effectiveTimeout = waitedMs + 18_000L
            }
            when (snap.status) {
                TunnelStatus.CONNECTED -> return AutoAttemptOutcome.CONNECTED
                TunnelStatus.DISCONNECTED, TunnelStatus.STOPPING -> {
                    if (userCancelledConnect) return AutoAttemptOutcome.CANCELLED
                    // Allow 1.2s settle window for ACTION_START restart transitions before treating as exit
                    if (waitedMs >= 1_200L) return AutoAttemptOutcome.FAILED_OR_TIMEOUT
                }
                TunnelStatus.ERROR -> return AutoAttemptOutcome.FAILED_OR_TIMEOUT
                else -> Unit
            }
        }
        return if (kotlin.coroutines.coroutineContext.isActive && !userCancelledConnect) {
            AutoAttemptOutcome.FAILED_OR_TIMEOUT
        } else {
            AutoAttemptOutcome.CANCELLED
        }
    }

    private suspend fun launchVpnWithSettings(
        ctx: Application,
        effectiveSettings: PhoenixSettings,
        autoStrategyTag: String?,
        prioritizedRegions: List<String> = emptyList(),
        prioritizedServerIps: List<String> = emptyList(),
        forceDpiMultiRace: Boolean = false,
    ) {
        // In MTProto Direct Mode (No Psiphon), skip Psiphon config/entries generation completely for instant startup
        val (bootstrap, ipcPaths, hop2IpcPaths) = if (effectiveSettings.isMtprotoDirectMode) {
            Triple(
                _bootstrapStatus.value,
                com.example.vpn.IpcPayloadPaths(configFilePath = "", serverEntriesFilePath = ""),
                null,
            )
        } else {
            kotlinx.coroutines.coroutineScope {
                val bootstrapDef = async(Dispatchers.Default) {
                    PsiphonConfigBuilder.analyzeBootstrapReadiness(ctx, effectiveSettings)
                }
                val configDef = async(Dispatchers.Default) {
                    PsiphonConfigBuilder.buildConfigJson(ctx, effectiveSettings)
                }
                val entriesDef = async(Dispatchers.Default) {
                    PsiphonConfigBuilder.resolveEffectiveServerEntries(
                        context = ctx,
                        settings = effectiveSettings,
                        prioritizedRegions = prioritizedRegions,
                        prioritizedServerIps = prioritizedServerIps,
                    )
                }
                val hop2Def = if (effectiveSettings.psiphonInPsiphonEnabled) {
                    async(Dispatchers.Default) {
                        val userSocks = effectiveSettings.localSocksPort.takeIf { it in 1024..65535 } ?: 23080
                        val userHttp = effectiveSettings.localHttpPort.takeIf { it in 1024..65535 && it != userSocks } ?: (userSocks + 1)
                        val (_, hop1Http) = PsiphonConfigBuilder.resolveHop1InternalPorts(userSocks, userHttp)
                        val h2Config = PsiphonConfigBuilder.buildHop2ConfigJson(ctx, effectiveSettings, hop1Http)
                        val h2Entries = PsiphonConfigBuilder.resolveRawUnfrontedServerEntries(ctx, effectiveSettings)
                        PsiphonConfigBuilder.writeHop2IpcPayloadFiles(ctx, h2Config, h2Entries)
                    }
                } else {
                    null
                }
                val paths = PsiphonConfigBuilder.writeIpcPayloadFiles(
                    context = ctx,
                    configJson = configDef.await(),
                    serverEntries = entriesDef.await(),
                )
                Triple(bootstrapDef.await(), paths, hop2Def?.await())
            }
        }
        _bootstrapStatus.value = bootstrap

        val frontingSummary = buildString {
            if (!autoStrategyTag.isNullOrBlank()) {
                append("AutoMode=").append(autoStrategyTag).append(" | ")
            }
            val cleanIpCount = effectiveSettings.parsedCleanFrontingIps().size
            if (effectiveSettings.domainFrontingEnabled && effectiveSettings.ipFrontingEnabled) {
                append("Fronting=Domain+IP(${effectiveSettings.frontingCdnProvider.label}")
                if (cleanIpCount > 0) append(":${cleanIpCount}IPs")
                append(")")
            } else if (effectiveSettings.domainFrontingEnabled) {
                val sni = if (effectiveSettings.frontingEmptySni) "EMPTY_SNI" else effectiveSettings.frontingSniDomain
                append("Fronting=Domain(${effectiveSettings.frontingCdnProvider.label}:$sni)")
            } else if (effectiveSettings.ipFrontingEnabled) {
                append("Fronting=IP(${if (cleanIpCount > 0) "${cleanIpCount}IPs" else "AUTO"})")
            } else {
                append("Fronting=OFF")
            }
            if (effectiveSettings.multiConnectionEnabled) {
                append(" MultiConn=${effectiveSettings.multiConnectionCount}x")
            }
            if (effectiveSettings.muxEnabled) {
                append(" MUX=${effectiveSettings.muxConcurrency}x")
            }
            if (effectiveSettings.dpiEvasionMode != DpiEvasionMode.OFF) {
                append(" DPI=${effectiveSettings.dpiEvasionMode.name}")
            }
            if (effectiveSettings.psiphonInPsiphonEnabled) {
                append(" PsiphonInPsiphon=ON")
            }
            if (effectiveSettings.psiphonCloudflareEnabled) {
                append(" Psiphon+CF=ON")
            }
        }

        val attemptId = attemptIdCounter.incrementAndGet()
        activeAttemptId = attemptId

        val intent = Intent(ctx, PhoenixVpnService::class.java).apply {
            action = PhoenixVpnService.ACTION_START
            putExtra(PhoenixVpnIpc.EXTRA_CONFIG_FILE_PATH, ipcPaths.configFilePath)
            putExtra(PhoenixVpnIpc.EXTRA_SERVER_ENTRIES_FILE_PATH, ipcPaths.serverEntriesFilePath)
            putExtra(PhoenixVpnIpc.EXTRA_HAS_BOOTSTRAP_SERVERS, bootstrap.isReady)
            putExtra(PhoenixVpnIpc.EXTRA_PER_APP_MODE, effectiveSettings.perAppMode.name)
            putStringArrayListExtra(
                PhoenixVpnIpc.EXTRA_SELECTED_PACKAGES,
                ArrayList(effectiveSettings.selectedPackages),
            )
            putExtra(PhoenixVpnIpc.EXTRA_LAN_PROXY_ENABLED, effectiveSettings.lanProxyEnabled)
            putExtra(PhoenixVpnIpc.EXTRA_SOCKS_PORT, effectiveSettings.localSocksPort)
            putExtra(PhoenixVpnIpc.EXTRA_HTTP_PORT, effectiveSettings.localHttpPort)
            putExtra(PhoenixVpnIpc.EXTRA_EGRESS_REGION, effectiveSettings.egressRegion)
            putExtra(PhoenixVpnIpc.EXTRA_UPSTREAM_ENABLED, effectiveSettings.upstreamProxyEnabled)
            putExtra(PhoenixVpnIpc.EXTRA_UPSTREAM_PROTOCOL, effectiveSettings.upstreamProtocol.name)
            putExtra(PhoenixVpnIpc.EXTRA_UPSTREAM_HOST, effectiveSettings.upstreamHost)
            putExtra(PhoenixVpnIpc.EXTRA_UPSTREAM_PORT, effectiveSettings.upstreamPort)
            putExtra(PhoenixVpnIpc.EXTRA_UPSTREAM_SECRET, effectiveSettings.upstreamSecret)
            putExtra(PhoenixVpnIpc.EXTRA_MTPROTO_ROUTING_MODE, effectiveSettings.mtprotoRoutingMode.key)
            putExtra(PhoenixVpnIpc.EXTRA_CUSTOM_DNS_ENABLED, effectiveSettings.customDnsEnabled)
            putStringArrayListExtra(
                PhoenixVpnIpc.EXTRA_CUSTOM_DNS_SERVERS,
                ArrayList(effectiveSettings.parsedCustomDnsServers()),
            )
            putExtra(PhoenixVpnIpc.EXTRA_PSIPHON_IN_PSIPHON, effectiveSettings.psiphonInPsiphonEnabled)
            if (hop2IpcPaths != null) {
                putExtra(PhoenixVpnIpc.EXTRA_HOP2_CONFIG_FILE_PATH, hop2IpcPaths.configFilePath)
                putExtra(PhoenixVpnIpc.EXTRA_HOP2_ENTRIES_FILE_PATH, hop2IpcPaths.serverEntriesFilePath)
            }
            putExtra(PhoenixVpnIpc.EXTRA_PSIPHON_CLOUDFLARE, effectiveSettings.psiphonCloudflareEnabled)
            putExtra(PhoenixVpnIpc.EXTRA_CF_WORKER_URL, effectiveSettings.cfWorkerUrl)
            putExtra(PhoenixVpnIpc.EXTRA_CF_WORKER_SECRET, effectiveSettings.cfWorkerSecret)
            putExtra(PhoenixVpnIpc.EXTRA_CF_CLEAN_IP, effectiveSettings.cfCleanIp)
            putExtra(PhoenixVpnIpc.EXTRA_CF_PROXYIP_DOMAIN, effectiveSettings.cfProxyIpDomain)
            putExtra(PhoenixVpnIpc.EXTRA_CF_SELECTED_COUNTRY, effectiveSettings.cfSelectedCountry)
            putExtra(PhoenixVpnIpc.EXTRA_CF_SELECTED_PROXY_IP, effectiveSettings.cfSelectedProxyIp)
            putExtra(PhoenixVpnIpc.EXTRA_CF_NAT64_PRESET, effectiveSettings.cfNat64Preset.key)
            putExtra(PhoenixVpnIpc.EXTRA_MUX_ENABLED, effectiveSettings.muxEnabled)
            putExtra(PhoenixVpnIpc.EXTRA_MUX_CONCURRENCY, effectiveSettings.muxConcurrency)
            putExtra(PhoenixVpnIpc.EXTRA_DPI_EVASION_MODE, effectiveSettings.dpiEvasionMode.key)
            putExtra(PhoenixVpnIpc.EXTRA_DPI_FRAGMENT_SIZE, effectiveSettings.dpiFragmentSize)
            putExtra(PhoenixVpnIpc.EXTRA_DPI_JITTER_MS, effectiveSettings.dpiFragmentJitterMs)
            val hasActiveCustomDns = effectiveSettings.customDnsEnabled && effectiveSettings.parsedCustomDnsServers().isNotEmpty()
            putExtra(
                PhoenixVpnIpc.EXTRA_DPI_MULTI_RACE,
                forceDpiMultiRace || (autoStrategyTag != null && (effectiveSettings.dpiEvasionMode != DpiEvasionMode.OFF || hasActiveCustomDns)),
            )
            putExtra(
                PhoenixVpnIpc.EXTRA_NOTIFICATION_FLAG_ICON,
                effectiveSettings.notificationFlagIconEnabled,
            )
            putExtra(PhoenixVpnIpc.EXTRA_FRONTING_SUMMARY, frontingSummary)
            putExtra(PhoenixVpnIpc.EXTRA_ATTEMPT_ID, attemptId)
        }
        withContext(Dispatchers.Main) {
            ContextCompat.startForegroundService(ctx, intent)
        }
    }

    fun stopVpnService() {
        // When Ghost Mode is enabled and Psiphon is already CONNECTED, turning Off pauses ONLY
        // the Android VPN interface while keeping the live Psiphon core alive in standby.
        if (settings.value.ghostModeEnabled && telemetry.value.status == TunnelStatus.CONNECTED) {
            pauseVpnForGhostMode()
            return
        }
        killVpnServer()
    }

    fun pauseVpnForGhostMode() {
        val ctx = getApplication<Application>()
        val intent = Intent(ctx, PhoenixVpnService::class.java).apply {
            action = PhoenixVpnService.ACTION_PAUSE_VPN
        }
        ctx.startService(intent)
    }

    fun resumeFromGhostMode() {
        connectStartedAtMs.set(SystemClock.elapsedRealtime())
        dismissConnectTimingBanner()
        val ctx = getApplication<Application>()
        val intent = Intent(ctx, PhoenixVpnService::class.java).apply {
            action = PhoenixVpnService.ACTION_RESUME_VPN
        }
        ctx.startService(intent)
        // Safety fallback: if Android reclaimed the background service while in Ghost Standby, start cleanly
        viewModelScope.launch {
            delay(1_200L)
            val st = telemetry.value.status
            if (st == TunnelStatus.DISCONNECTED || st == TunnelStatus.ERROR) {
                startVpnService()
            }
        }
    }

    fun killVpnServer() {
        userCancelledConnect = true
        connectStartedAtMs.set(0L)
        dismissConnectTimingBanner()
        val wasAutoProbing = autoConnectJob?.isActive == true
        errorRecoveryJob?.cancel()
        errorRecoveryJob = null
        autoConnectJob?.cancel()
        autoConnectJob = null
        countryRaceJob?.cancel()
        countryRaceJob = null
        _countryRaceState.update { it.copy(isTesting = false) }
        realDelayJob?.cancel()
        realDelayJob = null
        _realDelayState.value = RealDelayState.Idle
        if (wasAutoProbing && telemetry.value.status == TunnelStatus.CONNECTING) {
            TunnelStateHolder.updateStatus(TunnelStatus.DISCONNECTED)
            _connectionStage.value = ConnectionStage.Idle
        } else {
            _connectionStage.value = ConnectionStage.Disconnecting
        }
        val ctx = getApplication<Application>()
        val intent = Intent(ctx, PhoenixVpnService::class.java).apply {
            action = PhoenixVpnService.ACTION_KILL_SERVER
        }
        ctx.startService(intent)
    }

    fun testRealDelay() {
        val state = telemetry.value
        val coreAlive = state.status == TunnelStatus.CONNECTED || state.status == TunnelStatus.GHOST_STANDBY
        if (!coreAlive) {
            _realDelayState.value = RealDelayState.Failure("Not connected")
            return
        }
        realDelayJob?.cancel()
        val currentSettings = settings.value
        val httpPort = state.activeHttpPort.takeIf { it > 0 } ?: currentSettings.localHttpPort
        val socksPort = state.activeSocksPort.takeIf { it > 0 } ?: currentSettings.localSocksPort
        val targetHost = currentSettings.realDelayHost.trim().ifBlank { "google.com" }
        realDelayJob = viewModelScope.launch {
            _realDelayState.value = RealDelayState.Testing
            val result = NetworkUtils.measureRealTunnelDelay(
                httpPort = httpPort,
                socksPort = socksPort,
                targetHost = targetHost,
            )
            _realDelayState.value = when (result) {
                is ProxyTestResult.Reachable -> {
                    TunnelStateHolder.appendLog(LogLevel.TUNNEL, "Real Delay ($targetHost): ${result.latencyMs} ms")
                    RealDelayState.Success(result.latencyMs)
                }
                is ProxyTestResult.Unreachable -> {
                    TunnelStateHolder.appendLog(LogLevel.WARN, "Real Delay ($targetHost) failed: ${result.reason}")
                    RealDelayState.Failure(result.reason)
                }
            }
        }
    }

    fun reconnectVpnService() {
        if (settings.value.autoModeEnabled) {
            // Reconnect explicitly triggers a fresh Akamai multi-thread discovery rather than repeating a stalled route
            startVpnService(bypassAutoCache = true)
            return
        }
        connectStartedAtMs.set(SystemClock.elapsedRealtime())
        dismissConnectTimingBanner()
        val ctx = getApplication<Application>()
        val intent = Intent(ctx, PhoenixVpnService::class.java).apply {
            action = PhoenixVpnService.ACTION_RECONNECT
        }
        ctx.startService(intent)
    }

    private fun isTunnelActiveOrBusy(): Boolean {
        val st = telemetry.value.status
        return st == TunnelStatus.CONNECTED ||
            st == TunnelStatus.CONNECTING ||
            st == TunnelStatus.WAITING_FOR_NETWORK ||
            st == TunnelStatus.GHOST_STANDBY ||
            autoConnectJob?.isActive == true
    }

    private suspend fun restartTunnelCleanlyAfterOptionChange(updatedSettings: PhoenixSettings) {
        if (!isTunnelActiveOrBusy()) return
        TunnelStateHolder.appendLog(LogLevel.INFO, "Option updated — stopping Psiphon and reconnecting…")
        killVpnServer()
        delay(550L)
        startVpnService(bypassAutoCache = false, overrideSettings = updatedSettings)
    }

    fun setAutoModeEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val deviceMax = if (enabled) {
                AutoModeOptimizer.detectDeviceProfile(getApplication()).maxParallelTunnels
            } else {
                null
            }
            settingsRepository.setAutoModeEnabled(enabled, deviceMax)
            val updated = settingsRepository.settingsFlow.first()
            restartTunnelCleanlyAfterOptionChange(updated)
        }
    }

    fun setGhostModeEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setGhostModeEnabled(enabled)
            if (!enabled && telemetry.value.status == TunnelStatus.GHOST_STANDBY) {
                killVpnServer()
            }
        }
    }

    fun setPsiphonInPsiphonEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setPsiphonInPsiphonEnabled(enabled)
            TunnelStateHolder.appendLog(
                LogLevel.INFO,
                if (enabled) "Psiphon-in-Psiphon (Country Lock on Hop 2) enabled." else "Psiphon-in-Psiphon disabled.",
            )
        }
    }

    fun setPsiphonCloudflareEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setPsiphonCloudflareEnabled(enabled)
        }
    }

    fun updateCloudflareWorkerSettings(
        workerUrl: String,
        workerSecret: String,
        cleanIp: String,
        proxyIpDomain: String,
        nat64Preset: Nat64Preset,
    ) {
        viewModelScope.launch {
            settingsRepository.updateCloudflareWorkerSettings(
                workerUrl = workerUrl,
                cleanIp = cleanIp,
                proxyIpDomain = proxyIpDomain,
                workerSecret = workerSecret,
                nat64Preset = nat64Preset,
            )
            TunnelStateHolder.appendLog(
                LogLevel.INFO,
                "Saved CloudFlare Worker settings (URL=${workerUrl.trim().ifBlank { "not set" }}, NAT64=${nat64Preset.label}, Secret=${if (workerSecret.isBlank()) "none" else "set"}).",
            )
        }
    }

    fun scanCloudflareProxyIps(
        proxyDomainOverride: String? = null,
    ) {
        cfProxyScanJob?.cancel()
        val s = settings.value
        val pDomain = (proxyDomainOverride ?: s.cfProxyIpDomain).trim()
            .ifBlank { CloudflareWorkerBridge.DEFAULT_PROXYIP_DOMAIN }

        cfProxyScanJob = viewModelScope.launch(Dispatchers.IO) {
            _cfProxyScanState.value = CfProxyScanState.Scanning
            settingsRepository.updateCloudflareWorkerSettings(
                workerUrl = s.cfWorkerUrl,
                cleanIp = s.cfCleanIp,
                proxyIpDomain = pDomain,
                workerSecret = s.cfWorkerSecret,
                nat64Preset = s.cfNat64Preset,
            )
            val state = telemetry.value
            val isAlive = state.status == TunnelStatus.CONNECTED || state.status == TunnelStatus.GHOST_STANDBY
            val activeSocks = if (isAlive) state.activeSocksPort.takeIf { it > 0 } else null
            val directNet = if (activeSocks == null) NetworkUtils.findDirectPhysicalNetwork(getApplication()) else null

            TunnelStateHolder.appendLog(
                LogLevel.INFO,
                "[ProxyIP] Resolving $pDomain via Cloudflare+Google DoH & api.ip.sb (${if (activeSocks != null) "via tunnel" else "direct"})…",
            )
            try {
                val groups = CloudflareWorkerBridge.fetchCategorizedProxyIps(
                    proxyIpDomain = pDomain,
                    socksPort = activeSocks,
                    directNetwork = directNet,
                )
                if (groups.isEmpty()) {
                    _cfProxyScanState.value = CfProxyScanState.Failure("No ProxyIPs returned from DoH")
                    TunnelStateHolder.appendLog(LogLevel.WARN, "[ProxyIP] No A-record IPs resolved for $pDomain.")
                } else {
                    val json = CloudflareProxyCountryGroup.toJsonListString(groups)
                    settingsRepository.saveCfCachedProxyGroupsJson(json)
                    val total = groups.sumOf { it.proxies.size }
                    _cfProxyScanState.value = CfProxyScanState.Success(totalIps = total, countryCount = groups.size)
                    TunnelStateHolder.appendLog(
                        LogLevel.TUNNEL,
                        "[ProxyIP] Categorized $total IPs across ${groups.size} countries (DoH + api.ip.sb).",
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                _cfProxyScanState.value = CfProxyScanState.Failure(msg)
                TunnelStateHolder.appendLog(LogLevel.WARN, "[ProxyIP] DoH/GeoIP scan failed: $msg")
            }
        }
    }

    fun pingCfCountryIps(regionCode: String) {
        val targetKey = regionCode.trim()
        if (targetKey.isBlank()) return
        cfProxyScanJob?.cancel()
        cfProxyScanJob = viewModelScope.launch(Dispatchers.IO) {
            val currentGroups = settings.value.parsedCfProxyGroups()
            val idx = currentGroups.indexOfFirst {
                it.regionCode.equals(targetKey, ignoreCase = true) ||
                    it.countryLabel.equals(targetKey, ignoreCase = true)
            }
            if (idx < 0) return@launch
            val group = currentGroups[idx]
            val countryDisplay = EgressRegions.findByCode(group.regionCode.ifBlank { group.countryLabel }).nameEn

            _cfProxyScanState.value = CfProxyScanState.PingingCountry(targetKey)
            val state = telemetry.value
            val isAlive = state.status == TunnelStatus.CONNECTED || state.status == TunnelStatus.GHOST_STANDBY
            val activeSocks = if (isAlive) state.activeSocksPort.takeIf { it > 0 } else null
            val directNet = if (activeSocks == null) NetworkUtils.findDirectPhysicalNetwork(getApplication()) else null

            TunnelStateHolder.appendLog(
                LogLevel.INFO,
                "[ProxyIP] TCP-443 pinging ${group.proxies.size} IPs in $countryDisplay (1200ms timeout)…",
            )
            try {
                val (sortedIps, rawPings) = CloudflareWorkerBridge.pingCountryIps(
                    ips = group.proxies,
                    socksPort = activeSocks,
                    directNetwork = directNet,
                )
                val nullablePings: Map<String, Int?> = rawPings.mapValues { (_, ms) -> if (ms >= 0) ms else null }
                val updatedGroup = group.copy(proxies = sortedIps, ipPings = nullablePings)
                val updatedGroups = currentGroups.toMutableList().apply { set(idx, updatedGroup) }
                settingsRepository.saveCfCachedProxyGroupsJson(
                    CloudflareProxyCountryGroup.toJsonListString(updatedGroups),
                )
                val reachable = nullablePings.values.count { it != null }
                val best = updatedGroup.bestPingMs()
                _cfProxyScanState.value = CfProxyScanState.Success(
                    totalIps = updatedGroups.sumOf { it.proxies.size },
                    countryCount = updatedGroups.size,
                )
                TunnelStateHolder.appendLog(
                    LogLevel.TUNNEL,
                    "[ProxyIP] $countryDisplay TCP-443 ping complete: $reachable/${sortedIps.size} reachable" +
                        if (best != null) " (fastest ${best}ms)." else ".",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _cfProxyScanState.value = CfProxyScanState.Failure(e.message ?: "Ping failed")
            }
        }
    }

    fun setCfSelectedCountry(country: String, selectedProxyIp: String = "") {
        val clean = country.trim()
        val cleanIp = selectedProxyIp.trim()
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepository.setCfSelectedCountry(clean, cleanIp)
            val updated = settingsRepository.settingsFlow.first()
            restartTunnelCleanlyAfterOptionChange(updated)
        }
    }

    fun updateDpiEvasionSettings(
        mode: DpiEvasionMode,
        fragmentSize: Int,
        jitterMs: Int,
        autoTlsRotate: Boolean,
    ) {
        viewModelScope.launch {
            settingsRepository.updateDpiEvasionSettings(mode, fragmentSize, jitterMs, autoTlsRotate)
            TunnelStateHolder.appendLog(
                LogLevel.INFO,
                "Anti-DPI updated: Mode=${mode.name}, Frag=${fragmentSize}B, Jitter=${jitterMs}ms, AutoTlsRotate=$autoTlsRotate.",
            )
        }
    }

    fun updateRealDelayHost(host: String) {
        val clean = host.trim().ifBlank { "google.com" }
        viewModelScope.launch {
            settingsRepository.setRealDelayHost(clean)
            TunnelStateHolder.appendLog(LogLevel.INFO, "Real Delay target updated: $clean")
        }
    }

    fun setWavingFlagBackgroundEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setWavingFlagBackgroundEnabled(enabled)
        }
    }

    fun setNotificationFlagIconEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setNotificationFlagIconEnabled(enabled)
            if (isTunnelActiveOrBusy()) {
                val ctx = getApplication<Application>()
                val intent = Intent(ctx, PhoenixVpnService::class.java).apply {
                    action = PhoenixVpnService.ACTION_UPDATE_NOTIFICATION_ICON
                    putExtra(PhoenixVpnIpc.EXTRA_NOTIFICATION_FLAG_ICON, enabled)
                }
                ctx.startService(intent)
            }
        }
    }

    fun updateMuxSettings(enabled: Boolean, concurrency: Int) {
        val safeConcurrency = concurrency.coerceIn(2, 32)
        viewModelScope.launch {
            settingsRepository.updateMuxSettings(enabled, safeConcurrency)
            TunnelStateHolder.appendLog(
                LogLevel.INFO,
                if (enabled) "MUX enabled (${safeConcurrency}x warm multiplexed lanes + persistent DNS mux)." else "MUX disabled.",
            )
        }
    }

    fun setIpScanConcurrency(concurrency: Int) {
        val safe = concurrency.coerceIn(20, 1000)
        viewModelScope.launch {
            settingsRepository.setIpScanConcurrency(safe)
            AutoModeOptimizer.prewarmPools(getApplication(), safe.coerceAtMost(200))
        }
    }

    fun setIpScanTimeoutMs(timeoutMs: Int) {
        val safe = timeoutMs.coerceIn(0, 10_000)
        viewModelScope.launch {
            settingsRepository.setIpScanTimeoutMs(safe)
        }
    }

    fun resetIpScanDefaults() {
        viewModelScope.launch {
            settingsRepository.resetIpScanDefaults()
            AutoModeOptimizer.prewarmPools(getApplication(), 200)
        }
    }

    fun setLanguagePreference(pref: LanguagePreference) {
        viewModelScope.launch { settingsRepository.setLanguagePreference(pref) }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settingsRepository.setThemeMode(mode) }
    }

    fun toggleDarkLightFromHeader(isCurrentlyDark: Boolean) {
        val target = if (isCurrentlyDark) ThemeMode.LIGHT else ThemeMode.DARK
        viewModelScope.launch { settingsRepository.setThemeMode(target) }
    }

    fun setColorPalette(palette: PhoenixColorPalette) {
        viewModelScope.launch { settingsRepository.setColorPalette(palette) }
    }

    fun setEgressRegion(regionCode: String) {
        val clean = regionCode.trim().uppercase()
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepository.setEgressRegion(clean)
            val updated = settingsRepository.settingsFlow.first()
            restartTunnelCleanlyAfterOptionChange(updated)
        }
    }

    fun setPerAppMode(mode: PerAppMode) {
        viewModelScope.launch { settingsRepository.setPerAppMode(mode) }
    }

    fun togglePackageSelection(packageName: String) {
        val selfPkg = getApplication<Application>().packageName
        if (packageName.trim() == selfPkg) return
        viewModelScope.launch { settingsRepository.togglePackageSelection(packageName) }
    }

    fun selectAllVisiblePackages(packages: Collection<String>) {
        val selfPkg = getApplication<Application>().packageName
        viewModelScope.launch {
            val filtered = packages.filter { it.trim() != selfPkg }
            val merged = (settings.value.selectedPackages + filtered) - selfPkg
            settingsRepository.setSelectedPackages(merged)
        }
    }

    fun clearSelectedPackages() {
        viewModelScope.launch { settingsRepository.setSelectedPackages(emptySet()) }
    }

    fun addManualPackage(packageName: String) {
        val trimmed = packageName.trim()
        val selfPkg = getApplication<Application>().packageName
        if (trimmed.isBlank() || trimmed == selfPkg) return
        viewModelScope.launch {
            settingsRepository.addManualPackage(trimmed)
            val updatedManual = settings.value.manualPackages + trimmed
            _installedApps.value = appsRepository.loadLaunchableApps(updatedManual)
        }
    }

    fun updateLanProxy(enabled: Boolean, socksPort: Int, httpPort: Int) {
        viewModelScope.launch {
            settingsRepository.updateLanProxy(enabled, socksPort, httpPort)
            refreshLanIp()
        }
    }

    fun updateUpstreamProxy(
        enabled: Boolean,
        protocol: UpstreamProxyProtocol,
        host: String,
        port: Int,
        username: String,
        password: String,
        secret: String = "",
    ) {
        _upstreamTestState.value = UpstreamTestState.Idle
        viewModelScope.launch {
            settingsRepository.updateUpstreamProxy(enabled, protocol, host, port, username, password, secret)
        }
    }

    fun updateMtprotoRoutingMode(mode: MtprotoRoutingMode) {
        viewModelScope.launch {
            settingsRepository.setMtprotoRoutingMode(mode)
        }
    }

    fun importMtprotoProxyLink(rawLink: String): ParsedMtprotoLink? {
        val parsed = MtprotoProxyUtils.parseMtprotoLink(rawLink) ?: return null
        _upstreamTestState.value = UpstreamTestState.Idle
        viewModelScope.launch {
            settingsRepository.updateUpstreamProxy(
                enabled = true,
                protocol = UpstreamProxyProtocol.MTPROTO,
                host = parsed.server,
                port = parsed.port,
                username = "",
                password = "",
                secret = parsed.secret,
            )
            val sniNote = if (parsed.fakeTlsSni.isNotBlank()) " • FakeTLS SNI=${parsed.fakeTlsSni}" else ""
            TunnelStateHolder.appendLog(
                LogLevel.INFO,
                "[MTProto] Imported proxy ${parsed.server}:${parsed.port} (${parsed.secretKind.name}$sniNote)",
            )
        }
        return parsed
    }

    fun testUpstreamProxy(
        protocol: UpstreamProxyProtocol,
        host: String,
        port: Int,
        secret: String = "",
    ) {
        viewModelScope.launch {
            _upstreamTestState.value = UpstreamTestState.Testing
            val directNet = NetworkUtils.findDirectPhysicalNetwork(getApplication())
            val result = if (protocol == UpstreamProxyProtocol.MTPROTO) {
                MtprotoProxyUtils.testMtprotoProxy(
                    host = host,
                    port = port,
                    secret = secret,
                    directNetwork = directNet,
                )
            } else {
                NetworkUtils.testProxyReachability(host, port)
            }
            _upstreamTestState.value = when (result) {
                is ProxyTestResult.Reachable -> UpstreamTestState.Success(result.latencyMs)
                is ProxyTestResult.Unreachable -> UpstreamTestState.Failure(result.reason)
            }
        }
    }

    fun startDnsHunterScan(
        targetDomainInput: String,
        customResolversInput: String = "",
    ) {
        dnsHunterJob?.cancel()
        val ctx = getApplication<Application>()
        val cur = settings.value
        val deviceHasIpv6 = NetworkUtils.hasGlobalIpv6Connectivity(ctx)
        val domains = targetDomainInput
            .split(',', ';', '\n', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { DnsHunterEngine.QUICK_AKAMAI_DOMAINS }

        dnsHunterJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val cfg = DnsHunterConfig(
                    targetDomains = domains,
                    customResolverInput = customResolversInput,
                    includeIpv6 = cur.useIpv6Enabled && deviceHasIpv6,
                    prioritizeIpv6 = cur.useIpv6Enabled && cur.prioritizeIpv6Enabled && deviceHasIpv6,
                    directNetwork = NetworkUtils.findDirectPhysicalNetwork(ctx),
                )
                TunnelStateHolder.appendLog(
                    LogLevel.INFO,
                    "[DNS Hunter] Scanning ISP & clean DNS resolvers for ${domains.joinToString(", ")}…",
                )
                DnsHunterEngine.hunt(cfg).collect { progress ->
                    _dnsHunterProgress.value = progress
                }
                val done = _dnsHunterProgress.value
                TunnelStateHolder.appendLog(
                    LogLevel.TUNNEL,
                    "[DNS Hunter] Done: ${done.cleanResolversCount} clean DNS resolvers, ${done.verifiedAkamaiIps.size} live Akamai edges verified on TLS:443.",
                )
            } catch (_: CancellationException) {
                _dnsHunterProgress.update { it.copy(isHunting = false, phase = 0) }
            } catch (e: Exception) {
                _dnsHunterProgress.update {
                    it.copy(isHunting = false, phase = 0, lastError = e.message ?: e.javaClass.simpleName)
                }
            }
        }
    }

    fun stopDnsHunterScan() {
        dnsHunterJob?.cancel()
        dnsHunterJob = null
        _dnsHunterProgress.update { it.copy(isHunting = false, phase = 0) }
    }

    fun updateCustomDns(enabled: Boolean, servers: String) {
        viewModelScope.launch {
            settingsRepository.updateCustomDns(enabled, servers)
        }
    }

    fun toggleCustomDnsResolver(ip: String) {
        viewModelScope.launch {
            settingsRepository.toggleCustomDnsResolver(ip)
            TunnelStateHolder.appendLog(LogLevel.INFO, "[DNS Hunter] Toggled custom DNS resolver: $ip")
        }
    }

    fun setDnsHunterAutoResolve(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setDnsHunterAutoResolveEnabled(enabled)
            TunnelStateHolder.appendLog(
                LogLevel.INFO,
                if (enabled) "[DNS Hunter] Auto Akamai edge harvesting from ISP DNS enabled." else "[DNS Hunter] Auto ISP DNS harvesting disabled.",
            )
        }
    }

    fun applyDnsHunterAkamaiIps(): Int {
        val prog = _dnsHunterProgress.value
        val verified = prog.verifiedAkamaiIps
        val ips = verified.map { it.ip }.distinct()
        val winningDns = prog.resolverResults
            .filter { it.hasAkamaiPath }
            .take(3)
            .map { it.ip }
        val winningSnis = prog.resolverResults
            .filter { it.hasAkamaiPath }
            .flatMap { r -> r.cleanSniHits.map { it.sni } }
            .distinct()
            .take(6)
        if (ips.isEmpty() && winningDns.isEmpty()) return 0
        viewModelScope.launch {
            if (winningDns.isNotEmpty()) {
                settingsRepository.applyDnsBridgeConfig(
                    dnsServers = winningDns,
                    winningSnis = winningSnis,
                    verifiedEdgeIps = ips,
                    useDnsDirectFronting = ips.isEmpty(),
                )
            } else {
                settingsRepository.recordSuccessfulScannedIps(
                    winningIps = ips,
                    provider = FrontingCdnProvider.AKAMAI,
                    syncFrontingEnabled = true,
                )
            }
            TunnelStateHolder.appendLog(
                LogLevel.TUNNEL,
                "[DNS Hunter] Applied ${winningDns.size} winning DNS resolvers + ${ips.size} verified Akamai edges (${winningSnis.take(3).joinToString()}).",
            )
        }
        return if (ips.isNotEmpty()) ips.size else winningDns.size
    }

    /**
     * Binds a specific DNS resolver that pinged on Akamai SNIs (+ its exact pinged SNIs and
     * any verified Akamai edges from that DNS) and immediately connects through it!
     */
    fun buildSettingsForDnsHunterResolver(resolver: com.example.data.DnsHunterResolverResult): PhoenixSettings? {
        if (!resolver.hasAkamaiPath) return null
        val prog = _dnsHunterProgress.value
        val backupDns = prog.resolverResults
            .filter { it.hasAkamaiPath && it.ip != resolver.ip }
            .take(2)
            .map { it.ip }
        val dnsList = (listOf(resolver.ip) + backupDns).distinct()
        val resolverSnis = resolver.cleanSniHits
            .sortedBy { it.dnsLatencyMs }
            .map { it.sni }
            .distinct()
            .ifEmpty { DnsHunterEngine.DEFAULT_AKAMAI_SNI_SUITE }
        val resolverIpSet = (resolver.resolvedIpv4s + resolver.resolvedIpv6s).toSet()
        val resolverEdges = prog.verifiedAkamaiIps
            .filter { it.ip in resolverIpSet }
            .map { it.ip }
            .distinct()
        val useDirectDnsBridge = resolverEdges.isEmpty()

        viewModelScope.launch {
            settingsRepository.applyDnsBridgeConfig(
                dnsServers = dnsList,
                winningSnis = resolverSnis,
                verifiedEdgeIps = resolverEdges,
                useDnsDirectFronting = useDirectDnsBridge,
            )
            TunnelStateHolder.appendLog(
                LogLevel.TUNNEL,
                "[DNS→Akamai] Connecting via ${resolver.ip} (${resolver.cleanSniCount}/${resolver.totalSnisTested} SNIs, ${resolver.latencyMs}ms) using ${resolverSnis.take(3).joinToString()}…",
            )
        }

        val base = settings.value
        return base.copy(
            autoModeEnabled = false,
            customDnsEnabled = true,
            customDnsServers = dnsList.joinToString("\n"),
            domainFrontingEnabled = true,
            ipFrontingEnabled = !useDirectDnsBridge,
            frontingCdnProvider = FrontingCdnProvider.AKAMAI,
            frontingSniDomain = resolverSnis.joinToString(","),
            frontingEmptySni = false,
            frontingCleanIp = if (useDirectDnsBridge) "" else resolverEdges.joinToString("\n"),
            multiConnectionEnabled = resolverEdges.size >= 2,
            multiConnectionCount = resolverEdges.size.coerceIn(1, 8),
            dpiEvasionMode = if (base.dpiEvasionMode == DpiEvasionMode.OFF) DpiEvasionMode.STEALTH else base.dpiEvasionMode,
            networkLatencyMultiplier = AutoModeOptimizer.MAX_LATENCY_MULTIPLIER,
            disableTimeouts = true,
        )
    }

    /**
     * Picks the top 3 fastest DNS resolvers that pinged cleanly on Akamai SNIs, binds their winning
     * Akamai SNIs + verified edges, saves to settings, and returns ready-to-connect [PhoenixSettings].
     */
    fun buildSettingsForBestDnsHunterBridge(): Pair<PhoenixSettings, Int>? {
        val prog = _dnsHunterProgress.value
        val winners = prog.resolverResults.filter { it.hasAkamaiPath }.take(3)
        if (winners.isEmpty()) return null
        val dnsList = winners.map { it.ip }.distinct()
        val winningSnis = winners
            .flatMap { it.cleanSniHits }
            .sortedBy { it.dnsLatencyMs }
            .map { it.sni }
            .distinct()
            .take(6)
            .ifEmpty { DnsHunterEngine.DEFAULT_AKAMAI_SNI_SUITE }
        val verifiedEdges = prog.verifiedAkamaiIps.map { it.ip }.distinct()
        val useDirectDnsBridge = verifiedEdges.isEmpty()

        viewModelScope.launch {
            settingsRepository.applyDnsBridgeConfig(
                dnsServers = dnsList,
                winningSnis = winningSnis,
                verifiedEdgeIps = verifiedEdges,
                useDnsDirectFronting = useDirectDnsBridge,
            )
            TunnelStateHolder.appendLog(
                LogLevel.TUNNEL,
                "[DNS→Akamai] Connecting via top ${dnsList.size} winning DNS resolvers (${dnsList.joinToString()}) + ${verifiedEdges.size} verified edges…",
            )
        }

        val base = settings.value
        val ready = base.copy(
            autoModeEnabled = false,
            customDnsEnabled = true,
            customDnsServers = dnsList.joinToString("\n"),
            domainFrontingEnabled = true,
            ipFrontingEnabled = !useDirectDnsBridge,
            frontingCdnProvider = FrontingCdnProvider.AKAMAI,
            frontingSniDomain = winningSnis.joinToString(","),
            frontingEmptySni = false,
            frontingCleanIp = if (useDirectDnsBridge) "" else verifiedEdges.joinToString("\n"),
            multiConnectionEnabled = verifiedEdges.size >= 2,
            multiConnectionCount = verifiedEdges.size.coerceIn(1, 8),
            dpiEvasionMode = if (base.dpiEvasionMode == DpiEvasionMode.OFF) DpiEvasionMode.STEALTH else base.dpiEvasionMode,
            networkLatencyMultiplier = AutoModeOptimizer.MAX_LATENCY_MULTIPLIER,
            disableTimeouts = true,
        )
        return ready to dnsList.size
    }

    fun updateFrontingSettings(
        domainFrontingEnabled: Boolean,
        ipFrontingEnabled: Boolean,
        provider: FrontingCdnProvider,
        sniDomain: String,
        emptySni: Boolean,
        meekHost: String,
        cleanIp: String,
        customCidr: String,
    ) {
        viewModelScope.launch {
            settingsRepository.updateFrontingSettings(
                domainFrontingEnabled = domainFrontingEnabled,
                ipFrontingEnabled = ipFrontingEnabled,
                provider = provider,
                sniDomain = sniDomain,
                emptySni = emptySni,
                meekHost = meekHost,
                cleanIp = cleanIp,
                customCidr = customCidr,
            )
        }
    }

    fun updateMultiConnection(enabled: Boolean, count: Int) {
        viewModelScope.launch {
            settingsRepository.updateMultiConnection(enabled, count)
            TunnelStateHolder.appendLog(
                LogLevel.INFO,
                if (enabled) "Multi-Connection enabled (${count}x parallel clean-IP tunnels)." else "Multi-Connection disabled.",
            )
        }
    }

    fun updateUseIpv6(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setUseIpv6Enabled(enabled)
            TunnelStateHolder.appendLog(
                LogLevel.INFO,
                if (enabled) "Akamai IPv6 support enabled." else "Akamai IPv6 disabled (IPv4 only).",
            )
        }
    }

    fun updatePrioritizeIpv6(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setPrioritizeIpv6Enabled(enabled)
            TunnelStateHolder.appendLog(
                LogLevel.INFO,
                if (enabled) "Akamai IPv6 Priority enabled (IPv6 scanned & dialed before IPv4)." else "Akamai IPv6 Priority disabled (balanced IPv4/IPv6).",
            )
        }
    }

    fun startFrontingIpScan(
        provider: FrontingCdnProvider,
        fullScan: Boolean,
        sniDomain: String,
        emptySni: Boolean,
        meekHost: String,
        customCidr: String,
        ipv6Only: Boolean = false,
    ) {
        scanJob?.cancel()
        uploadBatchJob?.cancel()
        val akamai = FrontingCdnProvider.AKAMAI
        val custom = customCidr.trim()
        val isCustomIpv6Cidr = custom.contains(':') && FrontingIpScanner.isValidCidr(custom)
        val effectiveIpv6Only = ipv6Only || isCustomIpv6Cidr
        val cidrs = buildList {
            if (effectiveIpv6Only) {
                if (isCustomIpv6Cidr) {
                    add(custom)
                } else {
                    addAll(akamai.ipv6Cidrs)
                }
            } else if (custom.isNotBlank() && FrontingIpScanner.isValidCidr(custom)) {
                add(custom)
            } else if (fullScan) {
                addAll(akamai.allCidrs)
            } else {
                addAll(akamai.priorityCidrs)
            }
        }
        val currentSettingsSnapshot = settings.value
        val configuredCount = currentSettingsSnapshot.ipScanConcurrency.coerceIn(20, 1000)
        val configuredTimeoutMs = currentSettingsSnapshot.ipScanTimeoutMs.coerceIn(0, 10_000)
        val maxTargets = when {
            effectiveIpv6Only -> configuredCount.coerceIn(40, 240)
            fullScan -> maxOf(configuredCount * 2, 400).coerceAtMost(1000)
            else -> configuredCount
        }
        val activeWorkers = maxTargets.coerceIn(20, 200)
        val timeoutLabel = if (configuredTimeoutMs == 0) "0ms (∞)" else "${configuredTimeoutMs}ms"
        val directNetwork = NetworkUtils.findDirectPhysicalNetwork(getApplication())

        // Always include BuiltWith Akamai Iran SNIs when scanning in multi-SNI / full-scan mode or blank/ALL input
        val trimmedSni = sniDomain.trim()
        val parsedSnis = if (emptySni) {
            emptyList()
        } else if (trimmedSni.isBlank() || trimmedSni.equals("ALL", ignoreCase = true) || fullScan || effectiveIpv6Only) {
            val explicit = if (trimmedSni.isNotBlank() && !trimmedSni.equals("ALL", ignoreCase = true)) {
                FrontingIpScanner.parseSniCandidates(trimmedSni, akamai.defaultSni)
            } else {
                emptyList()
            }
            (explicit + akamai.allScanSnis).distinct()
        } else {
            FrontingIpScanner.parseSniCandidates(trimmedSni, akamai.defaultSni)
        }
        val sniSummary = when {
            emptySni -> "EMPTY"
            parsedSnis.size > 1 -> "${parsedSnis.size} Akamai+IR SNIs (${parsedSnis.first()}…)"
            else -> parsedSnis.firstOrNull() ?: akamai.defaultSni
        }

        val deviceHasIpv6 = NetworkUtils.hasGlobalIpv6Connectivity(getApplication())
        val includeIpv6 = effectiveIpv6Only || (currentSettingsSnapshot.useIpv6Enabled && deviceHasIpv6)
        val prioritizeIpv6 = effectiveIpv6Only || (includeIpv6 && currentSettingsSnapshot.prioritizeIpv6Enabled)
        val modeTag = when {
            effectiveIpv6Only -> "IPv6-Only"
            prioritizeIpv6 -> "IPv6-Priority"
            includeIpv6 -> "IPv4+IPv6"
            else -> "IPv4"
        }
        val scanDnsResolvers = when {
            currentSettingsSnapshot.customDnsEnabled && currentSettingsSnapshot.parsedCustomDnsServers().isNotEmpty() ->
                currentSettingsSnapshot.parsedCustomDnsServers()
            currentSettingsSnapshot.dnsHunterAutoResolveEnabled ->
                DnsHunterEngine.DEFAULT_RESOLVERS.take(16).map { it.ip }
            else -> emptyList()
        }
        val dnsModeNote = if (scanDnsResolvers.isNotEmpty()) " + DNS(${scanDnsResolvers.size})" else ""
        TunnelStateHolder.appendLog(
            LogLevel.INFO,
            "Starting ${akamai.label} [$modeTag$dnsModeNote] scan (${cidrs.size} CIDRs, $maxTargets IPs @ $activeWorkers workers, timeout=$timeoutLabel, SNI=$sniSummary)",
        )

        scanJob = viewModelScope.launch {
            try {
                FrontingIpScanner.scan(
                    FrontingScanConfig(
                        provider = akamai,
                        cidrs = cidrs,
                        sniDomain = parsedSnis.firstOrNull() ?: akamai.defaultSni,
                        emptySni = emptySni,
                        meekFrontingHost = meekHost,
                        maxTargets = maxTargets,
                        timeoutMs = configuredTimeoutMs,
                        concurrency = activeWorkers,
                        directNetwork = directNetwork,
                        sniCandidates = parsedSnis,
                        includeIpv6 = includeIpv6,
                        prioritizeIpv6 = prioritizeIpv6,
                        ipv6Only = effectiveIpv6Only,
                        dnsResolvers = scanDnsResolvers,
                        useDpiFragmentation = true,
                    ),
                ).collect { progress ->
                    _scanProgress.value = progress
                }
                val finalClean = _scanProgress.value.cleanCount
                TunnelStateHolder.appendLog(
                    LogLevel.TUNNEL,
                    "Finished ${akamai.label} [$modeTag] scan: $finalClean clean Anycast IPs found.",
                )
            } catch (_: CancellationException) {
                _scanProgress.value = _scanProgress.value.copy(isScanning = false)
                TunnelStateHolder.appendLog(LogLevel.INFO, "Fronting IP scan stopped by user.")
            } catch (e: Exception) {
                _scanProgress.value = _scanProgress.value.copy(
                    isScanning = false,
                    lastError = e.message ?: "Scan error",
                )
            }
        }
    }

    fun stopFrontingIpScan() {
        scanJob?.cancel()
        scanJob = null
        _scanProgress.value = _scanProgress.value.copy(isScanning = false)
    }

    fun toggleScannedFrontingIp(ip: String, provider: FrontingCdnProvider) {
        viewModelScope.launch {
            val multi = settings.value.multiConnectionEnabled
            settingsRepository.toggleScannedFrontingIp(ip, provider, multiMode = multi)
            TunnelStateHolder.appendLog(
                LogLevel.TUNNEL,
                if (multi) "Toggled clean IP in Multi-Connection pool: $ip (${provider.label})" else "Selected clean IP Fronting gateway: $ip (${provider.label})",
            )
        }
    }

    fun selectTopScannedIps(count: Int) {
        viewModelScope.launch {
            val results = _scanProgress.value.results
            if (results.isEmpty()) return@launch
            val profile = AutoModeOptimizer.detectDeviceProfile(getApplication())
            // Prefer fastest upload-tested IPs first if upload tests were run, otherwise lowest latency
            val ranked = results.sortedWith(
                compareByDescending<com.example.model.ScannedIpResult> { it.uploadSpeedKbps ?: -1L }
                    .thenBy { it.latencyMs },
            ).take(count.coerceIn(2, profile.maxCleanIpsInPool))
            val provider = ranked.first().provider
            val ips = ranked.map { it.ip }
            settingsRepository.applyMultipleScannedIps(ips, provider)
            TunnelStateHolder.appendLog(
                LogLevel.TUNNEL,
                "Applied top ${ips.size} clean IPs for Multi-Connection: ${ips.joinToString(", ")}",
            )
        }
    }

    fun testScannedIpUploadSpeed(ip: String) {
        val currentSettings = settings.value
        val target = _scanProgress.value.results.firstOrNull { it.ip == ip } ?: return
        if (target.isTestingUpload) return

        viewModelScope.launch {
            runUploadTestForSingleIp(
                ip = ip,
                provider = target.provider,
                sniDomain = currentSettings.frontingSniDomain,
                emptySni = currentSettings.frontingEmptySni,
                meekHost = currentSettings.frontingMeekHost,
            )
        }
    }

    fun testAllScannedIpsUploadSpeed() {
        uploadBatchJob?.cancel()
        val currentSettings = settings.value
        val targets = _scanProgress.value.results.take(8)
        if (targets.isEmpty()) return

        uploadBatchJob = viewModelScope.launch {
            TunnelStateHolder.appendLog(
                LogLevel.INFO,
                "Running upload speed test on top ${targets.size} clean IPs…",
            )
            val sem = kotlinx.coroutines.sync.Semaphore(3)
            kotlinx.coroutines.coroutineScope {
                targets.forEach { item ->
                    launch(Dispatchers.IO) {
                        sem.acquire()
                        try {
                            runUploadTestForSingleIp(
                                ip = item.ip,
                                provider = item.provider,
                                sniDomain = currentSettings.frontingSniDomain,
                                emptySni = currentSettings.frontingEmptySni,
                                meekHost = currentSettings.frontingMeekHost,
                            )
                        } finally {
                            sem.release()
                        }
                    }
                }
            }
        }
    }

    private suspend fun runUploadTestForSingleIp(
        ip: String,
        provider: FrontingCdnProvider,
        sniDomain: String,
        emptySni: Boolean,
        meekHost: String,
    ) {
        _scanProgress.update { progress ->
            progress.copy(
                results = progress.results.map {
                    if (it.ip == ip) it.copy(isTestingUpload = true, uploadError = null) else it
                },
            )
        }
        val directNetwork = NetworkUtils.findDirectPhysicalNetwork(getApplication())
        val result = withContext(Dispatchers.IO) {
            FrontingIpScanner.measureIpUploadSpeed(
                ip = ip,
                provider = provider,
                sniDomain = sniDomain,
                emptySni = emptySni,
                meekFrontingHost = meekHost,
                directNetwork = directNetwork,
            )
        }
        _scanProgress.update { progress ->
            progress.copy(
                results = progress.results.map { item ->
                    if (item.ip != ip) item
                    else result.fold(
                        onSuccess = { kbps ->
                            item.copy(
                                isTestingUpload = false,
                                uploadSpeedKbps = kbps,
                                uploadError = null,
                            )
                        },
                        onFailure = { err ->
                            item.copy(
                                isTestingUpload = false,
                                uploadError = err.message ?: "Failed",
                            )
                        },
                    )
                },
            )
        }
        result.onSuccess { kbps ->
            TunnelStateHolder.appendLog(LogLevel.TUNNEL, "Upload speed test $ip: $kbps KB/s")
        }.onFailure { err ->
            TunnelStateHolder.appendLog(LogLevel.WARN, "Upload speed test failed for $ip: ${err.message}")
        }
    }

    fun updateCustomCoreConfig(configJson: String, serverEntries: String) {
        viewModelScope.launch {
            settingsRepository.updateCustomCoreConfig(configJson, serverEntries)
            refreshBootstrapStatus(
                settings.value.copy(
                    customPsiphonConfigJson = configJson,
                    embeddedServerEntries = serverEntries,
                ),
            )
        }
    }

    fun importCoreFileFromUri(uri: Uri, isServerEntriesFile: Boolean, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val text = runCatching {
                ctx.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            }.getOrNull()?.trim().orEmpty()

            if (text.isBlank()) {
                withContext(Dispatchers.Main) { onComplete(false) }
                return@launch
            }

            val current = settings.value
            val success = if (isServerEntriesFile) {
                settingsRepository.updateCustomCoreConfig(current.customPsiphonConfigJson, text)
                val lineCount = text.lines().count { it.isNotBlank() }
                TunnelStateHolder.appendLog(LogLevel.TUNNEL, "Imported Psiphon server entries file ($lineCount lines).")
                true
            } else {
                if (PsiphonConfigBuilder.isValidJson(text)) {
                    settingsRepository.updateCustomCoreConfig(text, current.embeddedServerEntries)
                    TunnelStateHolder.appendLog(LogLevel.TUNNEL, "Imported psiphon_config.json (${text.length} bytes).")
                    true
                } else {
                    TunnelStateHolder.appendLog(LogLevel.ERROR, "Imported config file is not valid JSON.")
                    false
                }
            }

            refreshBootstrapStatus()
            withContext(Dispatchers.Main) { onComplete(success) }
        }
    }

    fun updateTunnelTuning(
        protocolPreset: TunnelProtocolPreset,
        tlsProfile: TlsProfilePreset,
        latencyMultiplier: Float,
        disableTimeouts: Boolean,
    ) {
        viewModelScope.launch {
            settingsRepository.updateTunnelTuning(
                protocolPreset = protocolPreset,
                tlsProfile = tlsProfile,
                latencyMultiplier = latencyMultiplier,
                disableTimeouts = disableTimeouts,
            )
            TunnelStateHolder.appendLog(
                LogLevel.INFO,
                "Updated tunnel tuning: Protocol=${protocolPreset.label}, TLS=${tlsProfile.label}, Latency=${"%.1f".format(latencyMultiplier)}x, DisableTimeouts=$disableTimeouts",
            )
        }
    }

    fun importCleanIpsFromUri(uri: Uri, onComplete: (Int) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val rawText = runCatching {
                ctx.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            }.getOrNull().orEmpty()

            val ipv4Regex = Regex("""\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)\b""")
            val extractedIps = ipv4Regex.findAll(rawText)
                .map { it.value }
                .distinct()
                .take(100)
                .toList()

            if (extractedIps.isNotEmpty()) {
                val current = settings.value
                val merged = (current.parsedCleanFrontingIps() + extractedIps).distinct().take(100)
                settingsRepository.updateFrontingSettings(
                    domainFrontingEnabled = current.domainFrontingEnabled,
                    ipFrontingEnabled = true,
                    provider = current.frontingCdnProvider,
                    sniDomain = current.frontingSniDomain,
                    emptySni = current.frontingEmptySni,
                    meekHost = current.frontingMeekHost,
                    cleanIp = merged.joinToString("\n"),
                    customCidr = current.frontingCustomCidr,
                )
                TunnelStateHolder.appendLog(
                    LogLevel.TUNNEL,
                    "Imported ${extractedIps.size} clean fronting IPs from file (total active: ${merged.size}).",
                )
            }

            withContext(Dispatchers.Main) { onComplete(extractedIps.size) }
        }
    }

    fun importConfigFromUrl(rawUrl: String, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val trimmed = rawUrl.trim()
            val parsedUrl = runCatching { URL(trimmed) }.getOrNull()
            if (parsedUrl == null || parsedUrl.protocol != "https") {
                TunnelStateHolder.appendLog(LogLevel.ERROR, "Invalid config URL: must start with https://")
                withContext(Dispatchers.Main) { onComplete(false) }
                return@launch
            }

            val bytes = runCatching {
                val conn = (parsedUrl.openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 12_000
                    readTimeout = 15_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Phoenix/1.0")
                }
                try {
                    if (conn.responseCode !in 200..299) {
                        throw IllegalStateException("HTTP ${conn.responseCode}")
                    }
                    conn.inputStream.use { input ->
                        val buffer = ByteArray(8192)
                        val out = java.io.ByteArrayOutputStream()
                        var total = 0
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            total += read
                            if (total > 5 * 1024 * 1024) break
                            out.write(buffer, 0, read)
                        }
                        out.toByteArray()
                    }
                } finally {
                    conn.disconnect()
                }
            }.onFailure { err ->
                TunnelStateHolder.appendLog(LogLevel.ERROR, "URL import failed: ${err.message}")
            }.getOrNull()

            if (bytes == null || bytes.isEmpty()) {
                withContext(Dispatchers.Main) { onComplete(false) }
                return@launch
            }

            val text = runCatching {
                val isGzip = bytes.size >= 2 &&
                    bytes[0] == 0x1F.toByte() &&
                    bytes[1] == 0x8B.toByte()
                if (isGzip) {
                    GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    bytes.toString(Charsets.UTF_8)
                }
            }.getOrNull()?.trim().orEmpty()

            if (text.isBlank()) {
                withContext(Dispatchers.Main) { onComplete(false) }
                return@launch
            }

            val current = settings.value
            val success = if (text.startsWith("{") && PsiphonConfigBuilder.isValidJson(text)) {
                settingsRepository.updateCustomCoreConfig(text, current.embeddedServerEntries)
                TunnelStateHolder.appendLog(LogLevel.TUNNEL, "Downloaded psiphon_config.json from URL (${text.length} bytes).")
                true
            } else if (!text.startsWith("<")) {
                settingsRepository.updateCustomCoreConfig(current.customPsiphonConfigJson, text)
                val lineCount = text.lines().count { it.isNotBlank() }
                TunnelStateHolder.appendLog(LogLevel.TUNNEL, "Downloaded server entries from URL ($lineCount lines).")
                true
            } else {
                TunnelStateHolder.appendLog(LogLevel.ERROR, "URL returned an HTML page instead of JSON or server entries.")
                false
            }

            refreshBootstrapStatus()
            withContext(Dispatchers.Main) { onComplete(success) }
        }
    }

    fun resetPsiphonCache(onComplete: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = PsiphonConfigBuilder.resetPsiphonDataStore(getApplication())
            settingsRepository.clearLastSuccessfulAutoStrategy()
            AutoModeOptimizer.clearPrescanCache()
            if (ok) {
                TunnelStateHolder.appendLog(LogLevel.INFO, "Cleared Psiphon datastore & Auto Mode route cache.")
            }
            refreshBootstrapStatus()
            withContext(Dispatchers.Main) { onComplete(ok) }
        }
    }

    fun resetAllSettings(onComplete: () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            scanJob?.cancel()
            cfProxyScanJob?.cancel()
            uploadBatchJob?.cancel()
            AutoModeOptimizer.clearPrescanCache()
            settingsRepository.resetAllSettings()
            _scanProgress.value = IpScanProgress()
            _upstreamTestState.value = UpstreamTestState.Idle
            _cfProxyScanState.value = CfProxyScanState.Idle
            TunnelStateHolder.appendLog(LogLevel.INFO, "All settings reset to factory defaults (NetworkLatencyMultiplier=3.0x).")
            refreshBootstrapStatus()
            withContext(Dispatchers.Main) { onComplete() }
        }
    }

    fun clearLogs() {
        TunnelStateHolder.clearLogs()
    }
}
