package com.example.model

import java.util.Locale

enum class AppLanguage(
    val code: String,
    val shortBadge: String,
    val nativeName: String,
    val isRtl: Boolean,
) {
    FA("fa", "FA", "فارسی", true),
    EN("en", "EN", "English", false),
    ZH("zh", "中文", "中文", false),
    RU("ru", "RU", "Русский", false);

    companion object {
        fun fromCode(code: String): AppLanguage =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: EN

        fun fromSystemLocale(locale: Locale = Locale.getDefault()): AppLanguage {
            return when (locale.language.lowercase(Locale.US)) {
                "fa", "prs", "ps" -> FA
                "zh" -> ZH
                "ru", "be", "kk" -> RU
                else -> EN
            }
        }
    }
}

enum class LanguagePreference(val code: String) {
    SYSTEM("system"),
    FA("fa"),
    EN("en"),
    ZH("zh"),
    RU("ru");

    fun resolve(locale: Locale = Locale.getDefault()): AppLanguage = when (this) {
        SYSTEM -> AppLanguage.fromSystemLocale(locale)
        FA -> AppLanguage.FA
        EN -> AppLanguage.EN
        ZH -> AppLanguage.ZH
        RU -> AppLanguage.RU
    }

    companion object {
        fun fromCode(code: String?): LanguagePreference =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: SYSTEM
    }
}

enum class ThemeMode(val key: String) {
    SYSTEM("system"),
    DARK("dark"),
    LIGHT("light");

    companion object {
        fun fromKey(key: String?): ThemeMode =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: SYSTEM
    }
}

enum class PhoenixColorPalette(
    val key: String,
    val swatchPrimaryHex: Long,
    val swatchSecondaryHex: Long,
) {
    EMBER("ember", 0xFFFF5E2B, 0xFFFFB732),
    CYBER_CYAN("cyber_cyan", 0xFF00D4FF, 0xFF2CEAA3),
    ROYAL_VIOLET("royal_violet", 0xFF9D6CFF, 0xFFFF6B9D),
    EMERALD_PULSE("emerald_pulse", 0xFF10D98E, 0xFF38BDF8),
    CRIMSON_GOLD("crimson_gold", 0xFFF43F5E, 0xFFF59E0B),
    OCEAN_COBALT("ocean_cobalt", 0xFF3B82F6, 0xFF06B6D4);

    companion object {
        fun fromKey(key: String?): PhoenixColorPalette =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: EMBER
    }
}

enum class PerAppMode {
    ALL_APPS,
    PROXY_SELECTED,
    BYPASS_SELECTED,
}

enum class UpstreamProxyProtocol(val scheme: String, val label: String) {
    HTTP("http", "HTTP"),
    HTTPS("https", "HTTPS"),
    SOCKS5("socks5", "SOCKS5"),
    MTPROTO("mtproto", "MTProto");

    companion object {
        fun fromName(name: String): UpstreamProxyProtocol =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: HTTP
    }
}

enum class MtprotoRoutingMode(val key: String) {
    UPSTREAM_PSIPHON("upstream"),
    DIRECT_NO_PSIPHON("direct");

    companion object {
        fun fromKey(raw: String?): MtprotoRoutingMode =
            entries.firstOrNull {
                it.key.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true)
            } ?: UPSTREAM_PSIPHON
    }
}

enum class TunnelProtocolPreset(
    val label: String,
    val psiphonProtocols: List<String>,
) {
    AUTO("AUTO", emptyList()),
    FRONTED_MEEK(
        "FRONTED-MEEK",
        listOf(
            "FRONTED-MEEK-OSSH",
            "FRONTED-MEEK-HTTP-OSSH",
            "FRONTED-MEEK-QUIC-OSSH",
        ),
    ),
    UNFRONTED_MEEK(
        "MEEK",
        listOf(
            "UNFRONTED-MEEK-OSSH",
            "UNFRONTED-MEEK-HTTPS-OSSH",
            "UNFRONTED-MEEK-SESSION-TICKET-OSSH",
        ),
    ),
    OSSH("OSSH", listOf("OSSH", "SSH")),
    TLS_OSSH("TLS-OSSH", listOf("TLS-OSSH")),
    QUIC("QUIC", listOf("QUIC-OSSH", "FRONTED-MEEK-QUIC-OSSH")),
    INPROXY(
        "INPROXY",
        listOf(
            "INPROXY-WEBRTC-OSSH",
            "INPROXY-WEBRTC-UNFRONTED-MEEK-OSSH",
            "INPROXY-WEBRTC-UNFRONTED-MEEK-HTTPS-OSSH",
            "INPROXY-WEBRTC-FRONTED-MEEK-OSSH",
            "INPROXY-WEBRTC-FRONTED-MEEK-HTTP-OSSH",
        ),
    );

    companion object {
        fun fromName(name: String): TunnelProtocolPreset =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: AUTO
    }
}

enum class TlsProfilePreset(
    val label: String,
    val psiphonProfileName: String,
) {
    AUTO("Auto", ""),
    CHROME("Chrome", "Chrome120"),
    FIREFOX("Firefox", "Firefox120"),
    SAFARI_IOS("iOS Safari", "iOS14"),
    RANDOMIZED("Randomized", "Randomized");

    companion object {
        fun fromName(name: String): TlsProfilePreset =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: AUTO
    }
}

enum class DpiEvasionMode(val key: String) {
    OFF("off"),
    FRAGMENT("fragment"),
    STEALTH("stealth"),
    ANF("anf"),
    TSFI("tsfi"),
    ANF_TSFI("anf_tsfi");

    companion object {
        fun fromKey(key: String?): DpiEvasionMode =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: FRAGMENT
    }
}

