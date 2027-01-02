package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.i18n.LocalAppStrings
import com.example.i18n.PhoenixStrings
import com.example.model.AppLanguage
import com.example.model.CfProxyScanState
import com.example.model.DpiEvasionMode
import com.example.model.EgressRegions
import com.example.model.FrontingCdnProvider
import com.example.model.IpScanProgress
import com.example.model.LanguagePreference
import com.example.model.Nat64Preset
import com.example.model.PhoenixSettings
import com.example.model.TlsProfilePreset
import com.example.model.TunnelProtocolPreset
import com.example.data.IntranetEscapeReport
import com.example.data.MtprotoProxyUtils
import com.example.data.MtprotoSecretKind
import com.example.data.ParsedMtprotoLink
import com.example.model.MtprotoRoutingMode
import com.example.model.UpstreamProxyProtocol
import com.example.ui.components.FrontingSectionCard
import com.example.ui.components.IntranetEscapeRadarCard
import com.example.ui.components.TunnelTuningSectionCard
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.PhoenixIcons
import com.example.viewmodel.UpstreamTestState
import com.example.vpn.BootstrapConfigStatus
import com.example.vpn.PsiphonConfigBuilder

private const val PSIPHON_RELEASES_URL = "https://github.com/Psiphon-Labs/psiphon-tunnel-core/releases"

