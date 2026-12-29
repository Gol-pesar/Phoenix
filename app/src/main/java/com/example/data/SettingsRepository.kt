package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.AppLanguage
import com.example.model.FrontingCdnProvider
import com.example.model.PerAppMode
import com.example.model.PhoenixSettings
import com.example.model.TlsProfilePreset
import com.example.model.TunnelProtocolPreset
import com.example.model.UpstreamProxyProtocol
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.phoenixDataStore: DataStore<Preferences> by preferencesDataStore(name = "phoenix_settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val LANGUAGE = stringPreferencesKey("language")
        val EGRESS_REGION = stringPreferencesKey("egress_region")
        val PER_APP_MODE = stringPreferencesKey("per_app_mode")
        val SELECTED_PACKAGES = stringSetPreferencesKey("selected_packages")
        val MANUAL_PACKAGES = stringSetPreferencesKey("manual_packages")
        val LAN_PROXY_ENABLED = booleanPreferencesKey("lan_proxy_enabled")
        val LOCAL_SOCKS_PORT = intPreferencesKey("local_socks_port")
        val LOCAL_HTTP_PORT = intPreferencesKey("local_http_port")
        val UPSTREAM_PROXY_ENABLED = booleanPreferencesKey("upstream_proxy_enabled")
        val UPSTREAM_PROTOCOL = stringPreferencesKey("upstream_protocol")
        val UPSTREAM_HOST = stringPreferencesKey("upstream_host")
        val UPSTREAM_PORT = intPreferencesKey("upstream_port")
        val UPSTREAM_USERNAME = stringPreferencesKey("upstream_username")
        val UPSTREAM_PASSWORD = stringPreferencesKey("upstream_password")
        val DOMAIN_FRONTING_ENABLED = booleanPreferencesKey("domain_fronting_enabled")
        val IP_FRONTING_ENABLED = booleanPreferencesKey("ip_fronting_enabled")
        val FRONTING_CDN_PROVIDER = stringPreferencesKey("fronting_cdn_provider")
        val FRONTING_SNI_DOMAIN = stringPreferencesKey("fronting_sni_domain")
        val FRONTING_EMPTY_SNI = booleanPreferencesKey("fronting_empty_sni")
        val FRONTING_MEEK_HOST = stringPreferencesKey("fronting_meek_host")
        val FRONTING_CLEAN_IP = stringPreferencesKey("fronting_clean_ip")
        val FRONTING_CUSTOM_CIDR = stringPreferencesKey("fronting_custom_cidr")
        val TUNNEL_PROTOCOL_PRESET = stringPreferencesKey("tunnel_protocol_preset")
        val TLS_PROFILE_PRESET = stringPreferencesKey("tls_profile_preset")
        val NETWORK_LATENCY_MULTIPLIER = floatPreferencesKey("network_latency_multiplier")
        val DISABLE_TIMEOUTS = booleanPreferencesKey("disable_timeouts")
        val CUSTOM_CONFIG_JSON = stringPreferencesKey("custom_config_json")
        val EMBEDDED_SERVER_ENTRIES = stringPreferencesKey("embedded_server_entries")
        val USE_DARK_THEME = booleanPreferencesKey("use_dark_theme")
    }

    val settingsFlow: Flow<PhoenixSettings> = context.phoenixDataStore.data.map { prefs ->
        val cdn = FrontingCdnProvider.fromName(prefs[Keys.FRONTING_CDN_PROVIDER] ?: FrontingCdnProvider.AKAMAI.name)
        PhoenixSettings(
            language = AppLanguage.fromCode(prefs[Keys.LANGUAGE] ?: AppLanguage.FA.code),
            egressRegion = prefs[Keys.EGRESS_REGION] ?: "",
            perAppMode = prefs[Keys.PER_APP_MODE]?.let {
                runCatching { PerAppMode.valueOf(it) }.getOrNull()
            } ?: PerAppMode.ALL_APPS,
            selectedPackages = prefs[Keys.SELECTED_PACKAGES] ?: emptySet(),
            manualPackages = prefs[Keys.MANUAL_PACKAGES] ?: emptySet(),
            lanProxyEnabled = prefs[Keys.LAN_PROXY_ENABLED] ?: false,
            localSocksPort = prefs[Keys.LOCAL_SOCKS_PORT] ?: 10808,
            localHttpPort = prefs[Keys.LOCAL_HTTP_PORT] ?: 10809,
            upstreamProxyEnabled = prefs[Keys.UPSTREAM_PROXY_ENABLED] ?: false,
            upstreamProtocol = UpstreamProxyProtocol.fromName(prefs[Keys.UPSTREAM_PROTOCOL] ?: UpstreamProxyProtocol.HTTP.name),
            upstreamHost = prefs[Keys.UPSTREAM_HOST] ?: "",
            upstreamPort = prefs[Keys.UPSTREAM_PORT] ?: 8080,
            upstreamUsername = prefs[Keys.UPSTREAM_USERNAME] ?: "",
            upstreamPassword = prefs[Keys.UPSTREAM_PASSWORD] ?: "",
            domainFrontingEnabled = prefs[Keys.DOMAIN_FRONTING_ENABLED] ?: false,
            ipFrontingEnabled = prefs[Keys.IP_FRONTING_ENABLED] ?: false,
            frontingCdnProvider = cdn,
            frontingSniDomain = prefs[Keys.FRONTING_SNI_DOMAIN] ?: cdn.defaultSni,
            frontingEmptySni = prefs[Keys.FRONTING_EMPTY_SNI] ?: false,
            frontingMeekHost = prefs[Keys.FRONTING_MEEK_HOST] ?: "",
            frontingCleanIp = prefs[Keys.FRONTING_CLEAN_IP] ?: "",
            frontingCustomCidr = prefs[Keys.FRONTING_CUSTOM_CIDR] ?: "",
            tunnelProtocolPreset = TunnelProtocolPreset.fromName(prefs[Keys.TUNNEL_PROTOCOL_PRESET] ?: TunnelProtocolPreset.AUTO.name),
            tlsProfilePreset = TlsProfilePreset.fromName(prefs[Keys.TLS_PROFILE_PRESET] ?: TlsProfilePreset.AUTO.name),
            networkLatencyMultiplier = (prefs[Keys.NETWORK_LATENCY_MULTIPLIER] ?: 1.0f).coerceIn(1.0f, 3.0f),
            disableTimeouts = prefs[Keys.DISABLE_TIMEOUTS] ?: false,
            customPsiphonConfigJson = prefs[Keys.CUSTOM_CONFIG_JSON] ?: "",
            embeddedServerEntries = prefs[Keys.EMBEDDED_SERVER_ENTRIES] ?: "",
            useDarkTheme = prefs[Keys.USE_DARK_THEME] ?: true,
        )
    }

    suspend fun setLanguage(language: AppLanguage) {
        context.phoenixDataStore.edit { it[Keys.LANGUAGE] = language.code }
    }

    suspend fun setEgressRegion(regionCode: String) {
        context.phoenixDataStore.edit { it[Keys.EGRESS_REGION] = regionCode.trim().uppercase() }
    }

    suspend fun setPerAppMode(mode: PerAppMode) {
        context.phoenixDataStore.edit { it[Keys.PER_APP_MODE] = mode.name }
    }

    suspend fun togglePackageSelection(packageName: String) {
        context.phoenixDataStore.edit { prefs ->
            val current = prefs[Keys.SELECTED_PACKAGES] ?: emptySet()
            prefs[Keys.SELECTED_PACKAGES] = if (packageName in current) current - packageName else current + packageName
        }
    }

    suspend fun setSelectedPackages(packages: Set<String>) {
        context.phoenixDataStore.edit { it[Keys.SELECTED_PACKAGES] = packages }
    }

    suspend fun addManualPackage(packageName: String) {
        val clean = packageName.trim()
        if (clean.isBlank()) return
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.MANUAL_PACKAGES] = (prefs[Keys.MANUAL_PACKAGES] ?: emptySet()) + clean
            prefs[Keys.SELECTED_PACKAGES] = (prefs[Keys.SELECTED_PACKAGES] ?: emptySet()) + clean
        }
    }

    suspend fun updateLanProxy(enabled: Boolean, socksPort: Int, httpPort: Int) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.LAN_PROXY_ENABLED] = enabled
            prefs[Keys.LOCAL_SOCKS_PORT] = socksPort.coerceIn(1024, 65535)
            prefs[Keys.LOCAL_HTTP_PORT] = httpPort.coerceIn(1024, 65535)
        }
    }

    suspend fun updateUpstreamProxy(
        enabled: Boolean,
        protocol: UpstreamProxyProtocol,
        host: String,
        port: Int,
        username: String,
        password: String,
    ) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.UPSTREAM_PROXY_ENABLED] = enabled
            prefs[Keys.UPSTREAM_PROTOCOL] = protocol.name
            prefs[Keys.UPSTREAM_HOST] = host.trim()
            prefs[Keys.UPSTREAM_PORT] = port.coerceIn(1, 65535)
            prefs[Keys.UPSTREAM_USERNAME] = username.trim()
            prefs[Keys.UPSTREAM_PASSWORD] = password
        }
    }

    suspend fun updateFrontingSettings(
        domainFrontingEnabled: Boolean,
        ipFrontingEnabled: Boolean,
        provider: FrontingCdnProvider,
        sniDomain: String,
        emptySni: Boolean,
        meekHost: String,
        cleanIp: String,
        customCidr: String,
    ) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.DOMAIN_FRONTING_ENABLED] = domainFrontingEnabled
            prefs[Keys.IP_FRONTING_ENABLED] = ipFrontingEnabled
            prefs[Keys.FRONTING_CDN_PROVIDER] = provider.name
            prefs[Keys.FRONTING_SNI_DOMAIN] = sniDomain.trim()
            prefs[Keys.FRONTING_EMPTY_SNI] = emptySni
            prefs[Keys.FRONTING_MEEK_HOST] = meekHost.trim()
            prefs[Keys.FRONTING_CLEAN_IP] = cleanIp.trim()
            prefs[Keys.FRONTING_CUSTOM_CIDR] = customCidr.trim()
        }
    }

    suspend fun applyScannedFrontingIp(ip: String, provider: FrontingCdnProvider) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.IP_FRONTING_ENABLED] = true
            prefs[Keys.FRONTING_CDN_PROVIDER] = provider.name
            prefs[Keys.FRONTING_CLEAN_IP] = ip.trim()
        }
    }

    suspend fun updateTunnelTuning(
        protocolPreset: TunnelProtocolPreset,
        tlsProfile: TlsProfilePreset,
        latencyMultiplier: Float,
        disableTimeouts: Boolean,
    ) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.TUNNEL_PROTOCOL_PRESET] = protocolPreset.name
            prefs[Keys.TLS_PROFILE_PRESET] = tlsProfile.name
            prefs[Keys.NETWORK_LATENCY_MULTIPLIER] = latencyMultiplier.coerceIn(1.0f, 3.0f)
            prefs[Keys.DISABLE_TIMEOUTS] = disableTimeouts
        }
    }

    suspend fun updateCustomCoreConfig(configJson: String, serverEntries: String) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.CUSTOM_CONFIG_JSON] = configJson
            prefs[Keys.EMBEDDED_SERVER_ENTRIES] = serverEntries
        }
    }

    suspend fun setUseDarkTheme(dark: Boolean) {
        context.phoenixDataStore.edit { it[Keys.USE_DARK_THEME] = dark }
    }
}