enum class Nat64Preset(
    val key: String,
    val label: String,
    val prefix: String,
) {
    DISABLED("disabled", "Disabled (Worker-side)", ""),
    NETHERLAND("nl", "Netherland NAT64 (/96)", "2a02:0898:0146:0064::"),
    USA_1("us1", "USA NAT64 #1 (/96)", "2602:fc59:00b0:0064::"),
    USA_2("us2", "USA NAT64 #2 (/96)", "2602:fc59:0011:0064::");

    companion object {
        fun fromKey(key: String?): Nat64Preset =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: DISABLED
    }
}

enum class FrontingCdnProvider(
    val label: String,
    val defaultSni: String,
    val sniPresets: List<String>,
    val iranSniPresets: List<String>,
    val priorityCidrs: List<String>,
    val allCidrs: List<String>,
    val ipv6Cidrs: List<String>,
) {
    AKAMAI(
        label = "Akamai",
        defaultSni = "www.adobe.com",
        sniPresets = listOf(
            "www.adobe.com",
            "www.apple.com",
            "www.microsoft.com",
            "www.nvidia.com",
        ),
        // Live Akamai Iran domains from BuiltWith (trends.builtwith.com/websitelist/Akamai/Iran)
        iranSniPresets = listOf(
            "karangmotor.ir",
            "adco.ir",
            "niazstock.ir",
            "niktik.com",
            "iranarzdigital.com",
            "beedigimahal.ir",
            "iran-tecnoceramic.com",
            "titrazh.net",
            "academyapply.com",
            "iran89.com",
            "aligivshadi.ir",
            "amitismedtour.com",
            "dornatech.ir",
            "nobody999.ir",
            "goosfandnabashim.ir",
            "rbmk2.ir",
            "kianfood.com",
            "kgchem.ir",
            "navnegar.ir",
            "gamsteel.co",
        ),
        priorityCidrs = AkamaiIpRanges.PRIORITY_CIDRS,
        allCidrs = AkamaiIpRanges.ALL_CIDRS,
        ipv6Cidrs = AkamaiIpRanges.IPV6_CIDRS,
    );

    val allScanSnis: List<String>
        get() = (sniPresets + iranSniPresets).distinct()

    companion object {
        fun fromName(name: String): FrontingCdnProvider = AKAMAI
    }
}

data class ScannedIpResult(
    val ip: String,
    val cidr: String,
    val provider: FrontingCdnProvider,
    val latencyMs: Long,
    val httpStatus: Int,
    val serverHeader: String,
    val isClusterMatch: Boolean,
    val matchedSni: String = "",
    val uploadSpeedKbps: Long? = null,
    val isTestingUpload: Boolean = false,
    val uploadError: String? = null,
)

data class IpScanProgress(
    val isScanning: Boolean = false,
    val scannedCount: Int = 0,
    val totalCount: Int = 0,
    val cleanCount: Int = 0,
    val currentIp: String = "",
    val results: List<ScannedIpResult> = emptyList(),
    val lastError: String? = null,
)

data class ServerProbeResult(
    val ip: String,
    val regionCode: String,
    val port: Int,
    val transportLabel: String,
    val reachable: Boolean,
    val latencyMs: Long,
    val isFronted: Boolean = false,
)

data class CountryProbeResult(
    val regionCode: String,
    val reachable: Boolean,
    val latencyMs: Long,
    val transportLabel: String = "",
    val bestServerIp: String = "",
    val serverCount: Int = 0,
    val reachableServerCount: Int = 0,
    val reachableServerIps: List<String> = emptyList(),
    val serverResults: List<ServerProbeResult> = emptyList(),
    val hasFrontedEntries: Boolean = false,
)

data class CountryRaceState(
    val isTesting: Boolean = false,
    val targetRegionCode: String = "",
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val reachableCount: Int = 0,
    val testedServersCount: Int = 0,
    val totalServersCount: Int = 0,
    val reachableServersCount: Int = 0,
    val fastestRegionCode: String = "",
    val fastestLatencyMs: Long = 0L,
    val resultsByRegion: Map<String, CountryProbeResult> = emptyMap(),
)

enum class TunnelStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    GHOST_STANDBY,
    WAITING_FOR_NETWORK,
    STOPPING,
    ERROR,
}

enum class LogLevel {
    INFO,
    TUNNEL,
    WARN,
    ERROR,
}

data class LogEntry(
    val id: Long,
    val timestamp: String,
    val level: LogLevel,
    val message: String,
)

data class InstalledAppInfo(
    val packageName: String,
    val label: String,
    val isManualEntry: Boolean = false,
)

data class CloudflareProxyCountryGroup(
    val countryLabel: String,
    val regionCode: String,
    val proxies: List<String>,
    val ipPings: Map<String, Int?> = emptyMap(),
) {
    fun bestPingMs(): Int? = ipPings.values.filterNotNull().minOrNull()

    companion object {
        fun toJsonListString(groups: List<CloudflareProxyCountryGroup>): String {
            val arr = org.json.JSONArray()
            groups.forEach { g ->
                val pingsObj = org.json.JSONObject()
                g.ipPings.forEach { (ip, ms) ->
                    pingsObj.put(ip, ms ?: -1)
                }
                val obj = org.json.JSONObject().apply {
                    put("countryLabel", g.countryLabel)
                    put("regionCode", g.regionCode)
                    put("proxies", org.json.JSONArray(g.proxies))
                    put("ipPings", pingsObj)
                }
                arr.put(obj)
            }
            return arr.toString()
        }

        fun fromJsonListString(raw: String?): List<CloudflareProxyCountryGroup> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = org.json.JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val label = obj.optString("countryLabel").trim()
                        val code = obj.optString("regionCode").trim().uppercase(Locale.US)
                        val pArr = obj.optJSONArray("proxies")
                        val proxies = buildList {
                            if (pArr != null) {
                                for (j in 0 until pArr.length()) {
                                    val p = pArr.optString(j).trim()
                                    if (p.isNotEmpty()) add(p)
                                }
                            }
                        }
                        val pingsMap = LinkedHashMap<String, Int?>()
                        val pingsObj = obj.optJSONObject("ipPings")
                        if (pingsObj != null) {
                            val keys = pingsObj.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                val v = pingsObj.optInt(k, -1)
                                pingsMap[k] = if (v >= 0) v else null
                            }
                        }
                        if (label.isNotEmpty() && proxies.isNotEmpty() &&
                            !code.equals("IL", ignoreCase = true) && !code.equals("IR", ignoreCase = true)
                        ) {
                            add(CloudflareProxyCountryGroup(label, code, proxies, pingsMap))
                        }
                    }
                }
            }.getOrDefault(emptyList())
        }
    }
}

