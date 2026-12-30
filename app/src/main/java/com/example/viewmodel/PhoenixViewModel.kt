package com.example.viewmodel

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AutoModeOptimizer
import com.example.data.FrontingIpScanner
import com.example.data.FrontingScanConfig
import com.example.data.InstalledAppsRepository
import com.example.data.NetworkUtils
import com.example.data.ProxyTestResult
import com.example.data.SettingsRepository
import com.example.model.CachedAutoStrategy
import com.example.model.FrontingCdnProvider
import com.example.model.InstalledAppInfo
import com.example.model.IpScanProgress
import com.example.model.LanguagePreference
import com.example.model.LogEntry
import com.example.model.LogLevel
import com.example.model.PerAppMode
import com.example.model.PhoenixColorPalette
import com.example.model.PhoenixSettings
import com.example.model.ThemeMode
import com.example.model.TlsProfilePreset
import com.example.model.TunnelProtocolPreset
import com.example.model.TunnelStatus
import com.example.model.TunnelTelemetry
import com.example.model.UpstreamProxyProtocol
import com.example.vpn.BootstrapConfigStatus
import com.example.vpn.PhoenixVpnIpc
import com.example.vpn.PhoenixVpnService
import com.example.vpn.PsiphonConfigBuilder
import com.example.vpn.TunnelStateHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

