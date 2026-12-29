package com.example.viewmodel

import android.app.Application
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.InstalledAppsRepository
import com.example.data.NetworkUtils
import com.example.data.ProxyTestResult
import com.example.data.SettingsRepository
import com.example.model.AppLanguage
import com.example.model.InstalledAppInfo
import com.example.model.LogEntry
import com.example.model.PerAppMode
import com.example.model.PhoenixSettings
import com.example.model.TunnelStatus
import com.example.model.TunnelTelemetry
import com.example.model.UpstreamProxyProtocol
import com.example.vpn.PhoenixVpnService
import com.example.vpn.TunnelStateHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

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

    init {
        refreshLanIp()
        loadInstalledApps()
        startSessionTicker()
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

    fun startVpnService() {
        val ctx = getApplication<Application>()
        refreshLanIp()
        val intent = Intent(ctx, PhoenixVpnService::class.java).apply {
            action = PhoenixVpnService.ACTION_START
        }
        ContextCompat.startForegroundService(ctx, intent)
    }

    fun stopVpnService() {
        val ctx = getApplication<Application>()
        val intent = Intent(ctx, PhoenixVpnService::class.java).apply {
            action = PhoenixVpnService.ACTION_STOP
        }
        ctx.startService(intent)
    }

    fun reconnectVpnService() {
        val ctx = getApplication<Application>()
        val intent = Intent(ctx, PhoenixVpnService::class.java).apply {
            action = PhoenixVpnService.ACTION_RECONNECT
        }
        ctx.startService(intent)
    }

    fun setLanguage(language: AppLanguage) {
        viewModelScope.launch { settingsRepository.setLanguage(language) }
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

    fun updateCustomCoreConfig(configJson: String, serverEntries: String) {
        viewModelScope.launch {
            settingsRepository.updateCustomCoreConfig(configJson, serverEntries)
        }
    }

    fun setUseDarkTheme(dark: Boolean) {
        viewModelScope.launch { settingsRepository.setUseDarkTheme(dark) }
    }

    fun clearLogs() {
        TunnelStateHolder.clearLogs()
    }
}