sealed class CfProxyScanState {
    data object Idle : CfProxyScanState()
    data object Scanning : CfProxyScanState()
    data class PingingCountry(val countryCode: String) : CfProxyScanState()
    data class Success(val totalIps: Int, val countryCount: Int) : CfProxyScanState()
    data class Failure(val reason: String) : CfProxyScanState()
}

data class PhoenixSettings(
    val autoModeEnabled: Boolean = true,
    val psiphonInPsiphonEnabled: Boolean = false,
    val psiphonCloudflareEnabled: Boolean = false,
    val cfWorkerUrl: String = "",
    val cfWorkerSecret: String = "",
    val cfCleanIp: String = "",
    val cfProxyIpDomain: String = "Bpb.yousef.isegaro.com",
    val cfSelectedCountry: String = "",
    val cfSelectedProxyIp: String = "",
    val cfNat64Preset: Nat64Preset = Nat64Preset.DISABLED,
    val cfCachedProxyGroupsJson: String = "",
    val realDelayHost: String = "google.com",
    val wavingFlagBackgroundEnabled: Boolean = true,
    val notificationFlagIconEnabled: Boolean = true,
    val ghostModeEnabled: Boolean = true,
    val lastConnectedRegion: String = "",
    val languagePreference: LanguagePreference = LanguagePreference.SYSTEM,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val colorPalette: PhoenixColorPalette = PhoenixColorPalette.EMBER,
    val egressRegion: String = "",
    val perAppMode: PerAppMode = PerAppMode.ALL_APPS,
    val selectedPackages: Set<String> = emptySet(),
    val manualPackages: Set<String> = emptySet(),
    val lanProxyEnabled: Boolean = false,
    val localSocksPort: Int = 23080,
    val localHttpPort: Int = 23081,
    val upstreamProxyEnabled: Boolean = false,
    val upstreamProtocol: UpstreamProxyProtocol = UpstreamProxyProtocol.HTTP,
    val upstreamHost: String = "",
    val upstreamPort: Int = 8080,
    val upstreamUsername: String = "",
    val upstreamPassword: String = "",
    val upstreamSecret: String = "",
    val mtprotoRoutingMode: MtprotoRoutingMode = MtprotoRoutingMode.UPSTREAM_PSIPHON,
    // Intranet Blackout Survival Mode & Custom Tunnel DNS
    val customDnsEnabled: Boolean = false,
    val customDnsServers: String = "",
    val intranetSurvivalModeEnabled: Boolean = false,
    // Domain Fronting, IP Fronting & Multi-Connection (default ON for Auto Mode)
    val domainFrontingEnabled: Boolean = true,
    val ipFrontingEnabled: Boolean = true,
    val multiConnectionEnabled: Boolean = true,
    val multiConnectionCount: Int = 8,
    val muxEnabled: Boolean = true,
    val muxConcurrency: Int = 8,
    val ipScanConcurrency: Int = 200,
    val ipScanTimeoutMs: Int = 1000,
    val ipScanCustomized: Boolean = false,
    val useIpv6Enabled: Boolean = true,
    val prioritizeIpv6Enabled: Boolean = true,
    val frontingCdnProvider: FrontingCdnProvider = FrontingCdnProvider.AKAMAI,
    val frontingSniDomain: String = "www.apple.com",
    val frontingEmptySni: Boolean = false,
    val frontingMeekHost: String = "",
    val frontingCleanIp: String = "",
    val frontingCustomCidr: String = "",
    // Protocol, TLS & Anti-DPI Evasion Engine
    val tunnelProtocolPreset: TunnelProtocolPreset = TunnelProtocolPreset.FRONTED_MEEK,
    val tlsProfilePreset: TlsProfilePreset = TlsProfilePreset.RANDOMIZED,
    val dpiEvasionMode: DpiEvasionMode = DpiEvasionMode.STEALTH,
    val dpiFragmentSize: Int = 6,
    val dpiFragmentJitterMs: Int = 2,
    val dpiAutoTlsRotate: Boolean = true,
    val networkLatencyMultiplier: Float = 3.0f,
    val disableTimeouts: Boolean = false,
    val customPsiphonConfigJson: String = "",
    val embeddedServerEntries: String = "",
) {
    val isDoubleHopActive: Boolean
        get() = psiphonInPsiphonEnabled || psiphonCloudflareEnabled

    val isMtprotoDirectMode: Boolean
        get() = upstreamProxyEnabled &&
            upstreamProtocol == UpstreamProxyProtocol.MTPROTO &&
            mtprotoRoutingMode == MtprotoRoutingMode.DIRECT_NO_PSIPHON &&
            upstreamHost.isNotBlank() &&
            upstreamPort in 1..65535

    fun parsedCfProxyGroups(): List<CloudflareProxyCountryGroup> =
        CloudflareProxyCountryGroup.fromJsonListString(cfCachedProxyGroupsJson)
    val language: AppLanguage
        get() = languagePreference.resolve()

    fun parsedCleanFrontingIps(): List<String> = frontingCleanIp
        .split(',', '\n', ';', ' ')
        .map { it.trim().removePrefix("[").removeSuffix("]").substringBefore('%').trim() }
        .filter { it.isNotEmpty() }
        .distinct()

    fun parsedCustomDnsServers(): List<String> = customDnsServers
        .split(',', '\n', ';', ' ')
        .map { it.trim().removePrefix("[").removeSuffix("]").substringBefore('%').trim() }
        .filter { ip ->
            val parts = ip.split('.')
            parts.size == 4 && parts.all { p -> p.toIntOrNull() in 0..255 }
        }
        .distinct()

    /**
     * Returns the Psiphon-compatible `UpstreamProxyURL` (HTTP/HTTPS/SOCKS5 only).
     * For Telegram MTProto upstream proxies, returns empty so Psiphon keeps its own tunnel healthy
     * while MTProto FakeTLS SNI & Telegram DC handling operate natively.
     */
    fun buildUpstreamProxyUrl(maskPassword: Boolean = false): String {
        if (!upstreamProxyEnabled || upstreamHost.isBlank() || upstreamPort !in 1..65535) return ""
        if (upstreamProtocol == UpstreamProxyProtocol.MTPROTO) return ""
        val cleanHost = upstreamHost.trim()
        val authPart = if (upstreamUsername.isNotBlank()) {
            val user = upstreamUsername.trim()
            if (upstreamPassword.isNotBlank()) {
                val pass = if (maskPassword) "••••" else upstreamPassword
                "$user:$pass@"
            } else {
                "$user@"
            }
        } else {
            ""
        }
        return "${upstreamProtocol.scheme}://$authPart$cleanHost:$upstreamPort"
    }

    /**
     * User-facing display URI for all upstream proxy types including Telegram MTProto (`tg://proxy?...`).
     */
    fun buildUpstreamDisplayUrl(maskPassword: Boolean = false): String {
        if (!upstreamProxyEnabled || upstreamHost.isBlank() || upstreamPort !in 1..65535) return ""
        if (upstreamProtocol == UpstreamProxyProtocol.MTPROTO) {
            val cleanSecret = upstreamSecret.trim()
            val shownSecret = if (maskPassword && cleanSecret.length > 10) {
                "${cleanSecret.take(4)}••••${cleanSecret.takeLast(4)}"
            } else {
                cleanSecret
            }
            return if (shownSecret.isNotBlank()) {
                "tg://proxy?server=${upstreamHost.trim()}&port=$upstreamPort&secret=$shownSecret"
            } else {
                "tg://proxy?server=${upstreamHost.trim()}&port=$upstreamPort"
            }
        }
        return buildUpstreamProxyUrl(maskPassword = maskPassword)
    }
}