sealed class UpstreamTestState {
    data object Idle : UpstreamTestState()
    data object Testing : UpstreamTestState()
    data class Success(val latencyMs: Long) : UpstreamTestState()
    data class Failure(val reason: String) : UpstreamTestState()
}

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

    private var scanJob: Job? = null
    private var uploadBatchJob: Job? = null
    private var autoConnectJob: Job? = null

    @Volatile
    private var userCancelledConnect: Boolean = false

    private val vpnIpcReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                PhoenixVpnIpc.ACTION_TELEMETRY_UPDATE -> {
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
    }

    private fun observeConnectedRegion() {
        viewModelScope.launch(Dispatchers.IO) {
            var lastSavedRegion = ""
            telemetry.collect { state ->
                val region = state.connectedRegion.trim().uppercase()
                if (state.status == TunnelStatus.CONNECTED && region.isNotBlank() && region != lastSavedRegion) {
                    lastSavedRegion = region
                    settingsRepository.saveLastConnectedRegion(region)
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
        uploadBatchJob?.cancel()
        autoConnectJob?.cancel()
        super.onCleared()
    }

    private fun startSessionTicker() {
        viewModelScope.launch {
            while (true) {
                val state = telemetry.value
                _elapsedSeconds.value = if (state.status == TunnelStatus.CONNECTED && state.connectedSinceMs > 0L) {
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

    fun startVpnService(bypassAutoCache: Boolean = false) {
        val ctx = getApplication<Application>()
        val currentSettings = settings.value
        refreshLanIp()

        userCancelledConnect = false
        autoConnectJob?.cancel()
        autoConnectJob = null

        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)

        if (!currentSettings.autoModeEnabled) {
            autoConnectJob = viewModelScope.launch(Dispatchers.IO) {
                try {
                    val lastRegion = settingsRepository.getLastConnectedRegion()
                    val preferredRegion = currentSettings.egressRegion.trim().uppercase()
                        .ifBlank { lastRegion }

                    if (preferredRegion.isNotBlank() && currentSettings.egressRegion.isBlank()) {
                        TunnelStateHolder.appendLog(
                            LogLevel.INFO,
                            "Preferring previous exit country ($preferredRegion) with 9s fallback…",
                        )
                        launchVpnWithSettings(
                            ctx = ctx,
                            effectiveSettings = currentSettings.copy(egressRegion = preferredRegion),
                            autoStrategyTag = null,
                        )
                        val outcome = awaitAutoAttemptOutcome(timeoutMs = 9_000L)
                        if (outcome == AutoAttemptOutcome.CONNECTED || outcome == AutoAttemptOutcome.CANCELLED) {
                            return@launch
                        }
                        TunnelStateHolder.appendLog(
                            LogLevel.INFO,
                            "Previous country ($preferredRegion) unreachable; selecting best available country…",
                        )
                        launchVpnWithSettings(
                            ctx = ctx,
                            effectiveSettings = currentSettings.copy(egressRegion = ""),
                            autoStrategyTag = null,
                        )
                    } else {
                        launchVpnWithSettings(ctx, currentSettings, autoStrategyTag = null)
                    }
                } catch (_: CancellationException) {
                    // Stopped by user
                }
            }
            return
        }

        // Auto Mode:
        // 1. Try the cached last-successful config immediately (preferring the previous exit country)
        //    with a strict 9-second timeout (8–10s window).
        // 2. If cached route fails/times out (or none cached), run ultra-high-concurrency Akamai IP probing
        //    (128–256 threads), turn BOTH Domain + IP Fronting ON, activate Multi-Connection scaled to the
        //    maximum discovered clean IPs supported by device CPU/RAM, try preferred previous country first
        //    (9s timeout), then seamlessly fall back to any reachable country if needed.
        autoConnectJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val cached = settingsRepository.getLastSuccessfulAutoStrategy()
                val storedLastRegion = settingsRepository.getLastConnectedRegion()
                val preferredRegion = currentSettings.egressRegion.trim().uppercase()
                    .ifBlank { cached?.lastConnectedRegion.orEmpty().trim().uppercase() }
                    .ifBlank { storedLastRegion }

                // Step 1: Instant cached route attempt (9s timeout)
                if (!bypassAutoCache && cached != null && isActive) {
                    val regionLabel = preferredRegion.ifBlank { "AUTO" }
                    TunnelStateHolder.appendLog(
                        LogLevel.INFO,
                        "Auto Mode: trying cached route (${cached.name} | Country=$regionLabel | 9s timeout)…",
                    )
                    val cachedSettings = cached.applyTo(
                        baseSettings = currentSettings,
                        regionOverride = preferredRegion,
                    )
                    settingsRepository.syncWinningAutoStrategyToSettings(
                        cached.copy(lastConnectedRegion = preferredRegion),
                    )
                    TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                    launchVpnWithSettings(
                        ctx = ctx,
                        effectiveSettings = cachedSettings,
                        autoStrategyTag = "Cached:${cached.name}",
                    )

                    val outcome = awaitAutoAttemptOutcome(timeoutMs = 9_000L)
                    when (outcome) {
                        AutoAttemptOutcome.CONNECTED -> {
                            val liveRegion = telemetry.value.connectedRegion.trim().uppercase().ifBlank { preferredRegion }
                            if (liveRegion.isNotBlank()) {
                                settingsRepository.saveLastConnectedRegion(liveRegion)
                            }
                            return@launch
                        }
                        AutoAttemptOutcome.CANCELLED -> {
                            return@launch
                        }
                        AutoAttemptOutcome.FAILED_OR_TIMEOUT -> {
                            TunnelStateHolder.appendLog(
                                LogLevel.INFO,
                                "Auto Mode: cached route timed out (9s); starting high-thread Akamai scan…",
                            )
                        }
                    }
                }

                if (!isActive) return@launch

                // Step 2: Ultra-high-concurrency Akamai discovery (128–256 threads)
                val profile = AutoModeOptimizer.detectDeviceProfile(ctx)
                TunnelStateHolder.appendLog(
                    LogLevel.INFO,
                    "Auto Mode: scanning ${profile.akamaiSampleCount} Akamai IPs on ${profile.probeThreads} threads (CPU=${profile.cpuCores}, RAM=${profile.totalRamMb}MB, MaxMultiConn=${profile.maxParallelTunnels}x)…",
                )
                val strategies = AutoModeOptimizer.discoverRankedStrategies(ctx, currentSettings)
                if (!isActive) return@launch

                // Immediately reflect the top discovered Akamai Dual-Front + Max Multi-Conn settings in UI/Settings
                strategies.firstOrNull()?.let { top ->
                    val topCached = CachedAutoStrategy.fromSettings(
                        name = top.name,
                        s = top.settings,
                        connectedRegion = preferredRegion,
                    )
                    settingsRepository.syncWinningAutoStrategyToSettings(topCached)
                    TunnelStateHolder.appendLog(
                        LogLevel.TUNNEL,
                        "Auto Mode selected: ${top.name} | Domain+IP Fronting=ON | MultiConn=${top.settings.multiConnectionCount}x | CleanIPs=${top.discoveredCleanIps}",
                    )
                }

                for ((index, strategy) in strategies.withIndex()) {
                    if (!isActive) return@launch
                    val isLastStrategy = index == strategies.lastIndex

                    // Prefer previous exit country first (9s timeout); if unavailable, fall back to any best country ("")
                    val regionAttempts = if (preferredRegion.isNotBlank()) {
                        listOf(preferredRegion, "")
                    } else {
                        listOf("")
                    }

                    for ((regIdx, targetRegion) in regionAttempts.withIndex()) {
                        if (!isActive) return@launch
                        val isFinalAttempt = isLastStrategy && regIdx == regionAttempts.lastIndex
                        val attemptSettings = strategy.settings.copy(egressRegion = targetRegion)
                        val regionTag = targetRegion.ifBlank { "ANY" }

                        TunnelStateHolder.appendLog(
                            LogLevel.INFO,
                            "Auto Mode [${index + 1}/${strategies.size}]: ${strategy.name} | Country=$regionTag (${strategy.scoreMs}ms)",
                        )
                        TunnelStateHolder.updateStatus(TunnelStatus.CONNECTING)
                        launchVpnWithSettings(
                            ctx = ctx,
                            effectiveSettings = attemptSettings,
                            autoStrategyTag = "${strategy.name} [$regionTag]",
                        )

                        val attemptTimeoutMs = when {
                            isFinalAttempt -> Long.MAX_VALUE
                            targetRegion.isNotBlank() -> 9_000L
                            else -> 13_000L
                        }

                        when (awaitAutoAttemptOutcome(timeoutMs = attemptTimeoutMs)) {
                            AutoAttemptOutcome.CONNECTED -> {
                                val actualRegion = telemetry.value.connectedRegion.trim().uppercase()
                                    .ifBlank { targetRegion }
                                val winningCache = CachedAutoStrategy.fromSettings(
                                    name = strategy.name,
                                    s = attemptSettings,
                                    connectedRegion = actualRegion,
                                )
                                settingsRepository.saveLastSuccessfulAutoStrategy(winningCache)
                                settingsRepository.syncWinningAutoStrategyToSettings(winningCache)
                                TunnelStateHolder.appendLog(
                                    LogLevel.TUNNEL,
                                    "Auto Mode: connected & cached (${strategy.name} | Country=${actualRegion.ifBlank { "AUTO" }}).",
                                )
                                return@launch
                            }
                            AutoAttemptOutcome.CANCELLED -> {
                                return@launch
                            }
                            AutoAttemptOutcome.FAILED_OR_TIMEOUT -> {
                                if (targetRegion.isNotBlank()) {
                                    TunnelStateHolder.appendLog(
                                        LogLevel.INFO,
                                        "Auto Mode: country $targetRegion unavailable within 9s; switching to best available country…",
                                    )
                                }
                                if (isFinalAttempt) return@launch
                            }
                        }
                    }
                }
            } catch (_: CancellationException) {
                // Cancelled cleanly by user stop/disconnect
            } catch (e: Exception) {
                TunnelStateHolder.appendLog(
                    LogLevel.WARN,
                    "Auto Mode fallback to default config: ${e.message}",
                )
                launchVpnWithSettings(ctx, currentSettings, autoStrategyTag = "Fallback")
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
        val stepMs = 400L
        while (kotlin.coroutines.coroutineContext.isActive && waitedMs < timeoutMs) {
            delay(stepMs)
            if (userCancelledConnect) return AutoAttemptOutcome.CANCELLED
            if (timeoutMs != Long.MAX_VALUE) {
                waitedMs += stepMs
            }
            when (telemetry.value.status) {
                TunnelStatus.CONNECTED -> return AutoAttemptOutcome.CONNECTED
                TunnelStatus.DISCONNECTED, TunnelStatus.STOPPING -> {
                    if (userCancelledConnect) return AutoAttemptOutcome.CANCELLED
                    // Ignore transient stop/restart emissions during first 1.2s of strategy switch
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
    ) {
        val bootstrap = PsiphonConfigBuilder.analyzeBootstrapReadiness(ctx, effectiveSettings)
        _bootstrapStatus.value = bootstrap

        val configJson = PsiphonConfigBuilder.buildConfigJson(ctx, effectiveSettings)
        val serverEntries = PsiphonConfigBuilder.resolveEffectiveServerEntries(ctx, effectiveSettings)
        val ipcPaths = PsiphonConfigBuilder.writeIpcPayloadFiles(ctx, configJson, serverEntries)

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
        }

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
            putExtra(PhoenixVpnIpc.EXTRA_FRONTING_SUMMARY, frontingSummary)
        }
        withContext(Dispatchers.Main) {
            ContextCompat.startForegroundService(ctx, intent)
        }
    }

    fun stopVpnService() {
        userCancelledConnect = true
        val wasAutoProbing = autoConnectJob?.isActive == true
        autoConnectJob?.cancel()
        autoConnectJob = null
        if (wasAutoProbing && telemetry.value.status == TunnelStatus.CONNECTING) {
            TunnelStateHolder.updateStatus(TunnelStatus.DISCONNECTED)
        }
        val ctx = getApplication<Application>()
        val intent = Intent(ctx, PhoenixVpnService::class.java).apply {
            action = PhoenixVpnService.ACTION_STOP
        }
        ctx.startService(intent)
    }

    fun reconnectVpnService() {
        if (settings.value.autoModeEnabled) {
            // Reconnect explicitly triggers a fresh Akamai multi-thread discovery rather than repeating a stalled route
            startVpnService(bypassAutoCache = true)
            return
        }
        val ctx = getApplication<Application>()
        val intent = Intent(ctx, PhoenixVpnService::class.java).apply {
            action = PhoenixVpnService.ACTION_RECONNECT
        }
        ctx.startService(intent)
    }

    fun setAutoModeEnabled(enabled: Boolean) {
        viewModelScope.launch {
            val deviceMax = if (enabled) {
                AutoModeOptimizer.detectDeviceProfile(getApplication()).maxParallelTunnels
            } else {
                null
            }
            settingsRepository.setAutoModeEnabled(enabled, deviceMax)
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
        viewModelScope.launch { settingsRepository.setEgressRegion(regionCode) }
    }

    fun setPerAppMode(mode: PerAppMode) {
        viewModelScope.launch { settingsRepository.setPerAppMode(mode) }
    }

    fun togglePackageSelection(packageName: String) {
        viewModelScope.launch { settingsRepository.togglePackageSelection(packageName) }
    }

    fun selectAllVisiblePackages(packages: Collection<String>) {
        viewModelScope.launch {
            val merged = settings.value.selectedPackages + packages
            settingsRepository.setSelectedPackages(merged)
        }
    }

    fun clearSelectedPackages() {
        viewModelScope.launch { settingsRepository.setSelectedPackages(emptySet()) }
    }

    fun addManualPackage(packageName: String) {
        viewModelScope.launch {
            settingsRepository.addManualPackage(packageName)
            val updatedManual = settings.value.manualPackages + packageName.trim()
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
    ) {
        _upstreamTestState.value = UpstreamTestState.Idle
        viewModelScope.launch {
            settingsRepository.updateUpstreamProxy(enabled, protocol, host, port, username, password)
        }
    }

    fun testUpstreamProxy(host: String, port: Int) {
        viewModelScope.launch {
            _upstreamTestState.value = UpstreamTestState.Testing
            val result = NetworkUtils.testProxyReachability(host, port)
            _upstreamTestState.value = when (result) {
                is ProxyTestResult.Reachable -> UpstreamTestState.Success(result.latencyMs)
                is ProxyTestResult.Unreachable -> UpstreamTestState.Failure(result.reason)
            }
        }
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

    fun startFrontingIpScan(
        provider: FrontingCdnProvider,
        fullScan: Boolean,
        sniDomain: String,
        emptySni: Boolean,
        meekHost: String,
        customCidr: String,
    ) {
        scanJob?.cancel()
        uploadBatchJob?.cancel()
        val cidrs = buildList {
            val custom = customCidr.trim()
            if (custom.isNotBlank() && FrontingIpScanner.isValidCidr(custom)) {
                add(custom)
            } else if (fullScan) {
                addAll(provider.allCidrs)
            } else {
                addAll(provider.priorityCidrs)
            }
        }
        val profile = AutoModeOptimizer.detectDeviceProfile(getApplication())
        val maxTargets = if (fullScan) profile.akamaiSampleCount else 96

        TunnelStateHolder.appendLog(
            LogLevel.INFO,
            "Starting ${provider.label} /24 Anycast IP scan (${cidrs.size} CIDRs, up to $maxTargets gateways on ${profile.probeThreads} threads, SNI=${if (emptySni) "EMPTY" else sniDomain.ifBlank { provider.defaultSni }})",
        )

        scanJob = viewModelScope.launch {
            try {
                FrontingIpScanner.scan(
                    FrontingScanConfig(
                        provider = provider,
                        cidrs = cidrs,
                        sniDomain = sniDomain,
                        emptySni = emptySni,
                        meekFrontingHost = meekHost,
                        maxTargets = maxTargets,
                        concurrency = profile.probeThreads,
                    ),
                ).collect { progress ->
                    _scanProgress.value = progress
                }
                val finalClean = _scanProgress.value.cleanCount
                TunnelStateHolder.appendLog(
                    LogLevel.TUNNEL,
                    "Finished ${provider.label} IP scan: $finalClean clean Anycast IPs found.",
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
            for (item in targets) {
                runUploadTestForSingleIp(
                    ip = item.ip,
                    provider = item.provider,
                    sniDomain = currentSettings.frontingSniDomain,
                    emptySni = currentSettings.frontingEmptySni,
                    meekHost = currentSettings.frontingMeekHost,
                )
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
        val result = withContext(Dispatchers.IO) {
            FrontingIpScanner.measureIpUploadSpeed(
                ip = ip,
                provider = provider,
                sniDomain = sniDomain,
                emptySni = emptySni,
                meekFrontingHost = meekHost,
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
                val conn = (parsedUrl.openConnection() as HttpURLConnection).apply {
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
            if (ok) {
                TunnelStateHolder.appendLog(LogLevel.INFO, "Cleared Psiphon datastore & Auto Mode route cache.")
            }
            refreshBootstrapStatus()
            withContext(Dispatchers.Main) { onComplete(ok) }
        }
    }

    fun clearLogs() {
        TunnelStateHolder.clearLogs()
    }
}
