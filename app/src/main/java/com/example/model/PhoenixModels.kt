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
    SOCKS5("socks5", "SOCKS5");

    companion object {
        fun fromName(name: String): UpstreamProxyProtocol =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: HTTP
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
            "INPROXY-WEBRTC-FRONTED-MEEK-OSSH",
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

enum class FrontingCdnProvider(
    val label: String,
    val defaultSni: String,
    val sniPresets: List<String>,
    val priorityCidrs: List<String>,
    val allCidrs: List<String>,
) {
    AKAMAI(
        label = "Akamai",
        defaultSni = "www.apple.com",
        sniPresets = listOf("www.apple.com", "www.adobe.com", "www.microsoft.com"),
        priorityCidrs = AkamaiIpRanges.PRIORITY_CIDRS,
        allCidrs = AkamaiIpRanges.ALL_CIDRS,
    ),
    FASTLY(
        label = "Fastly",
        defaultSni = "www.github.com",
        sniPresets = listOf("www.github.com", "www.reddit.com", "cdn.jsdelivr.net"),
        priorityCidrs = listOf(
            "146.75.0.0/16",
            "199.232.0.0/16",
        ),
        allCidrs = listOf(
            "146.75.0.0/16",
            "199.232.0.0/16",
            "146.75.0.0/17",
            "146.75.128.0/17",
            "199.232.0.0/17",
            "199.232.128.0/17",
            "151.101.0.0/16",
            "151.101.0.0/22",
            "151.101.64.0/22",
            "151.101.128.0/22",
            "151.101.192.0/22",
            "23.235.32.0/20",
            "43.249.72.0/22",
            "103.244.50.0/24",
            "103.245.222.0/23",
            "185.31.16.0/22",
        ),
    ),
    AZURE(
        label = "Azure CDN",
        defaultSni = "ajax.aspnetcdn.com",
        sniPresets = listOf("ajax.aspnetcdn.com", "www.microsoft.com", "cdn.office.net"),
        priorityCidrs = listOf(
            "13.107.246.0/24",
            "13.107.213.0/24",
            "152.199.19.0/24",
            "152.199.21.0/24",
        ),
        allCidrs = listOf(
            "13.107.246.0/24",
            "13.107.213.0/24",
            "13.107.42.0/24",
            "204.79.197.0/24",
            "152.199.19.0/24",
            "152.199.21.0/24",
            "152.199.0.0/16",
            "117.18.232.0/21",
            "117.18.237.0/24",
            "72.21.81.0/24",
            "93.184.215.0/24",
            "93.184.216.0/24",
        ),
    ),
    CLOUDFRONT(
        label = "CloudFront",
        defaultSni = "d111111abcdef8.cloudfront.net",
        sniPresets = listOf("d111111abcdef8.cloudfront.net", "images-na.ssl-images-amazon.com", "a0.awsstatic.com"),
        priorityCidrs = listOf(
            "13.32.0.0/15",
            "52.84.0.0/15",
            "99.84.0.0/16",
        ),
        allCidrs = listOf(
            "13.32.0.0/15",
            "13.35.0.0/16",
            "18.64.0.0/14",
            "52.84.0.0/15",
            "54.182.0.0/16",
            "54.230.0.0/16",
            "99.84.0.0/16",
            "108.156.0.0/14",
            "143.204.0.0/16",
            "144.220.0.0/16",
        ),
    ),
    GOOGLE_CDN(
        label = "Google CDN",
        defaultSni = "www.google.com",
        sniPresets = listOf("www.google.com", "fonts.googleapis.com", "ajax.googleapis.com"),
        priorityCidrs = listOf(
            "142.250.0.0/15",
            "172.217.0.0/16",
            "216.58.192.0/19",
        ),
        allCidrs = listOf(
            "142.250.0.0/15",
            "172.217.0.0/16",
            "216.58.192.0/19",
            "74.125.0.0/16",
            "34.117.0.0/16",
            "35.190.0.0/16",
        ),
    );

    companion object {
        fun fromName(name: String): FrontingCdnProvider =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: AKAMAI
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

data class PhoenixSettings(
    val autoModeEnabled: Boolean = true,
    val psiphonCloudflareEnabled: Boolean = false,
    val cfWorkerUrl: String = "wss://wild-dream-af11.iliaparsa098.workers.dev",
    val cfCleanIp: String = "",
    val cfProxyIpDomain: String = "Bpb.yousef.isegaro.com",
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
    // Domain Fronting, IP Fronting & Multi-Connection (default ON for Auto Mode)
    val domainFrontingEnabled: Boolean = true,
    val ipFrontingEnabled: Boolean = true,
    val multiConnectionEnabled: Boolean = true,
    val multiConnectionCount: Int = 12,
    val muxEnabled: Boolean = true,
    val muxConcurrency: Int = 8,
    val ipScanConcurrency: Int = 200,
    val frontingCdnProvider: FrontingCdnProvider = FrontingCdnProvider.AKAMAI,
    val frontingSniDomain: String = "www.apple.com",
    val frontingEmptySni: Boolean = false,
    val frontingMeekHost: String = "",
    val frontingCleanIp: String = "",
    val frontingCustomCidr: String = "",
    // Shir-o-Khorshid inspired protocol & TLS tuning
    val tunnelProtocolPreset: TunnelProtocolPreset = TunnelProtocolPreset.FRONTED_MEEK,
    val tlsProfilePreset: TlsProfilePreset = TlsProfilePreset.RANDOMIZED,
    val networkLatencyMultiplier: Float = 1.0f,
    val disableTimeouts: Boolean = false,
    val customPsiphonConfigJson: String = "",
    val embeddedServerEntries: String = "",
) {
    val language: AppLanguage
        get() = languagePreference.resolve()

    fun parsedCleanFrontingIps(): List<String> = frontingCleanIp
        .split(',', '\n', ';', ' ')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

    fun buildUpstreamProxyUrl(maskPassword: Boolean = false): String {
        if (!upstreamProxyEnabled || upstreamHost.isBlank() || upstreamPort !in 1..65535) return ""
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
) {
    fun applyTo(
        baseSettings: PhoenixSettings,
        regionOverride: String? = null,
    ): PhoenixSettings = baseSettings.copy(
        egressRegion = regionOverride ?: baseSettings.egressRegion,
        domainFrontingEnabled = domainFrontingEnabled,
        ipFrontingEnabled = ipFrontingEnabled,
        multiConnectionEnabled = multiConnectionEnabled,
        multiConnectionCount = multiConnectionCount.coerceIn(2, 24),
        frontingCdnProvider = frontingCdnProvider,
        frontingSniDomain = frontingSniDomain,
        frontingEmptySni = frontingEmptySni,
        frontingCleanIp = frontingCleanIp,
        tunnelProtocolPreset = tunnelProtocolPreset,
        tlsProfilePreset = tlsProfilePreset,
        networkLatencyMultiplier = networkLatencyMultiplier.coerceIn(1.0f, 3.0f),
        disableTimeouts = disableTimeouts,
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
        put("frontingCleanIp", frontingCleanIp)
        put("tunnelProtocolPreset", tunnelProtocolPreset.name)
        put("tlsProfilePreset", tlsProfilePreset.name)
        put("networkLatencyMultiplier", networkLatencyMultiplier.toDouble())
        put("disableTimeouts", disableTimeouts)
        put("lastConnectedRegion", lastConnectedRegion)
    }.toString()

    companion object {
        fun fromSettings(
            name: String,
            s: PhoenixSettings,
            connectedRegion: String = "",
        ): CachedAutoStrategy = CachedAutoStrategy(
            name = name,
            domainFrontingEnabled = s.domainFrontingEnabled,
            ipFrontingEnabled = s.ipFrontingEnabled,
            multiConnectionEnabled = s.multiConnectionEnabled,
            multiConnectionCount = s.multiConnectionCount.coerceIn(2, 24),
            frontingCdnProvider = s.frontingCdnProvider,
            frontingSniDomain = s.frontingSniDomain,
            frontingEmptySni = s.frontingEmptySni,
            frontingCleanIp = s.frontingCleanIp,
            tunnelProtocolPreset = s.tunnelProtocolPreset,
            tlsProfilePreset = s.tlsProfilePreset,
            networkLatencyMultiplier = s.networkLatencyMultiplier,
            disableTimeouts = s.disableTimeouts,
            lastConnectedRegion = connectedRegion.trim().uppercase(),
        )

        fun fromJsonString(raw: String?): CachedAutoStrategy? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val obj = org.json.JSONObject(raw)
                val cdn = FrontingCdnProvider.fromName(obj.optString("frontingCdnProvider"))
                CachedAutoStrategy(
                    name = obj.optString("name", "Cached Route"),
                    domainFrontingEnabled = obj.optBoolean("domainFrontingEnabled", true),
                    ipFrontingEnabled = obj.optBoolean("ipFrontingEnabled", true),
                    multiConnectionEnabled = obj.optBoolean("multiConnectionEnabled", true),
                    multiConnectionCount = obj.optInt("multiConnectionCount", 12).coerceIn(2, 24),
                    frontingCdnProvider = cdn,
                    frontingSniDomain = obj.optString("frontingSniDomain", cdn.defaultSni),
                    frontingEmptySni = obj.optBoolean("frontingEmptySni", false),
                    frontingCleanIp = obj.optString("frontingCleanIp", ""),
                    tunnelProtocolPreset = TunnelProtocolPreset.fromName(obj.optString("tunnelProtocolPreset")),
                    tlsProfilePreset = TlsProfilePreset.fromName(obj.optString("tlsProfilePreset")),
                    networkLatencyMultiplier = obj.optDouble("networkLatencyMultiplier", 1.0).toFloat().coerceIn(1.0f, 3.0f),
                    disableTimeouts = obj.optBoolean("disableTimeouts", false),
                    lastConnectedRegion = obj.optString("lastConnectedRegion", "").trim().uppercase(),
                )
            }.getOrNull()
        }
    }
}

sealed class ConnectionStage {
    data object Idle : ConnectionStage()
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
    data class ConnectingRegion(
        val regionCode: String,
        val tunnels: Int,
        val ipCount: Int,
    ) : ConnectionStage()
    data class SwitchingCountry(val failedRegion: String) : ConnectionStage()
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
        EgressRegionItem("", "AUTO", "\uD83C\uDF10", "Best Performance", "بهترین عملکرد (خودکار)", "最佳性能（自动）", "Лучший сервер (Авто)"),
        EgressRegionItem("DE", "DE", flagForCode("DE"), "Germany", "آلمان", "德国", "Германия"),
        EgressRegionItem("NL", "NL", flagForCode("NL"), "Netherlands", "هلند", "荷兰", "Нидерланды"),
        EgressRegionItem("US", "US", flagForCode("US"), "United States", "ایالات متحده", "美国", "США"),
        EgressRegionItem("GB", "GB", flagForCode("GB"), "United Kingdom", "بریتانیا", "英国", "Великобритания"),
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
        EgressRegionItem("CZ", "CZ", flagForCode("CZ"), "Czechia", "جمهوری چک", "捷克", "Чехия"),
        EgressRegionItem("IE", "IE", flagForCode("IE"), "Ireland", "ایرلند", "爱尔兰", "Ирландия"),
        EgressRegionItem("AU", "AU", flagForCode("AU"), "Australia", "استرالیا", "澳大利亚", "Австралия"),
        EgressRegionItem("RO", "RO", flagForCode("RO"), "Romania", "رومانی", "罗马尼亚", "Румыния"),
        EgressRegionItem("BG", "BG", flagForCode("BG"), "Bulgaria", "بلغارستان", "保加利亚", "Болгария"),
        EgressRegionItem("HU", "HU", flagForCode("HU"), "Hungary", "مجارستان", "匈牙利", "Венгрия"),
        EgressRegionItem("EE", "EE", flagForCode("EE"), "Estonia", "استونی", "爱沙尼亚", "Эстония"),
        EgressRegionItem("LV", "LV", flagForCode("LV"), "Latvia", "لتونی", "拉脱维亚", "Латвия"),
        EgressRegionItem("UA", "UA", flagForCode("UA"), "Ukraine", "اوکراین", "乌克兰", "Украина"),
        EgressRegionItem("IN", "IN", flagForCode("IN"), "India", "هند", "印度", "Индия"),
        EgressRegionItem("KR", "KR", flagForCode("KR"), "South Korea", "کره جنوبی", "韩国", "Южная Корея"),
    )

    fun findByCode(code: String): EgressRegionItem {
        val clean = code.trim().uppercase()
        return defaultList.firstOrNull { it.code.equals(clean, ignoreCase = true) }
            ?: EgressRegionItem(
                code = clean,
                badge = clean.ifBlank { "AUTO" },
                flag = flagForCode(clean),
                nameEn = clean,
                nameFa = clean,
                nameZh = clean,
                nameRu = clean,
            )
    }
}