data class CachedAutoStrategy(
    val name: String,
    val domainFrontingEnabled: Boolean,
    val ipFrontingEnabled: Boolean,
    val multiConnectionEnabled: Boolean,
    val multiConnectionCount: Int,
    val frontingCdnProvider: FrontingCdnProvider,
    val frontingSniDomain: String,
    val frontingEmptySni: Boolean,
    val frontingCleanIp: String,
    val tunnelProtocolPreset: TunnelProtocolPreset,
    val tlsProfilePreset: TlsProfilePreset,
    val networkLatencyMultiplier: Float,
    val disableTimeouts: Boolean,
    val lastConnectedRegion: String = "",
    val dpiEvasionMode: DpiEvasionMode = DpiEvasionMode.STEALTH,
    val dpiFragmentSize: Int = 6,
    val dpiFragmentJitterMs: Int = 2,
    val frontingMeekHost: String = "",
    val muxEnabled: Boolean = true,
    val muxConcurrency: Int = 8,
    val dpiAutoTlsRotate: Boolean = true,
    val preferredIpv6: Boolean = false,
    val customDnsEnabled: Boolean = false,
    val customDnsServers: String = "",
    val savedAtMs: Long = 0L,
) {
    fun applyTo(
        baseSettings: PhoenixSettings,
        regionOverride: String? = null,
    ): PhoenixSettings = baseSettings.copy(
        egressRegion = regionOverride ?: baseSettings.egressRegion,
        domainFrontingEnabled = domainFrontingEnabled,
        ipFrontingEnabled = ipFrontingEnabled,
        multiConnectionEnabled = multiConnectionEnabled,
        multiConnectionCount = multiConnectionCount.coerceIn(1, 24),
        muxEnabled = muxEnabled,
        muxConcurrency = muxConcurrency.coerceIn(2, 32),
        frontingCdnProvider = frontingCdnProvider,
        frontingSniDomain = frontingSniDomain,
        frontingEmptySni = frontingEmptySni,
        frontingMeekHost = frontingMeekHost,
        frontingCleanIp = frontingCleanIp,
        tunnelProtocolPreset = tunnelProtocolPreset,
        tlsProfilePreset = tlsProfilePreset,
        networkLatencyMultiplier = networkLatencyMultiplier.coerceIn(1.0f, 3.0f),
        disableTimeouts = disableTimeouts,
        dpiEvasionMode = dpiEvasionMode,
        dpiFragmentSize = dpiFragmentSize.coerceIn(2, 32),
        dpiFragmentJitterMs = dpiFragmentJitterMs.coerceIn(0, 10),
        dpiAutoTlsRotate = dpiAutoTlsRotate,
        customDnsEnabled = if (customDnsEnabled && customDnsServers.isNotBlank()) true else baseSettings.customDnsEnabled,
        customDnsServers = if (customDnsEnabled && customDnsServers.isNotBlank()) customDnsServers else baseSettings.customDnsServers,
    )

    fun toJsonString(): String = org.json.JSONObject().apply {
        put("name", name)
        put("domainFrontingEnabled", domainFrontingEnabled)
        put("ipFrontingEnabled", ipFrontingEnabled)
        put("multiConnectionEnabled", multiConnectionEnabled)
        put("multiConnectionCount", multiConnectionCount)
        put("frontingCdnProvider", frontingCdnProvider.name)
        put("frontingSniDomain", frontingSniDomain)
        put("frontingEmptySni", frontingEmptySni)
        put("frontingMeekHost", frontingMeekHost)
        put("frontingCleanIp", frontingCleanIp)
        put("tunnelProtocolPreset", tunnelProtocolPreset.name)
        put("tlsProfilePreset", tlsProfilePreset.name)
        put("networkLatencyMultiplier", networkLatencyMultiplier.toDouble())
        put("disableTimeouts", disableTimeouts)
        put("lastConnectedRegion", lastConnectedRegion)
        put("dpiEvasionMode", dpiEvasionMode.key)
        put("dpiFragmentSize", dpiFragmentSize)
        put("dpiFragmentJitterMs", dpiFragmentJitterMs)
        put("dpiAutoTlsRotate", dpiAutoTlsRotate)
        put("muxEnabled", muxEnabled)
        put("muxConcurrency", muxConcurrency)
        put("preferredIpv6", preferredIpv6)
        put("customDnsEnabled", customDnsEnabled)
        put("customDnsServers", customDnsServers)
        put("savedAtMs", savedAtMs)
    }.toString()

    companion object {
        fun fromSettings(
            name: String,
            s: PhoenixSettings,
            connectedRegion: String = "",
        ): CachedAutoStrategy {
            val cleanIps = s.parsedCleanFrontingIps()
            return CachedAutoStrategy(
                name = name,
                domainFrontingEnabled = s.domainFrontingEnabled,
                ipFrontingEnabled = s.ipFrontingEnabled,
                multiConnectionEnabled = s.multiConnectionEnabled,
                multiConnectionCount = s.multiConnectionCount.coerceIn(1, 24),
                frontingCdnProvider = s.frontingCdnProvider,
                frontingSniDomain = s.frontingSniDomain,
                frontingEmptySni = s.frontingEmptySni,
                frontingCleanIp = cleanIps.joinToString("\n"),
                tunnelProtocolPreset = s.tunnelProtocolPreset,
                tlsProfilePreset = s.tlsProfilePreset,
                networkLatencyMultiplier = s.networkLatencyMultiplier,
                disableTimeouts = s.disableTimeouts,
                lastConnectedRegion = connectedRegion.trim().uppercase(),
                dpiEvasionMode = s.dpiEvasionMode,
                dpiFragmentSize = s.dpiFragmentSize.coerceIn(2, 32),
                dpiFragmentJitterMs = s.dpiFragmentJitterMs.coerceIn(0, 10),
                frontingMeekHost = s.frontingMeekHost.trim(),
                muxEnabled = s.muxEnabled,
                muxConcurrency = s.muxConcurrency.coerceIn(2, 32),
                dpiAutoTlsRotate = s.dpiAutoTlsRotate,
                preferredIpv6 = cleanIps.any { it.contains(':') },
                customDnsEnabled = s.customDnsEnabled,
                customDnsServers = s.customDnsServers.trim(),
                savedAtMs = System.currentTimeMillis(),
            )
        }

        fun fromJsonString(raw: String?): CachedAutoStrategy? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val obj = org.json.JSONObject(raw)
                val cdn = FrontingCdnProvider.fromName(obj.optString("frontingCdnProvider"))
                val cleanIpRaw = obj.optString("frontingCleanIp", "")
                CachedAutoStrategy(
                    name = obj.optString("name", "Cached Route"),
                    domainFrontingEnabled = obj.optBoolean("domainFrontingEnabled", true),
                    ipFrontingEnabled = obj.optBoolean("ipFrontingEnabled", true),
                    multiConnectionEnabled = obj.optBoolean("multiConnectionEnabled", true),
                    multiConnectionCount = obj.optInt("multiConnectionCount", 8).coerceIn(1, 24),
                    frontingCdnProvider = cdn,
                    frontingSniDomain = obj.optString("frontingSniDomain", cdn.defaultSni),
                    frontingEmptySni = obj.optBoolean("frontingEmptySni", false),
                    frontingCleanIp = cleanIpRaw,
                    tunnelProtocolPreset = TunnelProtocolPreset.fromName(obj.optString("tunnelProtocolPreset")),
                    tlsProfilePreset = TlsProfilePreset.fromName(obj.optString("tlsProfilePreset")),
                    networkLatencyMultiplier = obj.optDouble("networkLatencyMultiplier", 3.0).toFloat().coerceIn(1.0f, 3.0f),
                    disableTimeouts = obj.optBoolean("disableTimeouts", false),
                    lastConnectedRegion = obj.optString("lastConnectedRegion", "").trim().uppercase(),
                    dpiEvasionMode = DpiEvasionMode.fromKey(obj.optString("dpiEvasionMode", DpiEvasionMode.STEALTH.key)),
                    dpiFragmentSize = obj.optInt("dpiFragmentSize", 4).coerceIn(2, 32),
                    dpiFragmentJitterMs = obj.optInt("dpiFragmentJitterMs", 3).coerceIn(0, 10),
                    frontingMeekHost = obj.optString("frontingMeekHost", "").trim(),
                    muxEnabled = obj.optBoolean("muxEnabled", true),
                    muxConcurrency = obj.optInt("muxConcurrency", 8).coerceIn(2, 32),
                    dpiAutoTlsRotate = obj.optBoolean("dpiAutoTlsRotate", true),
                    preferredIpv6 = obj.optBoolean("preferredIpv6", cleanIpRaw.contains(':')),
                    customDnsEnabled = obj.optBoolean("customDnsEnabled", false),
                    customDnsServers = obj.optString("customDnsServers", "").trim(),
                    savedAtMs = obj.optLong("savedAtMs", 0L),
                )
            }.getOrNull()
        }
    }
}

