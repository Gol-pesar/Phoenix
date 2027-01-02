package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.CachedAutoStrategy
import com.example.model.DpiEvasionMode
import com.example.model.FrontingCdnProvider
import com.example.model.LanguagePreference
import com.example.model.MtprotoRoutingMode
import com.example.model.Nat64Preset
import com.example.model.PerAppMode
import com.example.model.PhoenixColorPalette
import com.example.model.PhoenixSettings
import com.example.model.ThemeMode
import com.example.model.TlsProfilePreset
import com.example.model.TunnelProtocolPreset
import com.example.model.UpstreamProxyProtocol
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.phoenixDataStore: DataStore<Preferences> by preferencesDataStore(name = "phoenix_settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val AUTO_MODE_ENABLED = booleanPreferencesKey("auto_mode_enabled")
        val PSIPHON_IN_PSIPHON_ENABLED = booleanPreferencesKey("psiphon_in_psiphon_enabled")
        val PSIPHON_CLOUDFLARE_ENABLED = booleanPreferencesKey("psiphon_cloudflare_enabled")
        val CF_WORKER_URL = stringPreferencesKey("cf_worker_url")
        val CF_WORKER_SECRET = stringPreferencesKey("cf_worker_secret")
        val CF_CLEAN_IP = stringPreferencesKey("cf_clean_ip")
        val CF_PROXYIP_DOMAIN = stringPreferencesKey("cf_proxyip_domain")
        val CF_SELECTED_COUNTRY = stringPreferencesKey("cf_selected_country")
        val CF_SELECTED_PROXY_IP = stringPreferencesKey("cf_selected_proxy_ip")
        val CF_NAT64_PRESET = stringPreferencesKey("cf_nat64_preset")
        val CF_CACHED_PROXY_GROUPS_JSON = stringPreferencesKey("cf_cached_proxy_groups_json")
        val REAL_DELAY_HOST = stringPreferencesKey("real_delay_host")
        val WAVING_FLAG_BG_ENABLED = booleanPreferencesKey("waving_flag_bg_enabled")
        val NOTIFICATION_FLAG_ICON_ENABLED = booleanPreferencesKey("notification_flag_icon_enabled")
        val GHOST_MODE_ENABLED = booleanPreferencesKey("ghost_mode_enabled")
        val DPI_EVASION_MODE = stringPreferencesKey("dpi_evasion_mode")
        val DPI_FRAGMENT_SIZE = intPreferencesKey("dpi_fragment_size")
        val DPI_FRAGMENT_JITTER_MS = intPreferencesKey("dpi_fragment_jitter_ms")
        val DPI_AUTO_TLS_ROTATE = booleanPreferencesKey("dpi_auto_tls_rotate")
        val LAST_SUCCESSFUL_AUTO_STRATEGY_JSON = stringPreferencesKey("last_successful_auto_strategy_json")
        val LAST_CONNECTED_REGION = stringPreferencesKey("last_connected_region")
        val LAST_CONNECT_DURATION_MS = longPreferencesKey("last_connect_duration_ms")
        val SAVED_SUCCESSFUL_IPS = stringPreferencesKey("saved_successful_ips")
        val LANGUAGE_PREF = stringPreferencesKey("language_preference")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val COLOR_PALETTE = stringPreferencesKey("color_palette")
        val EGRESS_REGION = stringPreferencesKey("egress_region")
        val PER_APP_MODE = stringPreferencesKey("per_app_mode")
        val SELECTED_PACKAGES = stringSetPreferencesKey("selected_packages")
        val MANUAL_PACKAGES = stringSetPreferencesKey("manual_packages")
        val LAN_PROXY_ENABLED = booleanPreferencesKey("lan_proxy_enabled")
        val LOCAL_SOCKS_PORT = intPreferencesKey("local_socks_port")
        val LOCAL_HTTP_PORT = intPreferencesKey("local_http_port")
        val PORTS_CUSTOMIZED_V2 = booleanPreferencesKey("ports_customized_v2")
        val UPSTREAM_PROXY_ENABLED = booleanPreferencesKey("upstream_proxy_enabled")
        val UPSTREAM_PROTOCOL = stringPreferencesKey("upstream_protocol")
        val UPSTREAM_HOST = stringPreferencesKey("upstream_host")
        val UPSTREAM_PORT = intPreferencesKey("upstream_port")
        val UPSTREAM_USERNAME = stringPreferencesKey("upstream_username")
        val UPSTREAM_PASSWORD = stringPreferencesKey("upstream_password")
        val UPSTREAM_SECRET = stringPreferencesKey("upstream_secret")
        val MTPROTO_ROUTING_MODE = stringPreferencesKey("mtproto_routing_mode")
        val CUSTOM_DNS_ENABLED = booleanPreferencesKey("custom_dns_enabled")
        val CUSTOM_DNS_SERVERS = stringPreferencesKey("custom_dns_servers")
        val DNS_HUNTER_AUTO_RESOLVE_ENABLED = booleanPreferencesKey("dns_hunter_auto_resolve_enabled")
        val DOMAIN_FRONTING_ENABLED = booleanPreferencesKey("domain_fronting_enabled")
        val IP_FRONTING_ENABLED = booleanPreferencesKey("ip_fronting_enabled")
        val MULTI_CONNECTION_ENABLED = booleanPreferencesKey("multi_connection_enabled")
        val MULTI_CONNECTION_COUNT = intPreferencesKey("multi_connection_count")
        val MUX_ENABLED = booleanPreferencesKey("mux_enabled")
        val MUX_CONCURRENCY = intPreferencesKey("mux_concurrency")
        val IP_SCAN_CONCURRENCY = intPreferencesKey("ip_scan_concurrency")
        val IP_SCAN_TIMEOUT_MS = intPreferencesKey("ip_scan_timeout_ms")
        val IP_SCAN_CUSTOMIZED = booleanPreferencesKey("ip_scan_customized")
        val USE_IPV6_ENABLED = booleanPreferencesKey("use_ipv6_enabled")
        val PRIORITIZE_IPV6_ENABLED = booleanPreferencesKey("prioritize_ipv6_enabled")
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
    }

    val settingsFlow: Flow<PhoenixSettings> = context.phoenixDataStore.data.map { prefs ->
        val autoMode = prefs[Keys.AUTO_MODE_ENABLED] ?: true
        val cdn = FrontingCdnProvider.fromName(prefs[Keys.FRONTING_CDN_PROVIDER] ?: FrontingCdnProvider.AKAMAI.name)
        val cachedStrategy = CachedAutoStrategy.fromJsonString(prefs[Keys.LAST_SUCCESSFUL_AUTO_STRATEGY_JSON])
        val storedRegion = (prefs[Keys.LAST_CONNECTED_REGION] ?: cachedStrategy?.lastConnectedRegion ?: "").trim().uppercase()
        val savedWorkerUrl = (prefs[Keys.CF_WORKER_URL] ?: "").trim().let { raw ->
            // Remove legacy hardcoded default worker URLs so users always enter their own
            if (raw.equals("wss://wild-dream-af11.iliaparsa098.workers.dev", ignoreCase = true) ||
                raw.equals("wss://irib3music.aliahmadipisc1.workers.dev/", ignoreCase = true) ||
                raw.equals("wss://irib3music.aliahmadipisc1.workers.dev", ignoreCase = true)
            ) {
                ""
            } else {
                raw
            }
        }
        PhoenixSettings(
            autoModeEnabled = autoMode,
            psiphonInPsiphonEnabled = prefs[Keys.PSIPHON_IN_PSIPHON_ENABLED] ?: false,
            psiphonCloudflareEnabled = prefs[Keys.PSIPHON_CLOUDFLARE_ENABLED] ?: false,
            cfWorkerUrl = savedWorkerUrl,
            cfWorkerSecret = prefs[Keys.CF_WORKER_SECRET] ?: "",
            cfCleanIp = prefs[Keys.CF_CLEAN_IP] ?: "",
            cfProxyIpDomain = (prefs[Keys.CF_PROXYIP_DOMAIN] ?: "Bpb.yousef.isegaro.com").ifBlank {
                "Bpb.yousef.isegaro.com"
            },
            cfSelectedCountry = prefs[Keys.CF_SELECTED_COUNTRY] ?: "",
            cfSelectedProxyIp = prefs[Keys.CF_SELECTED_PROXY_IP] ?: "",
            cfNat64Preset = Nat64Preset.fromKey(prefs[Keys.CF_NAT64_PRESET]),
            cfCachedProxyGroupsJson = prefs[Keys.CF_CACHED_PROXY_GROUPS_JSON] ?: "",
            realDelayHost = (prefs[Keys.REAL_DELAY_HOST] ?: "google.com").ifBlank { "google.com" },
            wavingFlagBackgroundEnabled = prefs[Keys.WAVING_FLAG_BG_ENABLED] ?: true,
            notificationFlagIconEnabled = prefs[Keys.NOTIFICATION_FLAG_ICON_ENABLED] ?: true,
            ghostModeEnabled = prefs[Keys.GHOST_MODE_ENABLED] ?: true,
            lastConnectedRegion = storedRegion.takeUnless {
                it.equals("IL", ignoreCase = true) || it.equals("IR", ignoreCase = true)
            }.orEmpty(),
            languagePreference = LanguagePreference.fromCode(prefs[Keys.LANGUAGE_PREF]),
            themeMode = ThemeMode.fromKey(prefs[Keys.THEME_MODE]),
            colorPalette = PhoenixColorPalette.fromKey(prefs[Keys.COLOR_PALETTE]),
            egressRegion = (prefs[Keys.EGRESS_REGION] ?: "").takeUnless {
                it.equals("IL", ignoreCase = true) || it.equals("IR", ignoreCase = true)
            }.orEmpty(),
            perAppMode = prefs[Keys.PER_APP_MODE]?.let {
                runCatching { PerAppMode.valueOf(it) }.getOrNull()
            } ?: PerAppMode.ALL_APPS,
            selectedPackages = prefs[Keys.SELECTED_PACKAGES] ?: emptySet(),
            manualPackages = prefs[Keys.MANUAL_PACKAGES] ?: emptySet(),
            lanProxyEnabled = prefs[Keys.LAN_PROXY_ENABLED] ?: false,
            localSocksPort = if (prefs[Keys.PORTS_CUSTOMIZED_V2] == true) {
                prefs[Keys.LOCAL_SOCKS_PORT] ?: 23080
            } else {
                val saved = prefs[Keys.LOCAL_SOCKS_PORT]
                if (saved == null || saved == 10808) 23080 else saved
            },
            localHttpPort = if (prefs[Keys.PORTS_CUSTOMIZED_V2] == true) {
                prefs[Keys.LOCAL_HTTP_PORT] ?: 23081
            } else {
                val saved = prefs[Keys.LOCAL_HTTP_PORT]
                if (saved == null || saved == 10809) 23081 else saved
            },
            upstreamProxyEnabled = prefs[Keys.UPSTREAM_PROXY_ENABLED] ?: false,
            upstreamProtocol = UpstreamProxyProtocol.fromName(prefs[Keys.UPSTREAM_PROTOCOL] ?: UpstreamProxyProtocol.HTTP.name),
            upstreamHost = prefs[Keys.UPSTREAM_HOST] ?: "",
            upstreamPort = prefs[Keys.UPSTREAM_PORT] ?: 8080,
            upstreamUsername = prefs[Keys.UPSTREAM_USERNAME] ?: "",
            upstreamPassword = prefs[Keys.UPSTREAM_PASSWORD] ?: "",
            upstreamSecret = prefs[Keys.UPSTREAM_SECRET] ?: "",
            mtprotoRoutingMode = MtprotoRoutingMode.fromKey(prefs[Keys.MTPROTO_ROUTING_MODE]),
            customDnsEnabled = prefs[Keys.CUSTOM_DNS_ENABLED] ?: false,
            customDnsServers = prefs[Keys.CUSTOM_DNS_SERVERS] ?: "",
            dnsHunterAutoResolveEnabled = prefs[Keys.DNS_HUNTER_AUTO_RESOLVE_ENABLED] ?: true,
            // When Auto Mode is active, both Frontings + Multi-Connection are always enabled
            domainFrontingEnabled = if (autoMode) true else (prefs[Keys.DOMAIN_FRONTING_ENABLED] ?: false),
            ipFrontingEnabled = if (autoMode) true else (prefs[Keys.IP_FRONTING_ENABLED] ?: false),
            multiConnectionEnabled = if (autoMode) true else (prefs[Keys.MULTI_CONNECTION_ENABLED] ?: false),
            multiConnectionCount = (prefs[Keys.MULTI_CONNECTION_COUNT] ?: cachedStrategy?.multiConnectionCount ?: 12).coerceIn(2, 24),
            muxEnabled = prefs[Keys.MUX_ENABLED] ?: true,
            muxConcurrency = (prefs[Keys.MUX_CONCURRENCY] ?: 8).coerceIn(2, 32),
            ipScanConcurrency = (prefs[Keys.IP_SCAN_CONCURRENCY] ?: 200).coerceIn(20, 1000),
            ipScanTimeoutMs = (prefs[Keys.IP_SCAN_TIMEOUT_MS] ?: 1000).coerceIn(0, 10_000),
            ipScanCustomized = prefs[Keys.IP_SCAN_CUSTOMIZED] ?: false,
            useIpv6Enabled = prefs[Keys.USE_IPV6_ENABLED] ?: true,
            prioritizeIpv6Enabled = (prefs[Keys.USE_IPV6_ENABLED] ?: true) &&
                (prefs[Keys.PRIORITIZE_IPV6_ENABLED] ?: true),
            frontingCdnProvider = cdn,
            frontingSniDomain = (prefs[Keys.FRONTING_SNI_DOMAIN] ?: cdn.defaultSni).let { savedSni ->
                if (cdn == FrontingCdnProvider.AKAMAI && savedSni.equals("a248.e.akamai.net", ignoreCase = true)) {
                    cdn.defaultSni
                } else {
                    savedSni
                }
            },
            frontingEmptySni = prefs[Keys.FRONTING_EMPTY_SNI] ?: false,
            frontingMeekHost = prefs[Keys.FRONTING_MEEK_HOST] ?: "",
            frontingCleanIp = prefs[Keys.FRONTING_CLEAN_IP] ?: cachedStrategy?.frontingCleanIp ?: "",
            frontingCustomCidr = prefs[Keys.FRONTING_CUSTOM_CIDR] ?: "",
            tunnelProtocolPreset = TunnelProtocolPreset.fromName(
                prefs[Keys.TUNNEL_PROTOCOL_PRESET]
                    ?: if (autoMode) TunnelProtocolPreset.FRONTED_MEEK.name else TunnelProtocolPreset.AUTO.name,
            ),
            tlsProfilePreset = TlsProfilePreset.fromName(
                prefs[Keys.TLS_PROFILE_PRESET]
                    ?: if (autoMode) TlsProfilePreset.RANDOMIZED.name else TlsProfilePreset.AUTO.name,
            ),
            dpiEvasionMode = DpiEvasionMode.fromKey(prefs[Keys.DPI_EVASION_MODE]),
            dpiFragmentSize = (prefs[Keys.DPI_FRAGMENT_SIZE] ?: 12).coerceIn(4, 32),
            dpiFragmentJitterMs = (prefs[Keys.DPI_FRAGMENT_JITTER_MS] ?: 2).coerceIn(0, 10),
            dpiAutoTlsRotate = prefs[Keys.DPI_AUTO_TLS_ROTATE] ?: true,
            networkLatencyMultiplier = (prefs[Keys.NETWORK_LATENCY_MULTIPLIER] ?: 3.0f).coerceIn(1.0f, 3.0f),
            disableTimeouts = prefs[Keys.DISABLE_TIMEOUTS] ?: false,
            customPsiphonConfigJson = prefs[Keys.CUSTOM_CONFIG_JSON] ?: "",
            embeddedServerEntries = prefs[Keys.EMBEDDED_SERVER_ENTRIES] ?: "",
        )
    }

    suspend fun setAutoModeEnabled(enabled: Boolean, deviceMaxTunnels: Int? = null) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.AUTO_MODE_ENABLED] = enabled
            if (enabled) {
                prefs[Keys.DOMAIN_FRONTING_ENABLED] = true
                prefs[Keys.IP_FRONTING_ENABLED] = true
                prefs[Keys.MULTI_CONNECTION_ENABLED] = true
                prefs[Keys.FRONTING_CDN_PROVIDER] = FrontingCdnProvider.AKAMAI.name
                if (deviceMaxTunnels != null) {
                    prefs[Keys.MULTI_CONNECTION_COUNT] = deviceMaxTunnels.coerceIn(2, 24)
                }
            }
        }
    }

    suspend fun setGhostModeEnabled(enabled: Boolean) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.GHOST_MODE_ENABLED] = enabled
        }
    }

    suspend fun setPsiphonInPsiphonEnabled(enabled: Boolean) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.PSIPHON_IN_PSIPHON_ENABLED] = enabled
            if (enabled) {
                prefs[Keys.PSIPHON_CLOUDFLARE_ENABLED] = false
            }
        }
    }

    suspend fun setPsiphonCloudflareEnabled(enabled: Boolean) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.PSIPHON_CLOUDFLARE_ENABLED] = enabled
            if (enabled) {
                prefs[Keys.PSIPHON_IN_PSIPHON_ENABLED] = false
            }
        }
    }

    suspend fun updateCloudflareWorkerSettings(
        workerUrl: String,
        cleanIp: String,
        proxyIpDomain: String,
        workerSecret: String = "",
        nat64Preset: Nat64Preset? = null,
    ) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.CF_WORKER_URL] = workerUrl.trim()
            prefs[Keys.CF_CLEAN_IP] = cleanIp.trim()
            prefs[Keys.CF_PROXYIP_DOMAIN] = proxyIpDomain.trim().ifBlank { "Bpb.yousef.isegaro.com" }
            prefs[Keys.CF_WORKER_SECRET] = workerSecret.trim()
            if (nat64Preset != null) {
                prefs[Keys.CF_NAT64_PRESET] = nat64Preset.key
            }
        }
    }

    suspend fun setCfNat64Preset(preset: Nat64Preset) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.CF_NAT64_PRESET] = preset.key
        }
    }

    suspend fun setCfSelectedCountry(country: String, selectedProxyIp: String = "") {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.CF_SELECTED_COUNTRY] = country.trim()
            prefs[Keys.CF_SELECTED_PROXY_IP] = selectedProxyIp.trim()
        }
    }

    suspend fun setCfSelectedProxyIp(proxyIp: String) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.CF_SELECTED_PROXY_IP] = proxyIp.trim()
        }
    }

    suspend fun saveCfCachedProxyGroupsJson(json: String) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.CF_CACHED_PROXY_GROUPS_JSON] = json
        }
    }

    suspend fun updateDpiEvasionSettings(
        mode: DpiEvasionMode,
        fragmentSize: Int,
        jitterMs: Int,
        autoTlsRotate: Boolean,
    ) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.DPI_EVASION_MODE] = mode.key
            prefs[Keys.DPI_FRAGMENT_SIZE] = fragmentSize.coerceIn(4, 32)
            prefs[Keys.DPI_FRAGMENT_JITTER_MS] = jitterMs.coerceIn(0, 10)
            prefs[Keys.DPI_AUTO_TLS_ROTATE] = autoTlsRotate
        }
    }

    suspend fun setRealDelayHost(host: String) {
        val clean = host.trim().ifBlank { "google.com" }
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.REAL_DELAY_HOST] = clean
        }
    }

    suspend fun setWavingFlagBackgroundEnabled(enabled: Boolean) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.WAVING_FLAG_BG_ENABLED] = enabled
        }
    }

    suspend fun setNotificationFlagIconEnabled(enabled: Boolean) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.NOTIFICATION_FLAG_ICON_ENABLED] = enabled
        }
    }

    suspend fun getLastSuccessfulAutoStrategy(): CachedAutoStrategy? {
        val raw = context.phoenixDataStore.data.map { it[Keys.LAST_SUCCESSFUL_AUTO_STRATEGY_JSON] }.first()
        return CachedAutoStrategy.fromJsonString(raw)
    }

    suspend fun saveLastSuccessfulAutoStrategy(strategy: CachedAutoStrategy) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.LAST_SUCCESSFUL_AUTO_STRATEGY_JSON] = strategy.toJsonString()
            if (strategy.lastConnectedRegion.isNotBlank()) {
                prefs[Keys.LAST_CONNECTED_REGION] = strategy.lastConnectedRegion.trim().uppercase()
            }
        }
    }

    suspend fun syncWinningAutoStrategyToSettings(strategy: CachedAutoStrategy) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.DOMAIN_FRONTING_ENABLED] = strategy.domainFrontingEnabled
            prefs[Keys.IP_FRONTING_ENABLED] = strategy.ipFrontingEnabled
            prefs[Keys.MULTI_CONNECTION_ENABLED] = strategy.multiConnectionEnabled
            prefs[Keys.MULTI_CONNECTION_COUNT] = strategy.multiConnectionCount.coerceIn(1, 24)
            prefs[Keys.MUX_ENABLED] = strategy.muxEnabled
            prefs[Keys.MUX_CONCURRENCY] = strategy.muxConcurrency.coerceIn(2, 32)
            prefs[Keys.FRONTING_CDN_PROVIDER] = strategy.frontingCdnProvider.name
            prefs[Keys.FRONTING_SNI_DOMAIN] = strategy.frontingSniDomain
            prefs[Keys.FRONTING_EMPTY_SNI] = strategy.frontingEmptySni
            if (strategy.frontingMeekHost.isNotBlank()) {
                prefs[Keys.FRONTING_MEEK_HOST] = strategy.frontingMeekHost.trim()
            }
            if (strategy.frontingCleanIp.isNotBlank()) {
                prefs[Keys.FRONTING_CLEAN_IP] = strategy.frontingCleanIp
            }
            prefs[Keys.TUNNEL_PROTOCOL_PRESET] = strategy.tunnelProtocolPreset.name
            prefs[Keys.TLS_PROFILE_PRESET] = strategy.tlsProfilePreset.name
            prefs[Keys.NETWORK_LATENCY_MULTIPLIER] = strategy.networkLatencyMultiplier.coerceIn(1.0f, 3.0f)
            prefs[Keys.DISABLE_TIMEOUTS] = strategy.disableTimeouts
            prefs[Keys.DPI_EVASION_MODE] = strategy.dpiEvasionMode.key
            prefs[Keys.DPI_FRAGMENT_SIZE] = strategy.dpiFragmentSize.coerceIn(2, 32)
            prefs[Keys.DPI_FRAGMENT_JITTER_MS] = strategy.dpiFragmentJitterMs.coerceIn(0, 10)
            prefs[Keys.DPI_AUTO_TLS_ROTATE] = strategy.dpiAutoTlsRotate
            if (strategy.customDnsEnabled && strategy.customDnsServers.isNotBlank()) {
                prefs[Keys.CUSTOM_DNS_ENABLED] = true
                prefs[Keys.CUSTOM_DNS_SERVERS] = strategy.customDnsServers.trim()
            }
            if (strategy.lastConnectedRegion.isNotBlank()) {
                prefs[Keys.LAST_CONNECTED_REGION] = strategy.lastConnectedRegion.trim().uppercase()
            }
        }
    }

    suspend fun getLastConnectedRegion(): String {
        return context.phoenixDataStore.data.map { prefs ->
            val direct = prefs[Keys.LAST_CONNECTED_REGION].orEmpty().trim().uppercase()
            if (direct.isNotBlank()) direct
            else CachedAutoStrategy.fromJsonString(prefs[Keys.LAST_SUCCESSFUL_AUTO_STRATEGY_JSON])?.lastConnectedRegion.orEmpty()
        }.first()
    }

    suspend fun saveLastConnectedRegion(regionCode: String) {
        val clean = regionCode.trim().uppercase()
        if (clean.isBlank()) return
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.LAST_CONNECTED_REGION] = clean
            val existing = CachedAutoStrategy.fromJsonString(prefs[Keys.LAST_SUCCESSFUL_AUTO_STRATEGY_JSON])
            if (existing != null && existing.lastConnectedRegion != clean) {
                prefs[Keys.LAST_SUCCESSFUL_AUTO_STRATEGY_JSON] = existing.copy(lastConnectedRegion = clean).toJsonString()
            }
        }
    }

    suspend fun getSavedSuccessfulIps(): List<String> {
        return context.phoenixDataStore.data.map { prefs ->
            val raw = prefs[Keys.SAVED_SUCCESSFUL_IPS].orEmpty()
            raw.split(',', '\n', ';', ' ')
                .map { NetworkUtils.normalizeIpLiteral(it) }
                .filter { it.isNotEmpty() }
                .distinct()
        }.first()
    }

    /**
     * Persists scanned clean IPs (IPv4 & IPv6) from a successful connection into durable storage,
     * promoting the newly proven IPs to the front of the list while retaining previously proven IPs
     * up to [maxStored]. Never overwrites existing saved IPs with an empty list.
     */
    suspend fun recordSuccessfulScannedIps(
        winningIps: List<String>,
        provider: FrontingCdnProvider = FrontingCdnProvider.AKAMAI,
        syncFrontingEnabled: Boolean = true,
        maxStored: Int = 80,
    ): List<String> {
        val fresh = winningIps.map { NetworkUtils.normalizeIpLiteral(it) }.filter { it.isNotEmpty() }.distinct()
        if (fresh.isEmpty()) return getSavedSuccessfulIps()
        var mergedResult: List<String> = fresh
        context.phoenixDataStore.edit { prefs ->
            val existingBank = prefs[Keys.SAVED_SUCCESSFUL_IPS].orEmpty()
                .split(',', '\n', ';', ' ')
                .map { NetworkUtils.normalizeIpLiteral(it) }
                .filter { it.isNotEmpty() }
            val existingFronting = prefs[Keys.FRONTING_CLEAN_IP].orEmpty()
                .split(',', '\n', ';', ' ')
                .map { NetworkUtils.normalizeIpLiteral(it) }
                .filter { it.isNotEmpty() }
            val merged = (fresh + existingBank + existingFronting)
                .distinct()
                .take(maxStored.coerceIn(16, 128))
            mergedResult = merged
            val serialized = merged.joinToString("\n")
            prefs[Keys.SAVED_SUCCESSFUL_IPS] = serialized
            prefs[Keys.FRONTING_CLEAN_IP] = serialized
            prefs[Keys.FRONTING_CDN_PROVIDER] = provider.name
            if (syncFrontingEnabled) {
                prefs[Keys.IP_FRONTING_ENABLED] = true
                if (merged.size >= 2) {
                    prefs[Keys.MULTI_CONNECTION_ENABLED] = true
                }
            }
        }
        return mergedResult
    }

    suspend fun clearLastSuccessfulAutoStrategy() {
        context.phoenixDataStore.edit {
            it.remove(Keys.LAST_SUCCESSFUL_AUTO_STRATEGY_JSON)
            it.remove(Keys.LAST_CONNECTED_REGION)
            it.remove(Keys.SAVED_SUCCESSFUL_IPS)
        }
    }

    suspend fun setLanguagePreference(pref: LanguagePreference) {
        context.phoenixDataStore.edit { it[Keys.LANGUAGE_PREF] = pref.code }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.phoenixDataStore.edit { it[Keys.THEME_MODE] = mode.key }
    }

    suspend fun setColorPalette(palette: PhoenixColorPalette) {
        context.phoenixDataStore.edit { it[Keys.COLOR_PALETTE] = palette.key }
    }

    suspend fun setEgressRegion(regionCode: String) {
        val clean = regionCode.trim().uppercase()
        context.phoenixDataStore.edit {
            it[Keys.EGRESS_REGION] = if (clean == "IL" || clean == "IR") "" else clean
        }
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
            prefs[Keys.PORTS_CUSTOMIZED_V2] = true
        }
    }

    suspend fun updateUpstreamProxy(
        enabled: Boolean,
        protocol: UpstreamProxyProtocol,
        host: String,
        port: Int,
        username: String,
        password: String,
        secret: String = "",
        mtprotoRoutingMode: MtprotoRoutingMode? = null,
    ) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.UPSTREAM_PROXY_ENABLED] = enabled
            prefs[Keys.UPSTREAM_PROTOCOL] = protocol.name
            prefs[Keys.UPSTREAM_HOST] = host.trim()
            prefs[Keys.UPSTREAM_PORT] = port.coerceIn(1, 65535)
            prefs[Keys.UPSTREAM_USERNAME] = username.trim()
            prefs[Keys.UPSTREAM_PASSWORD] = password
            prefs[Keys.UPSTREAM_SECRET] = MtprotoProxyUtils.normalizeSecretToHex(secret)
            if (mtprotoRoutingMode != null) {
                prefs[Keys.MTPROTO_ROUTING_MODE] = mtprotoRoutingMode.key
            }
        }
    }

    suspend fun setMtprotoRoutingMode(mode: MtprotoRoutingMode) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.MTPROTO_ROUTING_MODE] = mode.key
        }
    }

    suspend fun updateCustomDns(enabled: Boolean, servers: String) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.CUSTOM_DNS_ENABLED] = enabled
            prefs[Keys.CUSTOM_DNS_SERVERS] = servers.trim()
        }
    }

    suspend fun toggleCustomDnsResolver(ip: String) {
        val clean = NetworkUtils.normalizeIpLiteral(ip)
        if (!DnsHunterEngine.isValidIpv4Literal(clean)) return
        context.phoenixDataStore.edit { prefs ->
            val current = DnsHunterEngine.parseIpv4StringList(prefs[Keys.CUSTOM_DNS_SERVERS].orEmpty()).toMutableList()
            if (clean in current) {
                current.remove(clean)
            } else {
                current.add(0, clean)
            }
            prefs[Keys.CUSTOM_DNS_SERVERS] = current.distinct().take(6).joinToString("\n")
            if (current.isNotEmpty()) {
                prefs[Keys.CUSTOM_DNS_ENABLED] = true
            }
        }
    }

    suspend fun setDnsHunterAutoResolveEnabled(enabled: Boolean) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.DNS_HUNTER_AUTO_RESOLVE_ENABLED] = enabled
        }
    }

    /**
     * Atomically binds winning DNS resolver(s) + their pinged Akamai SNIs + any verified edge IPs
     * so Phoenix routes Akamai Domain Fronting directly through the selected DNS server(s).
     */
    suspend fun applyDnsBridgeConfig(
        dnsServers: List<String>,
        winningSnis: List<String>,
        verifiedEdgeIps: List<String>,
        useDnsDirectFronting: Boolean,
    ) {
        val cleanDns = dnsServers
            .map { NetworkUtils.normalizeIpLiteral(it) }
            .filter { DnsHunterEngine.isValidIpv4Literal(it) }
            .distinct()
            .take(6)
        val cleanSnis = winningSnis
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(8)
        val cleanEdges = verifiedEdgeIps
            .map { NetworkUtils.normalizeIpLiteral(it) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(40)
        if (cleanDns.isEmpty()) return

        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.CUSTOM_DNS_ENABLED] = true
            prefs[Keys.CUSTOM_DNS_SERVERS] = cleanDns.joinToString("\n")
            prefs[Keys.DOMAIN_FRONTING_ENABLED] = true
            prefs[Keys.FRONTING_CDN_PROVIDER] = FrontingCdnProvider.AKAMAI.name
            prefs[Keys.FRONTING_EMPTY_SNI] = false
            if (cleanSnis.isNotEmpty()) {
                prefs[Keys.FRONTING_SNI_DOMAIN] = cleanSnis.joinToString(",")
            }
            if (useDnsDirectFronting || cleanEdges.isEmpty()) {
                prefs[Keys.IP_FRONTING_ENABLED] = false
            } else {
                prefs[Keys.IP_FRONTING_ENABLED] = true
                prefs[Keys.FRONTING_CLEAN_IP] = cleanEdges.joinToString("\n")
                val existingSaved = prefs[Keys.SAVED_SUCCESSFUL_IPS].orEmpty()
                    .split(',', '\n', ';', ' ')
                    .map { NetworkUtils.normalizeIpLiteral(it) }
                    .filter { it.isNotEmpty() }
                prefs[Keys.SAVED_SUCCESSFUL_IPS] = (cleanEdges + existingSaved).distinct().take(80).joinToString("\n")
                if (cleanEdges.size >= 2) {
                    prefs[Keys.MULTI_CONNECTION_ENABLED] = true
                    prefs[Keys.MULTI_CONNECTION_COUNT] = cleanEdges.size.coerceIn(2, 8)
                }
            }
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

    suspend fun updateMultiConnection(enabled: Boolean, count: Int) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.MULTI_CONNECTION_ENABLED] = enabled
            prefs[Keys.MULTI_CONNECTION_COUNT] = count.coerceIn(2, 24)
        }
    }

    suspend fun updateMuxSettings(enabled: Boolean, concurrency: Int) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.MUX_ENABLED] = enabled
            prefs[Keys.MUX_CONCURRENCY] = concurrency.coerceIn(2, 32)
        }
    }

    suspend fun setIpScanConcurrency(concurrency: Int) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.IP_SCAN_CONCURRENCY] = concurrency.coerceIn(20, 1000)
            prefs[Keys.IP_SCAN_CUSTOMIZED] = true
        }
    }

    suspend fun setIpScanTimeoutMs(timeoutMs: Int) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.IP_SCAN_TIMEOUT_MS] = timeoutMs.coerceIn(0, 10_000)
            prefs[Keys.IP_SCAN_CUSTOMIZED] = true
        }
    }

    suspend fun resetIpScanDefaults() {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.IP_SCAN_CONCURRENCY] = 200
            prefs[Keys.IP_SCAN_TIMEOUT_MS] = 1000
            prefs[Keys.IP_SCAN_CUSTOMIZED] = false
        }
    }

    suspend fun setUseIpv6Enabled(enabled: Boolean) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.USE_IPV6_ENABLED] = enabled
            if (!enabled) {
                prefs[Keys.PRIORITIZE_IPV6_ENABLED] = false
            }
        }
    }

    suspend fun setPrioritizeIpv6Enabled(enabled: Boolean) {
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.PRIORITIZE_IPV6_ENABLED] = enabled
            if (enabled) {
                prefs[Keys.USE_IPV6_ENABLED] = true
            }
        }
    }

    suspend fun toggleScannedFrontingIp(ip: String, provider: FrontingCdnProvider, multiMode: Boolean) {
        val clean = ip.trim()
        if (clean.isBlank()) return
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.IP_FRONTING_ENABLED] = true
            prefs[Keys.FRONTING_CDN_PROVIDER] = provider.name
            if (multiMode) {
                val existing = (prefs[Keys.FRONTING_CLEAN_IP] ?: "")
                    .split(',', '\n', ';', ' ')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toMutableList()
                if (clean in existing) {
                    existing.remove(clean)
                } else {
                    existing.add(clean)
                }
                prefs[Keys.FRONTING_CLEAN_IP] = existing.distinct().joinToString("\n")
            } else {
                prefs[Keys.FRONTING_CLEAN_IP] = clean
            }
        }
    }

    suspend fun applyMultipleScannedIps(ips: List<String>, provider: FrontingCdnProvider) {
        val distinct = ips.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (distinct.isEmpty()) return
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.IP_FRONTING_ENABLED] = true
            prefs[Keys.MULTI_CONNECTION_ENABLED] = true
            prefs[Keys.FRONTING_CDN_PROVIDER] = provider.name
            prefs[Keys.FRONTING_CLEAN_IP] = distinct.joinToString("\n")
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

    suspend fun getLastConnectDurationMs(): Long? {
        val v = context.phoenixDataStore.data.first()[Keys.LAST_CONNECT_DURATION_MS] ?: return null
        return v.takeIf { it > 0L }
    }

    suspend fun saveLastConnectDurationMs(durationMs: Long) {
        if (durationMs <= 0L) return
        context.phoenixDataStore.edit { prefs ->
            prefs[Keys.LAST_CONNECT_DURATION_MS] = durationMs
        }
    }

    suspend fun resetAllSettings() {
        context.phoenixDataStore.edit { prefs ->
            prefs.clear()
        }
    }
}
