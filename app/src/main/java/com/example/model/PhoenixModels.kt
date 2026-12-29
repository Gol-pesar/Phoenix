package com.example.model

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
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: FA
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

enum class TunnelStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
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
    val language: AppLanguage = AppLanguage.FA,
    val egressRegion: String = "",
    val perAppMode: PerAppMode = PerAppMode.ALL_APPS,
    val selectedPackages: Set<String> = emptySet(),
    val manualPackages: Set<String> = emptySet(),
    val lanProxyEnabled: Boolean = false,
    val localSocksPort: Int = 10808,
    val localHttpPort: Int = 10809,
    val upstreamProxyEnabled: Boolean = false,
    val upstreamProtocol: UpstreamProxyProtocol = UpstreamProxyProtocol.HTTP,
    val upstreamHost: String = "",
    val upstreamPort: Int = 8080,
    val upstreamUsername: String = "",
    val upstreamPassword: String = "",
    val customPsiphonConfigJson: String = "",
    val embeddedServerEntries: String = "",
    val useDarkTheme: Boolean = true,
) {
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

data class TunnelTelemetry(
    val status: TunnelStatus = TunnelStatus.DISCONNECTED,
    val connectedRegion: String = "",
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
    val defaultList: List<EgressRegionItem> = listOf(
        EgressRegionItem("", "AUTO", "Best Performance", "بهترین عملکرد (خودکار)", "最佳性能（自动）", "Лучший сервер (Авто)"),
        EgressRegionItem("DE", "DE", "Germany", "آلمان", "德国", "Германия"),
        EgressRegionItem("NL", "NL", "Netherlands", "هلند", "荷兰", "Нидерланды"),
        EgressRegionItem("US", "US", "United States", "ایالات متحده", "美国", "США"),
        EgressRegionItem("GB", "GB", "United Kingdom", "بریتانیا", "英国", "Великобритания"),
        EgressRegionItem("CA", "CA", "Canada", "کانادا", "加拿大", "Канада"),
        EgressRegionItem("FR", "FR", "France", "فرانسه", "法国", "Франция"),
        EgressRegionItem("CH", "CH", "Switzerland", "سوئیس", "瑞士", "Швейцария"),
        EgressRegionItem("SE", "SE", "Sweden", "سوئد", "瑞典", "Швеция"),
        EgressRegionItem("SG", "SG", "Singapore", "سنگاپور", "新加坡", "Сингапур"),
        EgressRegionItem("JP", "JP", "Japan", "ژاپن", "日本", "Япония"),
        EgressRegionItem("FI", "FI", "Finland", "فنلاند", "芬兰", "Финляндия"),
        EgressRegionItem("AT", "AT", "Austria", "اتریش", "奥地利", "Австрия"),
        EgressRegionItem("PL", "PL", "Poland", "لهستان", "波兰", "Польша"),
    )

    fun findByCode(code: String): EgressRegionItem =
        defaultList.firstOrNull { it.code.equals(code, ignoreCase = true) }
            ?: EgressRegionItem(code.uppercase(), code.uppercase(), code.uppercase(), code.uppercase(), code.uppercase(), code.uppercase())
}
