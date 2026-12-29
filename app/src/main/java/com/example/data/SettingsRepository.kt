package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.AppLanguage
import com.example.model.PerAppMode
import com.example.model.PhoenixSettings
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
        val CUSTOM_CONFIG_JSON = stringPreferencesKey("custom_config_json")
        val EMBEDDED_SERVER_ENTRIES = stringPreferencesKey("embedded_server_entries")
        val USE_DARK_THEME = booleanPreferencesKey("use_dark_theme")
    }

    val settingsFlow: Flow<PhoenixSettings> = context.phoenixDataStore.data.map { prefs ->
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