sealed class ConnectionStage {
    data object Idle : ConnectionStage()
    data class AssessingNetwork(
        val networkType: String = "",
        val qualityLabel: String = "",
        val rttMs: Long = 0L,
    ) : ConnectionStage()
    data class CheckingCacheIps(
        val ipCount: Int,
        val bgScoutThreads: Int = 0,
    ) : ConnectionStage()
    data class ConnectingCached(
        val regionCode: String,
        val ipCount: Int,
        val tunnels: Int,
        val timeoutSec: Int,
        val bgScoutFound: Int = 0,
        val bgScoutThreads: Int = 0,
    ) : ConnectionStage()
    data object CacheFallbackToAuto : ConnectionStage()
    data class ScanningAkamai(
        val scanned: Int,
        val total: Int,
        val cleanFound: Int,
        val threads: Int,
        val bestLatencyMs: Long = 0L,
    ) : ConnectionStage()
    data class SelectingBestRoute(
        val cleanFound: Int,
        val tunnels: Int,
        val bestLatencyMs: Long,
    ) : ConnectionStage()
    data class TestingCountries(
        val completed: Int,
        val total: Int,
        val reachableCount: Int,
        val fastestRegion: String = "",
        val fastestLatencyMs: Long = 0L,
        val targetRegionCode: String = "",
        val testedServers: Int = 0,
        val totalServers: Int = 0,
        val reachableServers: Int = 0,
    ) : ConnectionStage()
    data class ConnectingRegion(
        val regionCode: String,
        val tunnels: Int,
        val ipCount: Int,
    ) : ConnectionStage()
    data class SwitchingCountry(val failedRegion: String) : ConnectionStage()
    data class Retrying(
        val round: Int,
        val reason: String = "",
    ) : ConnectionStage()
    data class ConnectingHop2(
        val hop1Region: String,
        val targetRegion: String,
    ) : ConnectionStage()
    data class Connected(
        val regionCode: String,
        val tunnels: Int,
        val fromCache: Boolean,
        val hop1Region: String = "",
    ) : ConnectionStage()
    data class GhostStandby(
        val regionCode: String,
        val tunnels: Int,
        val hop1Region: String = "",
    ) : ConnectionStage()
    data object Disconnecting : ConnectionStage()
}