private enum class SettingsCategory(
    val icon: ImageVector,
    val labelOf: (PhoenixStrings) -> String,
    val tag: String,
    val isAdvanced: Boolean,
) {
    APPEARANCE(PhoenixIcons.Palette, { it.catAppearance }, "cat_appearance", isAdvanced = false),
    NETWORK(PhoenixIcons.Router, { it.catNetwork }, "cat_network", isAdvanced = false),
    FRONTING(PhoenixIcons.Bolt, { it.catFronting }, "cat_fronting", isAdvanced = true),
    PROTOCOL(PhoenixIcons.Tune, { it.catProtocol }, "cat_protocol", isAdvanced = true),
    CORE(PhoenixIcons.Terminal, { it.catCore }, "cat_core", isAdvanced = true),
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ProxySettingsScreen(
    settings: PhoenixSettings,
    bootstrapStatus: BootstrapConfigStatus,
    lanIp: String,
    upstreamTestState: UpstreamTestState,
    scanProgress: IpScanProgress,
    cfProxyScanState: CfProxyScanState,
    intranetEscapeReport: IntranetEscapeReport,
    openIntranetRadarSignal: Int = 0,
    onToggleGhostMode: (Boolean) -> Unit,
    onTogglePsiphonCloudflare: (Boolean) -> Unit,
    onSaveCloudflareWorker: (
        workerUrl: String,
        workerSecret: String,
        cleanIp: String,
        proxyIpDomain: String,
        nat64Preset: Nat64Preset,
    ) -> Unit,
    onScanCfProxyIps: (proxyIpDomain: String) -> Unit,
    onPingCfCountryIps: (regionCode: String) -> Unit,
    onSelectCfCountry: (country: String, singleIp: String) -> Unit,
    onSaveRealDelayHost: (String) -> Unit,
    onToggleWavingFlagBg: (Boolean) -> Unit,
    onToggleNotificationFlagIcon: (Boolean) -> Unit,
    onRefreshLanIp: () -> Unit,
    onSaveLanProxy: (enabled: Boolean, socksPort: Int, httpPort: Int) -> Unit,
    onSaveUpstreamProxy: (
        enabled: Boolean,
        protocol: UpstreamProxyProtocol,
        host: String,
        port: Int,
        username: String,
        password: String,
        secret: String,
    ) -> Unit,
    onImportMtprotoLink: (String) -> ParsedMtprotoLink?,
    onSelectMtprotoRoutingMode: (MtprotoRoutingMode) -> Unit,
    onTestUpstreamProxy: (protocol: UpstreamProxyProtocol, host: String, port: Int, secret: String) -> Unit,
    onToggleIntranetSurvival: (Boolean) -> Unit,
    onStartIntranetRadar: () -> Unit,
    onStopIntranetRadar: () -> Unit,
    onConnectBestEscapeVector: () -> Unit,
    onToggleCustomDnsResolver: (String) -> Unit,
    onSaveFronting: (
        domainFrontingEnabled: Boolean,
        ipFrontingEnabled: Boolean,
        provider: FrontingCdnProvider,
        sniDomain: String,
        emptySni: Boolean,
        meekHost: String,
        cleanIp: String,
        customCidr: String,
    ) -> Unit,
    onSaveMultiConnection: (enabled: Boolean, count: Int) -> Unit,
    onStartFrontingScan: (
        provider: FrontingCdnProvider,
        fullScan: Boolean,
        sniDomain: String,
        emptySni: Boolean,
        meekHost: String,
        customCidr: String,
        ipv6Only: Boolean,
    ) -> Unit,
    onStopFrontingScan: () -> Unit,
    onToggleScannedIp: (ip: String, provider: FrontingCdnProvider) -> Unit,
    onSelectTopScannedIps: (count: Int) -> Unit,
    onTestIpUploadSpeed: (ip: String) -> Unit,
    onTestAllIpUploads: () -> Unit,
    onImportCleanIpsFile: (uri: Uri) -> Unit,
    onSaveIpScanConcurrency: (Int) -> Unit,
    onSaveIpScanTimeoutMs: (Int) -> Unit,
    onResetIpScanDefaults: () -> Unit,
    onSetUseIpv6: (Boolean) -> Unit,
    onSetPrioritizeIpv6: (Boolean) -> Unit,
    onSaveTunnelTuning: (
        protocolPreset: TunnelProtocolPreset,
        tlsProfile: TlsProfilePreset,
        latencyMultiplier: Float,
        disableTimeouts: Boolean,
    ) -> Unit,
    onSaveDpiEvasion: (
        mode: DpiEvasionMode,
        fragmentSize: Int,
        jitterMs: Int,
        autoTlsRotate: Boolean,
    ) -> Unit,
    onSaveMux: (enabled: Boolean, concurrency: Int) -> Unit,
    onSaveCustomCoreConfig: (configJson: String, serverEntries: String) -> Unit,
    onImportCoreFile: (uri: Uri, isServerEntriesFile: Boolean) -> Unit,
    onImportConfigUrl: (url: String, onDone: (Boolean) -> Unit) -> Unit,
    onResetPsiphonCache: () -> Unit,
    onResetAllSettings: () -> Unit,
    onSelectLanguagePreference: (LanguagePreference) -> Unit,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current

    var showAdvancedSettings by rememberSaveable { mutableStateOf(false) }
    var selectedCategory by rememberSaveable { mutableStateOf(SettingsCategory.APPEARANCE) }
    val settingsScrollState = rememberScrollState()
    val visibleCategories = remember(showAdvancedSettings) {
        if (showAdvancedSettings) {
            SettingsCategory.entries.filter { it.isAdvanced }
        } else {
            SettingsCategory.entries.filter { !it.isAdvanced }
        }
    }
    LaunchedEffect(showAdvancedSettings) {
        if (selectedCategory !in visibleCategories) {
            selectedCategory = visibleCategories.first()
        }
    }
    LaunchedEffect(openIntranetRadarSignal) {
        if (openIntranetRadarSignal > 0) {
            showAdvancedSettings = false
            selectedCategory = SettingsCategory.NETWORK
            kotlinx.coroutines.delay(140L)
            settingsScrollState.animateScrollTo(settingsScrollState.maxValue)
        }
    }

    val importConfigJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) onImportCoreFile(uri, false)
    }

    val importServerEntriesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) onImportCoreFile(uri, true)
    }

    var lanEnabled by remember(settings.lanProxyEnabled) { mutableStateOf(settings.lanProxyEnabled) }
    var socksPortText by remember(settings.localSocksPort) { mutableStateOf(settings.localSocksPort.toString()) }
    var httpPortText by remember(settings.localHttpPort) { mutableStateOf(settings.localHttpPort.toString()) }

    var upstreamEnabled by remember(settings.upstreamProxyEnabled) { mutableStateOf(settings.upstreamProxyEnabled) }
    var upstreamProtocol by remember(settings.upstreamProtocol) { mutableStateOf(settings.upstreamProtocol) }
    var upstreamHost by remember(settings.upstreamHost) { mutableStateOf(settings.upstreamHost) }
    var upstreamPortText by remember(settings.upstreamPort) { mutableStateOf(settings.upstreamPort.toString()) }
    var upstreamUser by remember(settings.upstreamUsername) { mutableStateOf(settings.upstreamUsername) }
    var upstreamPass by remember(settings.upstreamPassword) { mutableStateOf(settings.upstreamPassword) }
    var upstreamSecret by remember(settings.upstreamSecret) { mutableStateOf(settings.upstreamSecret) }
    var mtprotoLinkInput by remember { mutableStateOf("") }
    var mtprotoLinkFeedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var showPassword by remember { mutableStateOf(false) }

    var cfWorkerUrlText by remember(settings.cfWorkerUrl) { mutableStateOf(settings.cfWorkerUrl) }
    var cfWorkerSecretText by remember(settings.cfWorkerSecret) { mutableStateOf(settings.cfWorkerSecret) }
    var showCfSecret by remember { mutableStateOf(false) }
    var cfCleanIpText by remember(settings.cfCleanIp) { mutableStateOf(settings.cfCleanIp) }
    var cfProxyIpDomainText by remember(settings.cfProxyIpDomain) { mutableStateOf(settings.cfProxyIpDomain) }
    var cfNat64Preset by remember(settings.cfNat64Preset) { mutableStateOf(settings.cfNat64Preset) }
    var realDelayHostText by remember(settings.realDelayHost) { mutableStateOf(settings.realDelayHost) }
    val cfProxyGroups = remember(settings.cfCachedProxyGroupsJson) { settings.parsedCfProxyGroups() }
    var expandedCfCountry by remember { mutableStateOf(settings.cfSelectedCountry) }

    var showCoreConfigDialog by remember { mutableStateOf(false) }
    var showImportUrlDialog by remember { mutableStateOf(false) }
    var showResetSettingsDialog by remember { mutableStateOf(false) }
    var pendingCfCountryChange by remember { mutableStateOf<Triple<String, String, String>?>(null) }

    LaunchedEffect(Unit) {
        onRefreshLanIp()
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 620.dp)
                .fillMaxSize(),
        ) {
            // Header + Categorized Pill Strip
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = strings.settingsScreenTitle,
                        style = MaterialTheme.typography.headlineMedium,
                        color = cs.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = { showResetSettingsDialog = true },
                        shape = RoundedCornerShape(50),
                        border = BorderStroke(1.dp, cs.error.copy(alpha = 0.55f)),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = cs.error,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.testTag("header_reset_settings_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = strings.resetSettingsBtn,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = strings.resetSettingsBtn,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                val basicLabel = when (settings.language) {
                    AppLanguage.FA -> "تنظیمات ساده"
                    AppLanguage.ZH -> "基础设置"
                    AppLanguage.RU -> "Базовые"
                    AppLanguage.EN -> "Simple"
                }
                val advancedLabel = when (settings.language) {
                    AppLanguage.FA -> "تنظیمات پیشرفته"
                    AppLanguage.ZH -> "高级设置"
                    AppLanguage.RU -> "Расширенные"
                    AppLanguage.EN -> "Advanced"
                }

                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp),
                ) {
                    SegmentedButton(
                        selected = !showAdvancedSettings,
                        onClick = { showAdvancedSettings = false },
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                        modifier = Modifier.testTag("settings_mode_basic"),
                    ) {
                        Text(
                            text = basicLabel,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    SegmentedButton(
                        selected = showAdvancedSettings,
                        onClick = { showAdvancedSettings = true },
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                        modifier = Modifier.testTag("settings_mode_advanced"),
                    ) {
                        Text(
                            text = advancedLabel,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }

                LazyRow(
                    contentPadding = PaddingValues(horizontal = 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(visibleCategories) { category ->
                        val active = selectedCategory == category
                        Surface(
                            onClick = { selectedCategory = category },
                            shape = RoundedCornerShape(14.dp),
                            color = if (active) cs.primary else cs.surfaceContainer,
                            border = BorderStroke(
                                1.dp,
                                if (active) cs.primary else cs.outline.copy(alpha = 0.4f),
                            ),
                            modifier = Modifier.testTag(category.tag),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                Icon(
                                    imageVector = category.icon,
                                    contentDescription = category.labelOf(strings),
                                    tint = if (active) cs.onPrimary else cs.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = category.labelOf(strings),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (active) cs.onPrimary else cs.onSurface,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }

            // Active Category Content Pane
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(settingsScrollState)
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                when (selectedCategory) {
                    SettingsCategory.FRONTING -> {
                        FrontingSectionCard(
                            settings = settings,
                            scanProgress = scanProgress,
                            onSaveFronting = onSaveFronting,
                            onSaveMultiConnection = onSaveMultiConnection,
                            onStartScan = onStartFrontingScan,
                            onStopScan = onStopFrontingScan,
                            onToggleScannedIp = onToggleScannedIp,
                            onSelectTopScannedIps = onSelectTopScannedIps,
                            onTestIpUploadSpeed = onTestIpUploadSpeed,
                            onTestAllIpUploads = onTestAllIpUploads,
                            onImportCleanIpsFile = onImportCleanIpsFile,
                            onSaveIpScanConcurrency = onSaveIpScanConcurrency,
                            onSaveIpScanTimeoutMs = onSaveIpScanTimeoutMs,
                            onResetIpScanDefaults = onResetIpScanDefaults,
                            onSetUseIpv6 = onSetUseIpv6,
                            onSetPrioritizeIpv6 = onSetPrioritizeIpv6,
                        )
                    }

                    SettingsCategory.PROTOCOL -> {
                        TunnelTuningSectionCard(
                            settings = settings,
                            onSaveTunnelTuning = onSaveTunnelTuning,
                            onSaveDpiEvasion = onSaveDpiEvasion,
                            onSaveMux = onSaveMux,
                        )
                    }

                    SettingsCategory.NETWORK -> {
                        // Ghost Mode Card (Default ON — keeps Psiphon core alive when VPN is turned off)
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            color = cs.surfaceContainer,
                            border = BorderStroke(
                                1.dp,
                                if (settings.ghostModeEnabled) cs.secondary.copy(alpha = 0.55f) else cs.outline.copy(alpha = 0.4f),
                            ),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (settings.ghostModeEnabled) cs.secondary.copy(alpha = 0.18f) else cs.surfaceContainerHigh),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = PhoenixIcons.Ghost,
                                        contentDescription = strings.ghostModeTitle,
                                        tint = if (settings.ghostModeEnabled) cs.secondary else cs.onSurfaceVariant,
                                        modifier = Modifier.size(22.dp),
                                    )
                                }
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = strings.ghostModeTitle,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = cs.onSurface,
                                    )
                                    Text(
                                        text = strings.ghostModeSubtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = settings.ghostModeEnabled,
                                    onCheckedChange = onToggleGhostMode,
                                    modifier = Modifier.testTag("ghost_mode_switch"),
                                )
                            }
                        }

                        // Psiphon + CloudFlare Worker Configuration Card
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            color = cs.surfaceContainer,
                            border = BorderStroke(
                                1.dp,
                                if (settings.psiphonCloudflareEnabled) cs.tertiary.copy(alpha = 0.6f) else cs.outline.copy(alpha = 0.4f),
                            ),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(if (settings.psiphonCloudflareEnabled) cs.tertiary.copy(alpha = 0.18f) else cs.surfaceContainerHigh),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.DoubleHop,
                                            contentDescription = strings.cfWorkerSectionTitle,
                                            tint = if (settings.psiphonCloudflareEnabled) cs.tertiary else cs.primary,
                                            modifier = Modifier.size(22.dp),
                                        )
                                    }
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = strings.cfWorkerSectionTitle,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = cs.onSurface,
                                        )
                                        Text(
                                            text = strings.cfWorkerSectionSubtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = settings.psiphonCloudflareEnabled,
                                        onCheckedChange = onTogglePsiphonCloudflare,
                                        modifier = Modifier.testTag("settings_psiphon_cloudflare_switch"),
                                    )
                                }

                                OutlinedTextField(
                                    value = cfWorkerUrlText,
                                    onValueChange = { cfWorkerUrlText = it },
                                    label = { Text(strings.cfWorkerUrlLabel) },
                                    placeholder = {
                                        Text(
                                            text = strings.cfWorkerUrlPlaceholder,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant.copy(alpha = 0.7f),
                                        )
                                    },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("cf_worker_url_input"),
                                )

                                OutlinedTextField(
                                    value = cfWorkerSecretText,
                                    onValueChange = { cfWorkerSecretText = it },
                                    label = { Text(strings.cfWorkerSecretOptionalLabel) },
                                    singleLine = true,
                                    visualTransformation = if (showCfSecret) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { showCfSecret = !showCfSecret }) {
                                            Icon(
                                                imageVector = if (showCfSecret) PhoenixIcons.VisibilityOff else PhoenixIcons.Visibility,
                                                contentDescription = strings.cfWorkerSecretOptionalLabel,
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("cf_worker_secret_input"),
                                )

                                OutlinedTextField(
                                    value = cfCleanIpText,
                                    onValueChange = { cfCleanIpText = it },
                                    label = { Text(strings.cfCleanIpOptionalLabel) },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("cf_clean_ip_input"),
                                )

                                OutlinedTextField(
                                    value = cfProxyIpDomainText,
                                    onValueChange = { cfProxyIpDomainText = it },
                                    label = { Text(strings.cfProxyIpDomainLabel) },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("cf_proxyip_domain_input"),
                                )

                                // NAT64 /96 Prefix Presets (Rust Worker protocol)
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = strings.cfNat64Label,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = cs.onSurfaceVariant,
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Nat64Preset.entries.forEach { preset ->
                                            FilterChip(
                                                selected = cfNat64Preset == preset,
                                                onClick = {
                                                    cfNat64Preset = preset
                                                    onSaveCloudflareWorker(
                                                        cfWorkerUrlText,
                                                        cfWorkerSecretText,
                                                        cfCleanIpText,
                                                        cfProxyIpDomainText,
                                                        preset,
                                                    )
                                                },
                                                label = {
                                                    Text(
                                                        text = preset.label,
                                                        style = MaterialTheme.typography.labelMedium,
                                                    )
                                                },
                                                modifier = Modifier.testTag("cf_nat64_chip_${preset.key}"),
                                            )
                                        }
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            onSaveCloudflareWorker(
                                                cfWorkerUrlText,
                                                cfWorkerSecretText,
                                                cfCleanIpText,
                                                cfProxyIpDomainText,
                                                cfNat64Preset,
                                            )
                                        },
                                        modifier = Modifier
                                            .weight(0.85f)
                                            .testTag("cf_worker_save_button"),
                                    ) {
                                        Text(strings.save)
                                    }

                                    Button(
                                        onClick = {
                                            onScanCfProxyIps(cfProxyIpDomainText)
                                        },
                                        enabled = cfProxyScanState !is CfProxyScanState.Scanning,
                                        modifier = Modifier
                                            .weight(1.35f)
                                            .testTag("cf_scan_proxyips_button"),
                                    ) {
                                        if (cfProxyScanState is CfProxyScanState.Scanning) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp,
                                                color = cs.onPrimary,
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Text(
                                                text = strings.cfScanningProxyIps,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        } else {
                                            Icon(
                                                imageVector = PhoenixIcons.Public,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                text = strings.cfScanProxyIpsBtn,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }

                                if (cfProxyScanState is CfProxyScanState.Failure) {
                                    Text(
                                        text = cfProxyScanState.reason,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.error,
                                    )
                                }

                                HorizontalDivider(color = cs.outline.copy(alpha = 0.25f))

                                if (cfProxyGroups.isEmpty()) {
                                    Text(
                                        text = strings.cfProxyEmptyHint,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant,
                                    )
                                } else {
                                    val totalIps = cfProxyGroups.sumOf { it.proxies.size }
                                    Text(
                                        text = String.format(strings.cfProxyCountriesTitle, cfProxyGroups.size, totalIps),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold,
                                        color = cs.tertiary,
                                    )

                                    // All countries (auto) pill
                                    FilterChip(
                                        selected = settings.cfSelectedCountry.isBlank(),
                                        onClick = {
                                            expandedCfCountry = ""
                                            if (settings.cfSelectedCountry.isNotBlank()) {
                                                pendingCfCountryChange = Triple(strings.cfProxyMixedAll, "\uD83C\uDF10", "")
                                            }
                                        },
                                        label = {
                                            Text(
                                                text = "\uD83C\uDF10 ${strings.cfProxyMixedAll}",
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        },
                                        modifier = Modifier.testTag("cf_country_mixed"),
                                    )

                                    // Per-country Rust ProxyIP cards with TCP-443 Ping & specific IP selection
                                    Column(
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        cfProxyGroups.forEach { group ->
                                            val code = group.regionCode
                                            val regionItem = EgressRegions.findByCode(code.ifBlank { group.countryLabel })
                                            val fullName = regionItem.displayName(settings.language)
                                            val flag = if (code.length == 2) EgressRegions.flagForCode(code) else regionItem.flag
                                            val keyToStore = code.ifBlank { group.countryLabel }
                                            val isSelected = settings.cfSelectedCountry.equals(keyToStore, ignoreCase = true) ||
                                                settings.cfSelectedCountry.equals(group.countryLabel, ignoreCase = true)
                                            val isExpanded = expandedCfCountry.equals(keyToStore, ignoreCase = true)
                                            val isPingingThis = (cfProxyScanState as? CfProxyScanState.PingingCountry)
                                                ?.countryCode?.equals(keyToStore, ignoreCase = true) == true
                                            val bestPing = group.bestPingMs()

                                            Surface(
                                                shape = MaterialTheme.shapes.medium,
                                                color = if (isSelected) cs.tertiaryContainer.copy(alpha = 0.5f) else cs.surfaceContainerHigh,
                                                border = BorderStroke(
                                                    1.dp,
                                                    if (isSelected) cs.tertiary else cs.outline.copy(alpha = 0.28f),
                                                ),
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .testTag("cf_country_${keyToStore.lowercase()}"),
                                            ) {
                                                Column(
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                                ) {
                                                    Row(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .clickable {
                                                                expandedCfCountry = if (isExpanded) "" else keyToStore
                                                                if (!isSelected) {
                                                                    pendingCfCountryChange = Triple(fullName, flag, keyToStore)
                                                                }
                                                            },
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    ) {
                                                        Text(text = flag, fontSize = 20.sp)
                                                        Column(modifier = Modifier.weight(1f)) {
                                                            Text(
                                                                text = fullName,
                                                                style = MaterialTheme.typography.titleSmall,
                                                                fontWeight = FontWeight.SemiBold,
                                                                color = cs.onSurface,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis,
                                                            )
                                                            Text(
                                                                text = buildString {
                                                                    append("${group.proxies.size} IP")
                                                                    if (bestPing != null) append(" • ${bestPing}ms")
                                                                    if (isSelected && settings.cfSelectedProxyIp.isNotBlank()) {
                                                                        append(" • ${settings.cfSelectedProxyIp}")
                                                                    }
                                                                },
                                                                fontFamily = MonoFontFamily,
                                                                fontSize = 11.sp,
                                                                color = if (bestPing != null) cs.tertiary else cs.onSurfaceVariant,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis,
                                                            )
                                                        }

                                                        OutlinedButton(
                                                            onClick = {
                                                                expandedCfCountry = keyToStore
                                                                onPingCfCountryIps(keyToStore)
                                                            },
                                                            enabled = !isPingingThis,
                                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                                            modifier = Modifier.testTag("cf_ping_${keyToStore.lowercase()}"),
                                                        ) {
                                                            if (isPingingThis) {
                                                                CircularProgressIndicator(
                                                                    modifier = Modifier.size(14.dp),
                                                                    strokeWidth = 2.dp,
                                                                )
                                                            } else {
                                                                Text(
                                                                    text = strings.cfPingCountryIpsBtn,
                                                                    style = MaterialTheme.typography.labelSmall,
                                                                    maxLines = 1,
                                                                )
                                                            }
                                                        }
                                                    }

                                                    AnimatedVisibility(visible = isExpanded || isSelected) {
                                                        FlowRow(
                                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                                            modifier = Modifier.fillMaxWidth(),
                                                        ) {
                                                            FilterChip(
                                                                selected = isSelected && settings.cfSelectedProxyIp.isBlank(),
                                                                onClick = { onSelectCfCountry(keyToStore, "") },
                                                                label = {
                                                                    Text(
                                                                        text = strings.cfAutoFastestIpLabel,
                                                                        style = MaterialTheme.typography.labelSmall,
                                                                    )
                                                                },
                                                            )
                                                            group.proxies.take(12).forEach { ip ->
                                                                val pingMs = group.ipPings[ip]
                                                                val hasPingRecord = group.ipPings.containsKey(ip)
                                                                val pingSuffix = when {
                                                                    pingMs != null -> " [${pingMs}ms]"
                                                                    hasPingRecord -> " [${strings.cfTimeoutLabel}]"
                                                                    else -> ""
                                                                }
                                                                FilterChip(
                                                                    selected = isSelected && settings.cfSelectedProxyIp == ip,
                                                                    onClick = { onSelectCfCountry(keyToStore, ip) },
                                                                    label = {
                                                                        Text(
                                                                            text = "$ip$pingSuffix",
                                                                            fontFamily = MonoFontFamily,
                                                                            style = MaterialTheme.typography.labelSmall,
                                                                        )
                                                                    },
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Real Delay Target Domain Card (default: google.com)
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            color = cs.surfaceContainer,
                            border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.4f)),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(cs.primary.copy(alpha = 0.16f)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.NetworkCheck,
                                            contentDescription = strings.realDelayDomainTitle,
                                            tint = cs.primary,
                                            modifier = Modifier.size(22.dp),
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = strings.realDelayDomainTitle,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = cs.onSurface,
                                        )
                                        Text(
                                            text = strings.realDelayDomainSubtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    OutlinedTextField(
                                        value = realDelayHostText,
                                        onValueChange = { realDelayHostText = it },
                                        label = { Text(strings.realDelayDomainLabel) },
                                        singleLine = true,
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("real_delay_host_input"),
                                    )
                                    Button(
                                        onClick = { onSaveRealDelayHost(realDelayHostText) },
                                        modifier = Modifier.testTag("real_delay_host_save_button"),
                                    ) {
                                        Text(strings.save)
                                    }
                                }
                            }
                        }

                        // LAN Proxy Card
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            color = cs.surfaceContainer,
                            border = BorderStroke(
                                1.dp,
                                if (lanEnabled) cs.tertiary.copy(alpha = 0.55f) else cs.outline.copy(alpha = 0.4f),
                            ),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(if (lanEnabled) cs.tertiary.copy(alpha = 0.16f) else cs.surfaceContainerHigh),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.Router,
                                            contentDescription = strings.lanProxyTitle,
                                            tint = if (lanEnabled) cs.tertiary else cs.primary,
                                            modifier = Modifier.size(22.dp),
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = strings.lanProxyTitle,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = cs.onSurface,
                                        )
                                        Text(
                                            text = strings.lanProxySubtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = lanEnabled,
                                        onCheckedChange = { checked ->
                                            lanEnabled = checked
                                            onSaveLanProxy(
                                                checked,
                                                socksPortText.toIntOrNull() ?: settings.localSocksPort,
                                                httpPortText.toIntOrNull() ?: settings.localHttpPort,
                                            )
                                        },
                                        modifier = Modifier.testTag("lan_proxy_switch"),
                                    )
                                }

                                Surface(
                                    shape = MaterialTheme.shapes.medium,
                                    color = cs.surfaceContainerHigh,
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Column {
                                            Text(
                                                text = strings.detectedLanIp,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = cs.onSurfaceVariant,
                                            )
                                            Text(
                                                text = lanIp,
                                                fontFamily = MonoFontFamily,
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = cs.tertiary,
                                            )
                                        }
                                        IconButton(onClick = onRefreshLanIp) {
                                            Icon(
                                                imageVector = Icons.Rounded.Refresh,
                                                contentDescription = strings.detectedLanIp,
                                                tint = cs.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    OutlinedTextField(
                                        value = socksPortText,
                                        onValueChange = { input ->
                                            val filtered = input.filter { it.isDigit() }.take(5)
                                            socksPortText = filtered
                                            filtered.toIntOrNull()?.takeIf { it in 1024..65535 }?.let { port ->
                                                onSaveLanProxy(lanEnabled, port, httpPortText.toIntOrNull() ?: settings.localHttpPort)
                                            }
                                        },
                                        label = { Text(strings.socksPortLabel) },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("socks_port_input"),
                                    )
                                    OutlinedTextField(
                                        value = httpPortText,
                                        onValueChange = { input ->
                                            val filtered = input.filter { it.isDigit() }.take(5)
                                            httpPortText = filtered
                                            filtered.toIntOrNull()?.takeIf { it in 1024..65535 }?.let { port ->
                                                onSaveLanProxy(lanEnabled, socksPortText.toIntOrNull() ?: settings.localSocksPort, port)
                                            }
                                        },
                                        label = { Text(strings.httpPortLabel) },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("http_port_input"),
                                    )
                                }

                                AnimatedVisibility(visible = lanEnabled) {
                                    val sPort = socksPortText.toIntOrNull() ?: settings.localSocksPort
                                    val hPort = httpPortText.toIntOrNull() ?: settings.localHttpPort
                                    val lanSocks = "socks5://$lanIp:$sPort"
                                    val lanHttp = "http://$lanIp:$hPort"
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            text = strings.lanEndpointsHint,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                        )
                                        LanCopyChip(uri = lanSocks, copyLabel = strings.copy, onCopy = { onCopyText(lanSocks) })
                                        LanCopyChip(uri = lanHttp, copyLabel = strings.copy, onCopy = { onCopyText(lanHttp) })
                                    }
                                }
                            }
                        }

                        // Upstream Proxy Card
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            color = cs.surfaceContainer,
                            border = BorderStroke(
                                1.dp,
                                if (upstreamEnabled) cs.secondary.copy(alpha = 0.55f) else cs.outline.copy(alpha = 0.4f),
                            ),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(if (upstreamEnabled) cs.secondary.copy(alpha = 0.16f) else cs.surfaceContainerHigh),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.Hub,
                                            contentDescription = strings.upstreamProxyTitle,
                                            tint = if (upstreamEnabled) cs.secondary else cs.primary,
                                            modifier = Modifier.size(22.dp),
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = strings.upstreamProxyTitle,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = cs.onSurface,
                                        )
                                        Text(
                                            text = strings.upstreamProxySubtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = upstreamEnabled,
                                        onCheckedChange = { checked ->
                                            upstreamEnabled = checked
                                            onSaveUpstreamProxy(
                                                checked,
                                                upstreamProtocol,
                                                upstreamHost,
                                                upstreamPortText.toIntOrNull() ?: 8080,
                                                upstreamUser,
                                                upstreamPass,
                                                upstreamSecret,
                                            )
                                        },
                                        modifier = Modifier.testTag("upstream_proxy_switch"),
                                    )
                                }

                                AnimatedVisibility(visible = upstreamEnabled) {
                                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Text(
                                            text = strings.protocolLabel,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = cs.onSurfaceVariant,
                                        )
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            UpstreamProxyProtocol.entries.forEach { proto ->
                                                FilterChip(
                                                    selected = upstreamProtocol == proto,
                                                    onClick = {
                                                        upstreamProtocol = proto
                                                        val defaultPort = if (proto == UpstreamProxyProtocol.MTPROTO && upstreamPortText == "8080") {
                                                            "443"
                                                        } else {
                                                            upstreamPortText
                                                        }
                                                        upstreamPortText = defaultPort
                                                        onSaveUpstreamProxy(
                                                            upstreamEnabled,
                                                            proto,
                                                            upstreamHost,
                                                            defaultPort.toIntOrNull() ?: 443,
                                                            upstreamUser,
                                                            upstreamPass,
                                                            upstreamSecret,
                                                        )
                                                    },
                                                    label = {
                                                        Text(
                                                            text = proto.label,
                                                            fontFamily = MonoFontFamily,
                                                            fontWeight = FontWeight.SemiBold,
                                                        )
                                                    },
                                                    modifier = Modifier.testTag("upstream_proto_${proto.scheme}"),
                                                )
                                            }
                                        }

                                        // Quick Local Bridge Presets for Iran Intranet (dnstt / Slipstream & Local Relay / Tor)
                                        if (upstreamProtocol != UpstreamProxyProtocol.MTPROTO) {
                                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Text(
                                                    text = strings.upstreamPresetsLabel,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = cs.onSurfaceVariant,
                                                )
                                                FlowRow(
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                                ) {
                                                    AssistChip(
                                                        onClick = {
                                                            upstreamEnabled = true
                                                            upstreamProtocol = UpstreamProxyProtocol.SOCKS5
                                                            upstreamHost = "127.0.0.1"
                                                            upstreamPortText = "7000"
                                                            upstreamUser = ""
                                                            upstreamPass = ""
                                                            upstreamSecret = ""
                                                            onSaveUpstreamProxy(
                                                                true,
                                                                UpstreamProxyProtocol.SOCKS5,
                                                                "127.0.0.1",
                                                                7000,
                                                                "",
                                                                "",
                                                                "",
                                                            )
                                                        },
                                                        label = {
                                                            Text(
                                                                text = strings.upstreamPresetDnstt,
                                                                fontFamily = MonoFontFamily,
                                                                fontSize = 11.sp,
                                                            )
                                                        },
                                                        leadingIcon = {
                                                            Icon(
                                                                imageVector = PhoenixIcons.Dns,
                                                                contentDescription = null,
                                                                modifier = Modifier.size(16.dp),
                                                            )
                                                        },
                                                        modifier = Modifier.testTag("preset_dnstt_bridge"),
                                                    )
                                                    AssistChip(
                                                        onClick = {
                                                            upstreamEnabled = true
                                                            upstreamProtocol = UpstreamProxyProtocol.SOCKS5
                                                            upstreamHost = "127.0.0.1"
                                                            upstreamPortText = "1080"
                                                            upstreamUser = ""
                                                            upstreamPass = ""
                                                            upstreamSecret = ""
                                                            onSaveUpstreamProxy(
                                                                true,
                                                                UpstreamProxyProtocol.SOCKS5,
                                                                "127.0.0.1",
                                                                1080,
                                                                "",
                                                                "",
                                                                "",
                                                            )
                                                        },
                                                        label = {
                                                            Text(
                                                                text = strings.upstreamPresetLocalRelay,
                                                                fontFamily = MonoFontFamily,
                                                                fontSize = 11.sp,
                                                            )
                                                        },
                                                        leadingIcon = {
                                                            Icon(
                                                                imageVector = PhoenixIcons.Router,
                                                                contentDescription = null,
                                                                modifier = Modifier.size(16.dp),
                                                            )
                                                        },
                                                        modifier = Modifier.testTag("preset_local_relay"),
                                                    )
                                                }
                                            }
                                        }

                                        // MTProto Link Import Bar (visible when MTProto selected, or user pastes tg:// / t.me/proxy)
                                        if (upstreamProtocol == UpstreamProxyProtocol.MTPROTO) {
                                            Surface(
                                                shape = MaterialTheme.shapes.medium,
                                                color = cs.surfaceContainerHigh.copy(alpha = 0.7f),
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Column(
                                                    modifier = Modifier.padding(12.dp),
                                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                                ) {
                                                    OutlinedTextField(
                                                        value = mtprotoLinkInput,
                                                        onValueChange = { raw ->
                                                            mtprotoLinkInput = raw
                                                            mtprotoLinkFeedback = null
                                                            val autoParsed = MtprotoProxyUtils.parseMtprotoLink(raw)
                                                            if (autoParsed != null) {
                                                                upstreamProtocol = UpstreamProxyProtocol.MTPROTO
                                                                upstreamHost = autoParsed.server
                                                                upstreamPortText = autoParsed.port.toString()
                                                                upstreamSecret = autoParsed.secret
                                                                onImportMtprotoLink(raw)
                                                                mtprotoLinkFeedback = true to strings.mtprotoImportSuccess
                                                            }
                                                        },
                                                        label = { Text(strings.mtprotoLinkLabel) },
                                                        placeholder = { Text(strings.mtprotoLinkPlaceholder, fontSize = 11.sp) },
                                                        singleLine = true,
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .testTag("mtproto_link_input"),
                                                    )
                                                    Row(
                                                        modifier = Modifier.fillMaxWidth(),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    ) {
                                                        OutlinedButton(
                                                            onClick = {
                                                                val parsed = onImportMtprotoLink(mtprotoLinkInput)
                                                                if (parsed != null) {
                                                                    upstreamProtocol = UpstreamProxyProtocol.MTPROTO
                                                                    upstreamHost = parsed.server
                                                                    upstreamPortText = parsed.port.toString()
                                                                    upstreamSecret = parsed.secret
                                                                    mtprotoLinkFeedback = true to strings.mtprotoImportSuccess
                                                                } else {
                                                                    mtprotoLinkFeedback = false to strings.mtprotoImportInvalid
                                                                }
                                                            },
                                                            enabled = mtprotoLinkInput.isNotBlank(),
                                                            modifier = Modifier.testTag("mtproto_import_button"),
                                                        ) {
                                                            Icon(
                                                                imageVector = PhoenixIcons.Link,
                                                                contentDescription = null,
                                                                modifier = Modifier.size(16.dp),
                                                            )
                                                            Spacer(Modifier.width(6.dp))
                                                            Text(strings.mtprotoImportBtn)
                                                        }
                                                        mtprotoLinkFeedback?.let { (ok, msg) ->
                                                            Text(
                                                                text = msg,
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = if (ok) cs.tertiary else cs.error,
                                                                maxLines = 2,
                                                                overflow = TextOverflow.Ellipsis,
                                                                modifier = Modifier.weight(1f),
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }

                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            OutlinedTextField(
                                                value = upstreamHost,
                                                onValueChange = { value ->
                                                    val parsedFromPaste = MtprotoProxyUtils.parseMtprotoLink(value)
                                                    if (parsedFromPaste != null) {
                                                        upstreamProtocol = UpstreamProxyProtocol.MTPROTO
                                                        upstreamHost = parsedFromPaste.server
                                                        upstreamPortText = parsedFromPaste.port.toString()
                                                        upstreamSecret = parsedFromPaste.secret
                                                        onImportMtprotoLink(value)
                                                        mtprotoLinkFeedback = true to strings.mtprotoImportSuccess
                                                    } else {
                                                        upstreamHost = value
                                                        onSaveUpstreamProxy(
                                                            upstreamEnabled,
                                                            upstreamProtocol,
                                                            value,
                                                            upstreamPortText.toIntOrNull() ?: 8080,
                                                            upstreamUser,
                                                            upstreamPass,
                                                            upstreamSecret,
                                                        )
                                                    }
                                                },
                                                label = { Text(strings.hostLabel) },
                                                singleLine = true,
                                                modifier = Modifier
                                                    .weight(1.6f)
                                                    .testTag("upstream_host_input"),
                                            )
                                            OutlinedTextField(
                                                value = upstreamPortText,
                                                onValueChange = { input ->
                                                    val filtered = input.filter { it.isDigit() }.take(5)
                                                    upstreamPortText = filtered
                                                    filtered.toIntOrNull()?.takeIf { it in 1..65535 }?.let { port ->
                                                        onSaveUpstreamProxy(
                                                            upstreamEnabled,
                                                            upstreamProtocol,
                                                            upstreamHost,
                                                            port,
                                                            upstreamUser,
                                                            upstreamPass,
                                                            upstreamSecret,
                                                        )
                                                    }
                                                },
                                                label = { Text(strings.portLabel) },
                                                singleLine = true,
                                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .testTag("upstream_port_input"),
                                            )
                                        }

                                        if (upstreamProtocol == UpstreamProxyProtocol.MTPROTO) {
                                            OutlinedTextField(
                                                value = upstreamSecret,
                                                onValueChange = { value ->
                                                    upstreamSecret = value
                                                    onSaveUpstreamProxy(
                                                        upstreamEnabled,
                                                        upstreamProtocol,
                                                        upstreamHost,
                                                        upstreamPortText.toIntOrNull() ?: 443,
                                                        upstreamUser,
                                                        upstreamPass,
                                                        value,
                                                    )
                                                },
                                                label = { Text(strings.mtprotoSecretLabel) },
                                                supportingText = { Text(strings.mtprotoSecretHint) },
                                                singleLine = true,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .testTag("upstream_secret_input"),
                                            )

                                            val (secretKind, fakeTlsSni) = remember(upstreamSecret) {
                                                MtprotoProxyUtils.decodeSecretInfo(upstreamSecret)
                                            }
                                            if (upstreamSecret.isNotBlank() && secretKind != MtprotoSecretKind.INVALID) {
                                                val badgeText = when (secretKind) {
                                                    MtprotoSecretKind.EE_FAKE_TLS -> String.format(
                                                        strings.mtprotoFakeTlsBadge,
                                                        fakeTlsSni.ifBlank { "default" },
                                                    )
                                                    MtprotoSecretKind.DD_RANDOM_PADDING -> strings.mtprotoDdBadge
                                                    else -> strings.mtprotoStdBadge
                                                }
                                                Surface(
                                                    shape = RoundedCornerShape(8.dp),
                                                    color = cs.tertiaryContainer.copy(alpha = 0.65f),
                                                ) {
                                                    Text(
                                                        text = badgeText,
                                                        fontFamily = MonoFontFamily,
                                                        fontSize = 11.sp,
                                                        color = cs.onTertiaryContainer,
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                                    )
                                                }
                                            }

                                            // MTProto Routing Mode Selector: Upstream (with Psiphon) vs Direct (Full Device, No Psiphon)
                                            Surface(
                                                shape = MaterialTheme.shapes.medium,
                                                color = cs.surfaceContainerHigh.copy(alpha = 0.72f),
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Column(
                                                    modifier = Modifier.padding(12.dp),
                                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                                ) {
                                                    Text(
                                                        text = strings.mtprotoRoutingModeLabel,
                                                        style = MaterialTheme.typography.labelMedium,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = cs.onSurface,
                                                    )
                                                    FlowRow(
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                                    ) {
                                                        FilterChip(
                                                            selected = settings.mtprotoRoutingMode == MtprotoRoutingMode.UPSTREAM_PSIPHON,
                                                            onClick = { onSelectMtprotoRoutingMode(MtprotoRoutingMode.UPSTREAM_PSIPHON) },
                                                            leadingIcon = {
                                                                Icon(
                                                                    imageVector = PhoenixIcons.DoubleHop,
                                                                    contentDescription = null,
                                                                    modifier = Modifier.size(16.dp),
                                                                )
                                                            },
                                                            label = {
                                                                Text(
                                                                    text = strings.mtprotoModeUpstream,
                                                                    style = MaterialTheme.typography.labelMedium,
                                                                    fontWeight = FontWeight.SemiBold,
                                                                )
                                                            },
                                                            modifier = Modifier.testTag("mtproto_mode_upstream"),
                                                        )
                                                        FilterChip(
                                                            selected = settings.mtprotoRoutingMode == MtprotoRoutingMode.DIRECT_NO_PSIPHON,
                                                            onClick = { onSelectMtprotoRoutingMode(MtprotoRoutingMode.DIRECT_NO_PSIPHON) },
                                                            leadingIcon = {
                                                                Icon(
                                                                    imageVector = PhoenixIcons.Bolt,
                                                                    contentDescription = null,
                                                                    modifier = Modifier.size(16.dp),
                                                                )
                                                            },
                                                            label = {
                                                                Text(
                                                                    text = strings.mtprotoModeDirect,
                                                                    style = MaterialTheme.typography.labelMedium,
                                                                    fontWeight = FontWeight.SemiBold,
                                                                )
                                                            },
                                                            modifier = Modifier.testTag("mtproto_mode_direct"),
                                                        )
                                                    }
                                                    Text(
                                                        text = if (settings.mtprotoRoutingMode == MtprotoRoutingMode.DIRECT_NO_PSIPHON) {
                                                            strings.mtprotoDirectModeNote
                                                        } else {
                                                            strings.mtprotoModeNote
                                                        },
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = cs.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                        } else {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            ) {
                                                OutlinedTextField(
                                                    value = upstreamUser,
                                                    onValueChange = { value ->
                                                        upstreamUser = value
                                                        onSaveUpstreamProxy(
                                                            upstreamEnabled,
                                                            upstreamProtocol,
                                                            upstreamHost,
                                                            upstreamPortText.toIntOrNull() ?: 8080,
                                                            value,
                                                            upstreamPass,
                                                            upstreamSecret,
                                                        )
                                                    },
                                                    label = { Text(strings.usernameOptional) },
                                                    singleLine = true,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                OutlinedTextField(
                                                    value = upstreamPass,
                                                    onValueChange = { value ->
                                                        upstreamPass = value
                                                        onSaveUpstreamProxy(
                                                            upstreamEnabled,
                                                            upstreamProtocol,
                                                            upstreamHost,
                                                            upstreamPortText.toIntOrNull() ?: 8080,
                                                            upstreamUser,
                                                            value,
                                                            upstreamSecret,
                                                        )
                                                    },
                                                    label = { Text(strings.passwordOptional) },
                                                    singleLine = true,
                                                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                                    trailingIcon = {
                                                        IconButton(onClick = { showPassword = !showPassword }) {
                                                            Icon(
                                                                imageVector = if (showPassword) PhoenixIcons.VisibilityOff else PhoenixIcons.Visibility,
                                                                contentDescription = strings.passwordOptional,
                                                            )
                                                        }
                                                    },
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                        }

                                        val previewUrl = settings.copy(
                                            upstreamProxyEnabled = upstreamEnabled,
                                            upstreamProtocol = upstreamProtocol,
                                            upstreamHost = upstreamHost,
                                            upstreamPort = upstreamPortText.toIntOrNull() ?: 8080,
                                            upstreamUsername = upstreamUser,
                                            upstreamPassword = upstreamPass,
                                            upstreamSecret = upstreamSecret,
                                        ).buildUpstreamDisplayUrl(maskPassword = true)

                                        if (previewUrl.isNotBlank()) {
                                            Surface(
                                                shape = MaterialTheme.shapes.small,
                                                color = cs.surfaceContainerHigh,
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Column(modifier = Modifier.padding(10.dp)) {
                                                    Text(
                                                        text = strings.previewUriLabel,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = cs.onSurfaceVariant,
                                                    )
                                                    Text(
                                                        text = previewUrl,
                                                        fontFamily = MonoFontFamily,
                                                        fontSize = 12.sp,
                                                        color = cs.secondary,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                        }

                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            OutlinedButton(
                                                onClick = {
                                                    val port = upstreamPortText.toIntOrNull() ?: 8080
                                                    onTestUpstreamProxy(upstreamProtocol, upstreamHost, port, upstreamSecret)
                                                },
                                                enabled = upstreamHost.isNotBlank() && upstreamTestState !is UpstreamTestState.Testing,
                                                modifier = Modifier.testTag("test_upstream_button"),
                                            ) {
                                                if (upstreamTestState is UpstreamTestState.Testing) {
                                                    CircularProgressIndicator(
                                                        modifier = Modifier.size(16.dp),
                                                        strokeWidth = 2.dp,
                                                    )
                                                    Spacer(Modifier.width(8.dp))
                                                    Text(strings.testingConnection)
                                                } else {
                                                    Icon(
                                                        imageVector = PhoenixIcons.NetworkCheck,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                    Spacer(Modifier.width(8.dp))
                                                    Text(strings.testConnection)
                                                }
                                            }

                                            when (upstreamTestState) {
                                                is UpstreamTestState.Success -> {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                        modifier = Modifier.weight(1f),
                                                    ) {
                                                        Icon(
                                                            imageVector = Icons.Rounded.CheckCircle,
                                                            contentDescription = null,
                                                            tint = cs.tertiary,
                                                            modifier = Modifier.size(16.dp),
                                                        )
                                                        Text(
                                                            text = String.format(strings.proxyReachable, upstreamTestState.latencyMs),
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = cs.tertiary,
                                                        )
                                                    }
                                                }
                                                is UpstreamTestState.Failure -> {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                        modifier = Modifier.weight(1f),
                                                    ) {
                                                        Icon(
                                                            imageVector = PhoenixIcons.ErrorOutline,
                                                            contentDescription = null,
                                                            tint = cs.error,
                                                            modifier = Modifier.size(16.dp),
                                                        )
                                                        Text(
                                                            text = String.format(strings.proxyUnreachable, upstreamTestState.reason),
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = cs.error,
                                                            maxLines = 2,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                    }
                                                }
                                                else -> Unit
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // 6-Vector Intranet Escape Radar & Survival Mode Card
                        IntranetEscapeRadarCard(
                            settings = settings,
                            report = intranetEscapeReport,
                            onToggleIntranetSurvival = onToggleIntranetSurvival,
                            onStartScan = onStartIntranetRadar,
                            onStopScan = onStopIntranetRadar,
                            onConnectBestEscapeVector = onConnectBestEscapeVector,
                            onToggleCustomDnsResolver = onToggleCustomDnsResolver,
                            onCopyDnsIp = onCopyText,
                        )
                    }

                    SettingsCategory.APPEARANCE -> {
                        // Display & Flag Options Card (Theme Mode & Color Palette moved to Top Header)
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            color = cs.surfaceContainer,
                            border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.4f)),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                // Waving Country Flag Background Switch
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable { onToggleWavingFlagBg(!settings.wavingFlagBackgroundEnabled) }
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(
                                                if (settings.wavingFlagBackgroundEnabled) {
                                                    cs.tertiary.copy(alpha = 0.16f)
                                                } else {
                                                    cs.surfaceContainerHigh
                                                },
                                            ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.Public,
                                            contentDescription = strings.wavingFlagBgTitle,
                                            tint = if (settings.wavingFlagBackgroundEnabled) cs.tertiary else cs.onSurfaceVariant,
                                            modifier = Modifier.size(21.dp),
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = strings.wavingFlagBgTitle,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = cs.onSurface,
                                        )
                                        Text(
                                            text = strings.wavingFlagBgSubtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = settings.wavingFlagBackgroundEnabled,
                                        onCheckedChange = onToggleWavingFlagBg,
                                        modifier = Modifier.testTag("waving_flag_bg_switch"),
                                    )
                                }

                                HorizontalDivider(color = cs.outline.copy(alpha = 0.22f))

                                // Notification Country Flag Icon Switch inside Appearance Settings
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable { onToggleNotificationFlagIcon(!settings.notificationFlagIconEnabled) }
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(
                                                if (settings.notificationFlagIconEnabled) {
                                                    cs.primary.copy(alpha = 0.16f)
                                                } else {
                                                    cs.surfaceContainerHigh
                                                },
                                            ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = "\uD83C\uDFC1",
                                            fontSize = 19.sp,
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = strings.notificationFlagIconTitle,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = cs.onSurface,
                                        )
                                        Text(
                                            text = strings.notificationFlagIconSubtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = settings.notificationFlagIconEnabled,
                                        onCheckedChange = onToggleNotificationFlagIcon,
                                        modifier = Modifier.testTag("notification_flag_icon_switch"),
                                    )
                                }
                            }
                        }

                        // Language Card (Auto System + 4 Languages)
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            color = cs.surfaceContainer,
                            border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.4f)),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(cs.primary.copy(alpha = 0.16f)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.Language,
                                            contentDescription = strings.languageSectionTitle,
                                            tint = cs.primary,
                                            modifier = Modifier.size(22.dp),
                                        )
                                    }
                                    Column {
                                        Text(
                                            text = strings.languageSectionTitle,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = cs.onSurface,
                                        )
                                        Text(
                                            text = strings.languageSectionSubtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                        )
                                    }
                                }

                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    FilterChip(
                                        selected = settings.languagePreference == LanguagePreference.SYSTEM,
                                        onClick = { onSelectLanguagePreference(LanguagePreference.SYSTEM) },
                                        label = {
                                            Text(
                                                text = strings.languageAutoSystem,
                                                style = MaterialTheme.typography.labelLarge,
                                            )
                                        },
                                        modifier = Modifier.testTag("lang_chip_system"),
                                    )
                                    AppLanguage.entries.forEach { lang ->
                                        val pref = LanguagePreference.fromCode(lang.code)
                                        FilterChip(
                                            selected = settings.languagePreference == pref,
                                            onClick = { onSelectLanguagePreference(pref) },
                                            label = {
                                                Text(
                                                    text = "${lang.nativeName} (${lang.shortBadge})",
                                                    style = MaterialTheme.typography.labelLarge,
                                                )
                                            },
                                            modifier = Modifier.testTag("lang_chip_${lang.code}"),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    SettingsCategory.CORE -> {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            color = cs.surfaceContainer,
                            border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.4f)),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(cs.primary.copy(alpha = 0.16f)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.Terminal,
                                            contentDescription = strings.coreSectionTitle,
                                            tint = cs.primary,
                                            modifier = Modifier.size(22.dp),
                                        )
                                    }
                                    Column {
                                        Text(
                                            text = strings.coreSectionTitle,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = cs.onSurface,
                                        )
                                        Text(
                                            text = strings.coreVersionLabel,
                                            fontFamily = MonoFontFamily,
                                            fontSize = 11.5.sp,
                                            color = cs.onSurfaceVariant,
                                        )
                                    }
                                }

                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = MaterialTheme.shapes.medium,
                                    color = if (bootstrapStatus.isReady) cs.tertiaryContainer.copy(alpha = 0.4f) else cs.secondaryContainer.copy(alpha = 0.5f),
                                    border = BorderStroke(
                                        1.dp,
                                        if (bootstrapStatus.isReady) cs.tertiary.copy(alpha = 0.5f) else cs.secondary.copy(alpha = 0.55f),
                                    ),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(12.dp),
                                        verticalAlignment = Alignment.Top,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Icon(
                                            imageVector = if (bootstrapStatus.isReady) Icons.Rounded.CheckCircle else PhoenixIcons.ErrorOutline,
                                            contentDescription = null,
                                            tint = if (bootstrapStatus.isReady) cs.tertiary else cs.secondary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = if (bootstrapStatus.isReady) strings.bootstrapReadyBadge else strings.bootstrapMissingTitle,
                                                style = MaterialTheme.typography.labelLarge,
                                                color = cs.onSurface,
                                            )
                                            if (!bootstrapStatus.isReady) {
                                                Text(
                                                    text = strings.bootstrapMissingDesc,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = cs.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }

                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    OutlinedButton(
                                        onClick = { importConfigJsonLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                                        modifier = Modifier.testTag("import_config_json_button"),
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.FileOpen,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(strings.importConfigJsonBtn, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }

                                    OutlinedButton(
                                        onClick = { importServerEntriesLauncher.launch(arrayOf("text/plain", "application/octet-stream", "*/*")) },
                                        modifier = Modifier.testTag("import_server_entries_button"),
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.FileOpen,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(strings.importServerEntriesBtn, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }

                                    OutlinedButton(
                                        onClick = { showImportUrlDialog = true },
                                        modifier = Modifier.testTag("import_from_url_button"),
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.Link,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(strings.importFromUrlBtn, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }

                                    OutlinedButton(
                                        onClick = { showCoreConfigDialog = true },
                                        modifier = Modifier.testTag("custom_core_config_button"),
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.Code,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(strings.customConfigButton, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }

                                    OutlinedButton(
                                        onClick = onResetPsiphonCache,
                                        modifier = Modifier.testTag("reset_psiphon_cache_button"),
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.DeleteSweep,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(strings.resetCacheBtn, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }

                                    OutlinedButton(
                                        onClick = { showResetSettingsDialog = true },
                                        border = BorderStroke(1.dp, cs.error.copy(alpha = 0.6f)),
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            contentColor = cs.error,
                                        ),
                                        modifier = Modifier.testTag("core_reset_settings_button"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Refresh,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(strings.resetSettingsBtn, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }

                                TextButton(
                                    onClick = {
                                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PSIPHON_RELEASES_URL))
                                        runCatching { context.startActivity(intent) }
                                    },
                                    modifier = Modifier.testTag("psiphon_github_link"),
                                ) {
                                    Text(text = strings.coreReleasesLink)
                                    Spacer(Modifier.width(6.dp))
                                    Icon(
                                        imageVector = PhoenixIcons.OpenInNew,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
            }
        }
    }

    if (showCoreConfigDialog) {
        var jsonDraft by remember { mutableStateOf(settings.customPsiphonConfigJson) }
        var entriesDraft by remember { mutableStateOf(settings.embeddedServerEntries) }
        var jsonError by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { showCoreConfigDialog = false },
            title = { Text(strings.customConfigDialogTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = jsonDraft,
                        onValueChange = {
                            jsonDraft = it
                            jsonError = !PsiphonConfigBuilder.isValidJson(it)
                        },
                        label = { Text(strings.customConfigJsonLabel) },
                        isError = jsonError,
                        supportingText = if (jsonError) {
                            { Text(strings.invalidJsonError) }
                        } else null,
                        minLines = 4,
                        maxLines = 7,
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = entriesDraft,
                        onValueChange = { entriesDraft = it },
                        label = { Text(strings.embeddedServersLabel) },
                        minLines = 2,
                        maxLines = 4,
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (PsiphonConfigBuilder.isValidJson(jsonDraft)) {
                            onSaveCustomCoreConfig(jsonDraft.trim(), entriesDraft.trim())
                            showCoreConfigDialog = false
                        } else {
                            jsonError = true
                        }
                    },
                ) {
                    Text(strings.save)
                }
            },
            dismissButton = {
                TextButton(onClick = { showCoreConfigDialog = false }) {
                    Text(strings.cancel)
                }
            },
        )
    }

    if (showImportUrlDialog) {
        var urlDraft by remember { mutableStateOf("") }
        var isFetching by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { if (!isFetching) showImportUrlDialog = false },
            title = { Text(strings.importUrlDialogTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = urlDraft,
                        onValueChange = { urlDraft = it },
                        placeholder = { Text(strings.importUrlPlaceholder) },
                        singleLine = true,
                        enabled = !isFetching,
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("import_url_input"),
                    )
                    if (isFetching) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text(
                                text = strings.importingUrlLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        isFetching = true
                        onImportConfigUrl(urlDraft.trim()) { ok ->
                            isFetching = false
                            if (ok) showImportUrlDialog = false
                        }
                    },
                    enabled = urlDraft.isNotBlank() && !isFetching,
                    modifier = Modifier.testTag("confirm_import_url_button"),
                ) {
                    Text(strings.save)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showImportUrlDialog = false },
                    enabled = !isFetching,
                ) {
                    Text(strings.cancel)
                }
            },
        )
    }

    if (showResetSettingsDialog) {
        AlertDialog(
            onDismissRequest = { showResetSettingsDialog = false },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = strings.resetSettingsConfirmTitle,
                    tint = cs.error,
                )
            },
            title = {
                Text(
                    text = strings.resetSettingsConfirmTitle,
                    style = MaterialTheme.typography.titleLarge,
                    color = cs.onSurface,
                )
            },
            text = {
                Text(
                    text = strings.resetSettingsConfirmMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showResetSettingsDialog = false
                        onResetAllSettings()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = cs.error,
                        contentColor = cs.onError,
                    ),
                    modifier = Modifier.testTag("confirm_reset_settings_button"),
                ) {
                    Text(strings.resetSettingsConfirmBtn)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showResetSettingsDialog = false },
                    modifier = Modifier.testTag("cancel_reset_settings_button"),
                ) {
                    Text(strings.cancel)
                }
            },
        )
    }

    val pendingCf = pendingCfCountryChange
    if (pendingCf != null) {
        val (displayName, flag, targetKey) = pendingCf
        AlertDialog(
            onDismissRequest = { pendingCfCountryChange = null },
            icon = {
                Text(
                    text = flag,
                    fontSize = 28.sp,
                )
            },
            title = {
                Text(
                    text = strings.confirmChangeCountryTitle,
                    style = MaterialTheme.typography.titleLarge,
                    color = cs.onSurface,
                )
            },
            text = {
                Text(
                    text = String.format(strings.confirmChangeCountryMessage, displayName),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingCfCountryChange = null
                        onSelectCfCountry(targetKey, "")
                    },
                    modifier = Modifier.testTag("confirm_settings_cf_country_button"),
                ) {
                    Text(strings.confirmActionBtn)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingCfCountryChange = null },
                    modifier = Modifier.testTag("cancel_settings_cf_country_button"),
                ) {
                    Text(strings.cancel)
                }
            },
        )
    }
}

@Composable
private fun LanCopyChip(
    uri: String,
    copyLabel: String,
    onCopy: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = cs.surfaceContainerHigh,
        border = BorderStroke(1.dp, cs.tertiary.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = uri,
                fontFamily = MonoFontFamily,
                fontSize = 12.sp,
                color = cs.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onCopy) {
                Icon(
                    imageVector = PhoenixIcons.ContentCopy,
                    contentDescription = copyLabel,
                    tint = cs.tertiary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
