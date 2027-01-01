package com.example.i18n

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import com.example.model.AppLanguage
import com.example.model.PhoenixColorPalette

@Immutable
interface PhoenixStrings {
    val appTitle: String
    val appSubtitle: String
    // Navigation
    val navTunnel: String
    val navSettings: String
    val navApps: String
    val navLogs: String
    val navGuide: String
    // Statuses
    val statusDisconnected: String
    val statusConnecting: String
    val statusConnected: String
    val statusGhostStandby: String
    val statusWaitingNetwork: String
    val statusStopping: String
    val statusError: String
    // Actions
    val tapToConnect: String
    val tapToDisconnect: String
    val tapToPauseGhost: String
    val tapToResumeGhost: String
    val reconnect: String
    val killServerBtn: String
    val copy: String
    val copiedToClipboard: String
    val save: String
    val cancel: String
    val clear: String
    val add: String
    val applyAndReconnectHint: String
    // Dashboard
    val egressRegionTitle: String
    val selectRegionTitle: String
    val autoRegionHint: String
    val uploadLabel: String
    val downloadLabel: String
    val sessionTimeLabel: String
    val localEndpointsTitle: String
    val lanAccessActive: String
    val localOnlyMode: String
    val upstreamActiveBadge: String
    val perAppSummaryAll: String
    val perAppSummaryProxy: String
    val perAppSummaryBypass: String
    val vpnPermissionDenied: String
    val autoModeTitle: String
    val autoModeSubtitleOn: String
    val autoModeSubtitleOff: String
    val autoModeBadge: String
    val psiphonInPsiphonTitle: String
    val psiphonInPsiphonSubtitleOn: String
    val psiphonInPsiphonSubtitleOff: String
    val psiphonInPsiphonBadge: String
    val psiphonCloudflareTitle: String
    val psiphonCloudflareSubtitleOn: String
    val psiphonCloudflareSubtitleOff: String
    val psiphonCloudflareBadge: String
    val cfWorkerSectionTitle: String
    val cfWorkerSectionSubtitle: String
    val cfWorkerUrlLabel: String
    val cfWorkerUrlPlaceholder: String
    val cfWorkerMissingError: String
    val cfWorkerSecretOptionalLabel: String
    val cfCleanIpOptionalLabel: String
    val cfProxyIpDomainLabel: String
    val cfNat64Label: String
    val cfScanProxyIpsBtn: String
    val cfScanningProxyIps: String
    val cfPingCountryIpsBtn: String
    val cfPingingCountryIps: String
    val cfAutoFastestIpLabel: String
    val cfTimeoutLabel: String
    val cfProxyCountriesTitle: String
    val cfProxyMixedAll: String
    val cfProxyEmptyHint: String
    val muxTitle: String
    val muxSubtitleOn: String
    val muxSubtitleOff: String
    val muxBadge: String
    val muxConcurrencyLabel: String
    val ipScanConcurrencyLabel: String
    val selfBypassBadge: String
    val ghostModeTitle: String
    val ghostModeSubtitle: String
    val realDelayTitle: String
    val realDelayTapHint: String
    val realDelayTesting: String
    val realDelayNeedConnect: String
    val realDelayFailed: String
    val realDelayDomainTitle: String
    val realDelayDomainSubtitle: String
    val realDelayDomainLabel: String
    // Step-by-step live connection stages
    val stageCheckingCache: String
    val stageConnectingCached: String
    val stageCacheFallback: String
    val stageScanningAkamai: String
    val stageSelectingRoute: String
    val stageConnectingRegion: String
    val stageConnectingHop2: String
    val stageConnectingHop2Psiphon: String
    val stageSwitchingCountry: String
    val stageConnectedSummary: String
    val stageGhostStandby: String
    val stageSourceCache: String
    val stageSourceAuto: String
    val stageAnyCountry: String
    val stageDisconnecting: String
    // Settings Categories
    val settingsScreenTitle: String
    val catFronting: String
    val catProtocol: String
    val catNetwork: String
    val catAppearance: String
    val catCore: String
    // Proxy Settings
    val lanProxyTitle: String
    val lanProxySubtitle: String
    val allowLanConnections: String
    val detectedLanIp: String
    val socksPortLabel: String
    val httpPortLabel: String
    val lanEndpointsHint: String
    val upstreamProxyTitle: String
    val upstreamProxySubtitle: String
    val enableUpstreamProxy: String
    val protocolLabel: String
    val hostLabel: String
    val portLabel: String
    val usernameOptional: String
    val passwordOptional: String
    val testConnection: String
    val testingConnection: String
    val proxyReachable: String
    val proxyUnreachable: String
    val previewUriLabel: String
    // Domain Fronting, IP Fronting, Multi-Connection & Upload Test
    val frontingSectionTitle: String
    val frontingSectionSubtitle: String
    val enableDomainFronting: String
    val enableIpFronting: String
    val bothFrontingActiveBadge: String
    val multiConnTitle: String
    val multiConnSubtitle: String
    val multiConnCountLabel: String
    val multiConnActiveBadge: String
    val useTopCleanIpsBtn: String
    val cdnProviderLabel: String
    val sniDomainLabel: String
    val meekFrontingHostLabel: String
    val cleanFrontingIpLabel: String
    val customCidrOptionalLabel: String
    val scanPriorityRangesBtn: String
    val scanAllRangesBtn: String
    val stopScanBtn: String
    val scanningProgressFormat: String
    val scanResultsTitle: String
    val noCleanIpsYet: String
    val useThisIpBtn: String
    val activeIpBadge: String
    val uploadTestBtn: String
    val testAllUploadsBtn: String
    val uploadTestingLabel: String
    val uploadFailedLabel: String
    val scanTipAkamai: String
    val importCleanIpsBtn: String
    val cleanIpsImportedToast: String
    // Tunnel Protocol & TLS Tuning
    val tunnelTuningTitle: String
    val tunnelTuningSubtitle: String
    val protocolPresetLabel: String
    val tlsProfileLabel: String
    val latencyMultiplierLabel: String
    val disableTimeoutsLabel: String
    // Anti-DPI Evasion Engine
    val dpiSectionTitle: String
    val dpiSectionSubtitle: String
    val dpiModeOff: String
    val dpiModeFragment: String
    val dpiModeStealth: String
    val dpiModeAnf: String
    val dpiModeTsfi: String
    val dpiModeAnfTsfi: String
    val dpiModeAnfHint: String
    val dpiModeTsfiHint: String
    val dpiModeAnfTsfiHint: String
    val dpiFragmentSizeLabel: String
    val dpiFragmentJitterLabel: String
    val dpiAutoTlsRotateLabel: String
    val dpiActiveBadge: String
    // Appearance, Theme, Color Palette & Language
    val appearanceSectionTitle: String
    val appearanceSectionSubtitle: String
    val themeModeLabel: String
    val themeModeAuto: String
    val themeModeDark: String
    val themeModeLight: String
    val colorPaletteLabel: String
    val wavingFlagBgTitle: String
    val wavingFlagBgSubtitle: String
    val paletteEmber: String
    val paletteCyberCyan: String
    val paletteRoyalViolet: String
    val paletteEmeraldPulse: String
    val paletteCrimsonGold: String
    val paletteOceanCobalt: String
    val languageSectionTitle: String
    val languageSectionSubtitle: String
    val languageAutoSystem: String
    // Core
    val coreSectionTitle: String
    val coreVersionLabel: String
    val coreReleasesLink: String
    val customConfigButton: String
    val customConfigDialogTitle: String
    val customConfigJsonLabel: String
    val embeddedServersLabel: String
    val invalidJsonError: String
    val bootstrapMissingTitle: String
    val bootstrapMissingDesc: String
    val bootstrapReadyBadge: String
    val importConfigJsonBtn: String
    val importServerEntriesBtn: String
    val importFromUrlBtn: String
    val importUrlDialogTitle: String
    val importUrlPlaceholder: String
    val importingUrlLabel: String
    val importUrlSuccessToast: String
    val importUrlFailedToast: String
    val resetCacheBtn: String
    val importSuccessToast: String
    val importFailedToast: String
    val cacheClearedToast: String
    // Per-App Proxy / Bypass
    val perAppTitle: String
    val perAppSubtitle: String
    val modeAllApps: String
    val modeProxySelected: String
    val modeBypassSelected: String
    val modeAllDesc: String
    val modeProxyDesc: String
    val modeBypassDesc: String
    val searchAppsPlaceholder: String
    val selectedCountFormat: String
    val selectAll: String
    val clearSelection: String
    val addPackageManual: String
    val addPackageDialogTitle: String
    val packageNameHint: String
    val noAppsFound: String
    val loadingApps: String
    // Logs
    val logsTitle: String
    val logsEmptyTitle: String
    val logsEmptySubtitle: String
    val filterAll: String
    val filterTunnel: String
    val filterWarnError: String
    val copyLogs: String
    val clearLogs: String
    // Help Guide
    val guideScreenTitle: String
    val guideScreenSubtitle: String
    val guideQuickStartTitle: String
    val guideQuickStartBody: String
    val guideDoubleHopTitle: String
    val guideDoubleHopBody: String
    val guideCloudflareTitle: String
    val guideCloudflareBody: String
    val guideAntiDpiTitle: String
    val guideAntiDpiBody: String
    val guidePerformanceTitle: String
    val guidePerformanceBody: String
    val guideTroubleshootTitle: String
    val guideTroubleshootBody: String
    // Kill Server confirmation, Reset Settings & Network Quality / Retry stages
    val killServerConfirmTitle: String
    val killServerConfirmMessage: String
    val killServerConfirmBtn: String
    val resetSettingsBtn: String
    val resetSettingsConfirmTitle: String
    val resetSettingsConfirmMessage: String
    val resetSettingsConfirmBtn: String
    val resetSettingsToast: String
    val stageAssessingNetwork: String
    val stageAssessingNetworkResult: String
    val stageRetrying: String

    fun paletteName(palette: PhoenixColorPalette): String = when (palette) {
        PhoenixColorPalette.EMBER -> paletteEmber
        PhoenixColorPalette.CYBER_CYAN -> paletteCyberCyan
        PhoenixColorPalette.ROYAL_VIOLET -> paletteRoyalViolet
        PhoenixColorPalette.EMERALD_PULSE -> paletteEmeraldPulse
        PhoenixColorPalette.CRIMSON_GOLD -> paletteCrimsonGold
        PhoenixColorPalette.OCEAN_COBALT -> paletteOceanCobalt
    }
}

object AppStringsProvider {
    fun get(language: AppLanguage): PhoenixStrings = when (language) {
        AppLanguage.FA -> PersianStrings
        AppLanguage.EN -> EnglishStrings
        AppLanguage.ZH -> ChineseStrings
        AppLanguage.RU -> RussianStrings
    }
}

val LocalAppStrings = staticCompositionLocalOf { AppStringsProvider.get(AppLanguage.EN) }