sealed class RealDelayState {
    data object Idle : RealDelayState()
    data object Testing : RealDelayState()
    data class Success(val latencyMs: Long) : RealDelayState()
    data class Failure(val reason: String) : RealDelayState()
}

data class TunnelTelemetry(
    val status: TunnelStatus = TunnelStatus.DISCONNECTED,
    val connectedRegion: String = "",
    val hop1Region: String = "",
    val hop2Connecting: Boolean = false,
    val handshakeProgress: Int = 0,
    val clientRegion: String = "",
    val clientAddress: String = "",
    val activeSocksPort: Int = 0,
    val activeHttpPort: Int = 0,
    val lanIpAddress: String = "",
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L,
    val speedUpBps: Long = 0L,
    val speedDownBps: Long = 0L,
    val connectedSinceMs: Long = 0L,
    val availableRegions: List<String> = emptyList(),
    val lastError: String? = null,
    val speedHistory: List<Float> = List(24) { 0f },
)

data class EgressRegionItem(
    val code: String,
    val badge: String,
    val flag: String,
    val nameEn: String,
    val nameFa: String,
    val nameZh: String,
    val nameRu: String,
) {
    fun displayName(language: AppLanguage): String = when (language) {
        AppLanguage.FA -> nameFa
        AppLanguage.EN -> nameEn
        AppLanguage.ZH -> nameZh
        AppLanguage.RU -> nameRu
    }
}

object EgressRegions {
    fun flagForCode(code: String): String {
        val clean = code.trim().uppercase()
        if (clean.length != 2 || clean.any { it !in 'A'..'Z' }) return "\uD83C\uDF10" // 🌐
        val first = 0x1F1E6 + (clean[0] - 'A')
        val second = 0x1F1E6 + (clean[1] - 'A')
        return String(Character.toChars(first)) + String(Character.toChars(second))
    }

    val defaultList: List<EgressRegionItem> = listOf(
        EgressRegionItem("", "AUTO", "\uD83C\uDF10", "Best Performance (Auto)", "بهترین عملکرد (خودکار)", "最佳性能（自动）", "Лучший сервер (Авто)"),
        EgressRegionItem("DE", "DE", flagForCode("DE"), "Germany", "آلمان", "德国", "Германия"),
        EgressRegionItem("NL", "NL", flagForCode("NL"), "Netherlands", "هلند", "荷兰", "Нидерланды"),
        EgressRegionItem("US", "US", flagForCode("US"), "United States", "ایالات متحده آمریکا", "美国", "Соединённые Штаты"),
        EgressRegionItem("GB", "GB", flagForCode("GB"), "United Kingdom", "بریتانیا (انگلستان)", "英国", "Великобритания"),
        EgressRegionItem("CA", "CA", flagForCode("CA"), "Canada", "کانادا", "加拿大", "Канада"),
        EgressRegionItem("FR", "FR", flagForCode("FR"), "France", "فرانسه", "法国", "Франция"),
        EgressRegionItem("CH", "CH", flagForCode("CH"), "Switzerland", "سوئیس", "瑞士", "Швейцария"),
        EgressRegionItem("SE", "SE", flagForCode("SE"), "Sweden", "سوئد", "瑞典", "Швеция"),
        EgressRegionItem("SG", "SG", flagForCode("SG"), "Singapore", "سنگاپور", "新加坡", "Сингапур"),
        EgressRegionItem("JP", "JP", flagForCode("JP"), "Japan", "ژاپن", "日本", "Япония"),
        EgressRegionItem("FI", "FI", flagForCode("FI"), "Finland", "فنلاند", "芬兰", "Финляндия"),
        EgressRegionItem("AT", "AT", flagForCode("AT"), "Austria", "اتریش", "奥地利", "Австрия"),
        EgressRegionItem("PL", "PL", flagForCode("PL"), "Poland", "لهستان", "波兰", "Польша"),
        EgressRegionItem("ES", "ES", flagForCode("ES"), "Spain", "اسپانیا", "西班牙", "Испания"),
        EgressRegionItem("IT", "IT", flagForCode("IT"), "Italy", "ایتالیا", "意大利", "Италия"),
        EgressRegionItem("NO", "NO", flagForCode("NO"), "Norway", "نروژ", "挪威", "Норвегия"),
        EgressRegionItem("DK", "DK", flagForCode("DK"), "Denmark", "دانمارک", "丹麦", "Дания"),
        EgressRegionItem("BE", "BE", flagForCode("BE"), "Belgium", "بلژیک", "比利时", "Бельгия"),
        EgressRegionItem("CZ", "CZ", flagForCode("CZ"), "Czech Republic", "جمهوری چک", "捷克", "Чехия"),
        EgressRegionItem("IE", "IE", flagForCode("IE"), "Ireland", "ایرلند", "爱尔兰", "Ирландия"),
        EgressRegionItem("AU", "AU", flagForCode("AU"), "Australia", "استرالیا", "澳大利亚", "Австралия"),
        EgressRegionItem("TR", "TR", flagForCode("TR"), "Turkey", "ترکیه", "土耳其", "Турция"),
        EgressRegionItem("AE", "AE", flagForCode("AE"), "United Arab Emirates", "امارات متحده عربی", "阿联酋", "ОАЭ"),
        EgressRegionItem("RO", "RO", flagForCode("RO"), "Romania", "رومانی", "罗马尼亚", "Румыния"),
        EgressRegionItem("BG", "BG", flagForCode("BG"), "Bulgaria", "بلغارستان", "保加利亚", "Болгария"),
        EgressRegionItem("HU", "HU", flagForCode("HU"), "Hungary", "مجارستان", "匈牙利", "Венгрия"),
        EgressRegionItem("EE", "EE", flagForCode("EE"), "Estonia", "استونی", "爱沙尼亚", "Эстония"),
        EgressRegionItem("LV", "LV", flagForCode("LV"), "Latvia", "لتونی", "拉脱维亚", "Латвия"),
        EgressRegionItem("LT", "LT", flagForCode("LT"), "Lithuania", "لیتوانی", "立陶宛", "Литва"),
        EgressRegionItem("UA", "UA", flagForCode("UA"), "Ukraine", "اوکراین", "乌克兰", "Украина"),
        EgressRegionItem("IN", "IN", flagForCode("IN"), "India", "هندوستان", "印度", "Индия"),
        EgressRegionItem("KR", "KR", flagForCode("KR"), "South Korea", "کره جنوبی", "韩国", "Южная Корея"),
        EgressRegionItem("BR", "BR", flagForCode("BR"), "Brazil", "برزیل", "巴西", "Бразилия"),
        EgressRegionItem("PT", "PT", flagForCode("PT"), "Portugal", "پرتغال", "葡萄牙", "Португалия"),
        EgressRegionItem("GR", "GR", flagForCode("GR"), "Greece", "یونان", "希腊", "Греция"),
        EgressRegionItem("HK", "HK", flagForCode("HK"), "Hong Kong", "هنگ‌کنگ", "中国香港", "Гонконг"),
        EgressRegionItem("TW", "TW", flagForCode("TW"), "Taiwan", "تایوان", "中国台湾", "Тайвань"),
        EgressRegionItem("SK", "SK", flagForCode("SK"), "Slovakia", "اسلواکی", "斯洛伐克", "Словакия"),
        EgressRegionItem("HR", "HR", flagForCode("HR"), "Croatia", "کرواسی", "克罗地亚", "Хорватия"),
        EgressRegionItem("RS", "RS", flagForCode("RS"), "Serbia", "صربستان", "塞尔维亚", "Сербия"),
        EgressRegionItem("MD", "MD", flagForCode("MD"), "Moldova", "مولداوی", "摩尔多瓦", "Молдова"),
        EgressRegionItem("MX", "MX", flagForCode("MX"), "Mexico", "مکزیک", "墨西哥", "Мексика"),
        EgressRegionItem("AR", "AR", flagForCode("AR"), "Argentina", "آرژانتین", "阿根廷", "Аргентина"),
        EgressRegionItem("CL", "CL", flagForCode("CL"), "Chile", "شیلی", "智利", "Чили"),
        EgressRegionItem("CO", "CO", flagForCode("CO"), "Colombia", "کلمبیا", "哥伦比亚", "Колумбия"),
        EgressRegionItem("ZA", "ZA", flagForCode("ZA"), "South Africa", "آفریقای جنوبی", "南非", "Южная Африка"),
        EgressRegionItem("NZ", "NZ", flagForCode("NZ"), "New Zealand", "نیوزیلند", "新西兰", "Новая Зеландия"),
        EgressRegionItem("TH", "TH", flagForCode("TH"), "Thailand", "تایلند", "泰国", "Таиланд"),
        EgressRegionItem("MY", "MY", flagForCode("MY"), "Malaysia", "مالزی", "马来西亚", "Малайзия"),
        EgressRegionItem("ID", "ID", flagForCode("ID"), "Indonesia", "اندونزی", "印度尼西亚", "Индонезия"),
        EgressRegionItem("VN", "VN", flagForCode("VN"), "Vietnam", "ویتنام", "越南", "Вьетнам"),
        EgressRegionItem("PH", "PH", flagForCode("PH"), "Philippines", "فیلیپین", "菲律宾", "Филиппины"),
        EgressRegionItem("RU", "RU", flagForCode("RU"), "Russia", "روسیه", "俄罗斯", "Россия"),
        EgressRegionItem("KZ", "KZ", flagForCode("KZ"), "Kazakhstan", "قزاقستان", "哈萨克斯坦", "Казахстан"),
        EgressRegionItem("AM", "AM", flagForCode("AM"), "Armenia", "ارمنستان", "亚美尼亚", "Армения"),
        EgressRegionItem("GE", "GE", flagForCode("GE"), "Georgia", "گرجستان", "格鲁吉亚", "Грузия"),
        EgressRegionItem("AZ", "AZ", flagForCode("AZ"), "Azerbaijan", "آذربایجان", "阿塞拜疆", "Азербайджан"),
        EgressRegionItem("LU", "LU", flagForCode("LU"), "Luxembourg", "لوکزامبورگ", "卢森堡", "Люксембург"),
        EgressRegionItem("IS", "IS", flagForCode("IS"), "Iceland", "ایسلند", "冰島", "Исландия"),
        EgressRegionItem("CY", "CY", flagForCode("CY"), "Cyprus", "قبرس", "塞浦路斯", "Кипр"),
        EgressRegionItem("MT", "MT", flagForCode("MT"), "Malta", "مالت", "马耳他", "Мальта"),
        EgressRegionItem("SI", "SI", flagForCode("SI"), "Slovenia", "اسلوونی", "斯洛文尼亚", "Словения"),
        EgressRegionItem("AL", "AL", flagForCode("AL"), "Albania", "آلبانی", "阿尔巴尼亚", "Албания"),
        EgressRegionItem("BA", "BA", flagForCode("BA"), "Bosnia and Herzegovina", "بوسنی و هرزگوین", "波黑", "Босния и Герцеговина"),
        EgressRegionItem("MK", "MK", flagForCode("MK"), "North Macedonia", "مقدونیه شمالی", "北马其顿", "Северная Македония"),
        EgressRegionItem("ME", "ME", flagForCode("ME"), "Montenegro", "مونته‌نگرو", "黑山", "Черногория"),
        EgressRegionItem("QA", "QA", flagForCode("QA"), "Qatar", "قطر", "卡塔尔", "Катар"),
        EgressRegionItem("SA", "SA", flagForCode("SA"), "Saudi Arabia", "عربستان سعودی", "沙特阿拉伯", "Саудовская Аравия"),
        EgressRegionItem("KW", "KW", flagForCode("KW"), "Kuwait", "کویت", "科威特", "Кувейт"),
        EgressRegionItem("OM", "OM", flagForCode("OM"), "Oman", "عمان", "阿曼", "Оман"),
        EgressRegionItem("BH", "BH", flagForCode("BH"), "Bahrain", "بحرین", "巴林", "Бахрейн"),
        EgressRegionItem("EG", "EG", flagForCode("EG"), "Egypt", "مصر", "埃及", "Египет"),
        EgressRegionItem("MA", "MA", flagForCode("MA"), "Morocco", "مراکش", "摩洛哥", "Марокко"),
        EgressRegionItem("NG", "NG", flagForCode("NG"), "Nigeria", "نیجریه", "尼日利亚", "Нигерия"),
        EgressRegionItem("KE", "KE", flagForCode("KE"), "Kenya", "کنیا", "肯尼亚", "Кения"),
        EgressRegionItem("PK", "PK", flagForCode("PK"), "Pakistan", "پاکستان", "巴基斯坦", "Пакистан"),
        EgressRegionItem("BD", "BD", flagForCode("BD"), "Bangladesh", "بنگلادش", "孟加拉国", "Бангладеш"),
    )

    private val dynamicRegionCache = java.util.concurrent.ConcurrentHashMap<String, EgressRegionItem>()

    fun findByCode(code: String): EgressRegionItem {
        val raw = code.trim()
        if (raw.isBlank()) return defaultList.first()
        val extracted = Regex("""\(([A-Za-z]{2})\)""").find(raw)?.groupValues?.getOrNull(1)
        val clean = (extracted ?: raw).trim().uppercase(Locale.US)
        if (clean == "IL" || clean == "IR") return defaultList.first()
        defaultList.firstOrNull {
            it.code.equals(clean, ignoreCase = true) || it.nameEn.equals(raw, ignoreCase = true)
        }?.let { return it }
        dynamicRegionCache[clean]?.let { return it }

        // Resolve full localized country names via Java Locale so NO country ever shows a bare 2-letter code
        val item = if (clean.length == 2 && clean.all { it in 'A'..'Z' }) {
            val targetLocale = Locale.Builder().setRegion(clean).build()
            val enName = targetLocale.getDisplayCountry(Locale.ENGLISH)
                .takeIf { it.isNotBlank() && !it.equals(clean, true) } ?: raw
            val faName = targetLocale.getDisplayCountry(Locale.forLanguageTag("fa"))
                .takeIf { it.isNotBlank() && !it.equals(clean, true) } ?: enName
            val zhName = targetLocale.getDisplayCountry(Locale.SIMPLIFIED_CHINESE)
                .takeIf { it.isNotBlank() && !it.equals(clean, true) } ?: enName
            val ruName = targetLocale.getDisplayCountry(Locale.forLanguageTag("ru"))
                .takeIf { it.isNotBlank() && !it.equals(clean, true) } ?: enName
            EgressRegionItem(
                code = clean,
                badge = clean,
                flag = flagForCode(clean),
                nameEn = enName,
                nameFa = faName,
                nameZh = zhName,
                nameRu = ruName,
            )
        } else {
            val pretty = raw.replace(Regex("""\s*\([^)]*\)\s*"""), "").trim().ifBlank { raw }
            EgressRegionItem(
                code = "",
                badge = pretty.take(6).uppercase(Locale.US),
                flag = "\uD83C\uDF10",
                nameEn = pretty,
                nameFa = pretty,
                nameZh = pretty,
                nameRu = pretty,
            )
        }
        dynamicRegionCache[clean] = item
        return item
    }
}
