package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.NetworkUtils
import com.example.i18n.LocalAppStrings
import com.example.model.AppLanguage
import com.example.model.ConnectionStage
import com.example.model.CountryRaceState
import com.example.model.DpiEvasionMode
import com.example.model.EgressRegionItem
import com.example.model.EgressRegions
import com.example.model.PerAppMode
import com.example.model.PhoenixSettings
import com.example.model.RealDelayState
import com.example.model.TunnelStatus
import com.example.model.TunnelTelemetry
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.PhoenixIcons
import com.example.vpn.BootstrapConfigStatus

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TunnelDashboardScreen(
    settings: PhoenixSettings,
    telemetry: TunnelTelemetry,
    connectionStage: ConnectionStage,
    realDelayState: RealDelayState,
    countryRaceState: CountryRaceState = CountryRaceState(),
    bootstrapStatus: BootstrapConfigStatus,
    lanIp: String,
    elapsedSeconds: Long,
    onToggleConnection: () -> Unit,
    onReconnect: () -> Unit,
    onKillServer: () -> Unit,
    onTestRealDelay: () -> Unit,
    onTestAllCountries: () -> Unit = {},
    onTestCountryServers: (String) -> Unit = {},
    onToggleAutoMode: (Boolean) -> Unit,
    onToggleDnsHunter: (Boolean) -> Unit,
    onOpenDnsHunterSettings: () -> Unit,
    onTogglePsiphonInPsiphon: (Boolean) -> Unit,
    onTogglePsiphonCloudflare: (Boolean) -> Unit,
    onToggleMux: (Boolean) -> Unit,
    onSelectRegion: (String) -> Unit,
    onSelectCfCountry: (String, String) -> Unit,
    onOpenSettingsTab: () -> Unit,
    onOpenAppsTab: () -> Unit,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme
    var showRegionSheet by remember { mutableStateOf(false) }
    var showKillServerConfirmDialog by remember { mutableStateOf(false) }
    var showDisableAutoModeConfirmDialog by remember { mutableStateOf(false) }
    var pendingCountryChange by remember { mutableStateOf<PendingCountryChange?>(null) }

    val requestToggleAutoMode: (Boolean) -> Unit = { targetEnabled ->
        if (!targetEnabled && settings.autoModeEnabled) {
            showDisableAutoModeConfirmDialog = true
        } else {
            onToggleAutoMode(targetEnabled)
        }
    }

    val activeAccent by animateColorAsState(
        targetValue = when (telemetry.status) {
            TunnelStatus.CONNECTED -> cs.tertiary
            TunnelStatus.GHOST_STANDBY -> cs.secondary
            TunnelStatus.CONNECTING, TunnelStatus.WAITING_FOR_NETWORK, TunnelStatus.STOPPING -> cs.secondary
            TunnelStatus.ERROR -> cs.error
            TunnelStatus.DISCONNECTED -> cs.primary
        },
        animationSpec = spring(),
        label = "accent_color",
    )

    val statusText = when (telemetry.status) {
        TunnelStatus.DISCONNECTED -> strings.statusDisconnected
        TunnelStatus.CONNECTING -> strings.statusConnecting
        TunnelStatus.CONNECTED -> strings.statusConnected
        TunnelStatus.GHOST_STANDBY -> strings.statusGhostStandby
        TunnelStatus.WAITING_FOR_NETWORK -> strings.statusWaitingNetwork
        TunnelStatus.STOPPING -> strings.statusStopping
        TunnelStatus.ERROR -> strings.statusError
    }

    val isCoreAlive = telemetry.status == TunnelStatus.CONNECTED ||
        telemetry.status == TunnelStatus.GHOST_STANDBY

    val isActiveOrBusy = isCoreAlive ||
        telemetry.status == TunnelStatus.CONNECTING ||
        telemetry.status == TunnelStatus.WAITING_FOR_NETWORK

    val orbActionHint = when (telemetry.status) {
        TunnelStatus.CONNECTED -> if (settings.ghostModeEnabled) strings.tapToPauseGhost else strings.tapToDisconnect
        TunnelStatus.GHOST_STANDBY -> strings.tapToResumeGhost
        TunnelStatus.CONNECTING, TunnelStatus.WAITING_FOR_NETWORK -> strings.tapToDisconnect
        else -> strings.tapToConnect
    }

    val cfProxyGroups = remember(settings.cfCachedProxyGroupsJson) {
        settings.parsedCfProxyGroups()
    }
    val selectedRegionItem = remember(settings.egressRegion, settings.psiphonCloudflareEnabled, settings.cfSelectedCountry) {
        val code = if (settings.psiphonCloudflareEnabled) {
            settings.cfSelectedCountry.trim()
        } else {
            settings.egressRegion
        }
        EgressRegions.findByCode(code)
    }

    val scrollState = rememberScrollState()

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Top Status Row: Status Pill (flexible, ellipsizes if long) + Session Timer (fixed, NEVER wraps!)
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .padding(end = 10.dp),
                        shape = RoundedCornerShape(50),
                        color = cs.surfaceContainer.copy(alpha = 0.90f),
                        border = BorderStroke(1.dp, activeAccent.copy(alpha = 0.48f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(activeAccent),
                            )
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelLarge,
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(50),
                        color = cs.surfaceContainer.copy(alpha = 0.90f),
                        border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.42f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = PhoenixIcons.Timer,
                                contentDescription = strings.sessionTimeLabel,
                                tint = cs.primary,
                                modifier = Modifier.size(15.dp),
                            )
                            Text(
                                text = NetworkUtils.formatDuration(elapsedSeconds),
                                fontFamily = MonoFontFamily,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.onSurface,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }

                // Active Mode Tags in a wrapping FlowRow so chips NEVER collide with Status or Timer
                val hasModeChips = settings.autoModeEnabled ||
                    settings.dnsHunterAutoResolveEnabled ||
                    settings.psiphonInPsiphonEnabled ||
                    settings.psiphonCloudflareEnabled ||
                    settings.multiConnectionEnabled ||
                    settings.dpiEvasionMode != DpiEvasionMode.OFF
                if (hasModeChips) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (settings.autoModeEnabled) {
                            StatusModeChip(
                                icon = PhoenixIcons.AutoAwesome,
                                text = strings.autoModeBadge,
                                tint = cs.primary,
                                contentDescription = strings.autoModeTitle,
                            )
                        }
                        if (settings.dnsHunterAutoResolveEnabled) {
                            StatusModeChip(
                                icon = PhoenixIcons.Dns,
                                text = strings.dnsHunterBadge,
                                tint = cs.tertiary,
                                contentDescription = strings.dnsHunterHomeTitle,
                            )
                        }
                        if (settings.isMtprotoDirectMode) {
                            StatusModeChip(
                                icon = PhoenixIcons.Bolt,
                                text = strings.mtprotoDirectBadge,
                                tint = cs.secondary,
                                contentDescription = strings.mtprotoModeDirect,
                            )
                        }
                        if (settings.psiphonInPsiphonEnabled) {
                            StatusModeChip(
                                icon = PhoenixIcons.DoubleHop,
                                text = strings.psiphonInPsiphonBadge,
                                tint = cs.secondary,
                                contentDescription = strings.psiphonInPsiphonTitle,
                            )
                        }
                        if (settings.psiphonCloudflareEnabled) {
                            StatusModeChip(
                                icon = PhoenixIcons.DoubleHop,
                                text = strings.psiphonCloudflareBadge,
                                tint = cs.tertiary,
                                contentDescription = strings.psiphonCloudflareTitle,
                            )
                        }
                        if (settings.multiConnectionEnabled) {
                            StatusModeChip(
                                icon = PhoenixIcons.Bolt,
                                text = "${settings.multiConnectionCount}x",
                                tint = cs.primary,
                                contentDescription = null,
                            )
                        }
                        if (settings.dpiEvasionMode != DpiEvasionMode.OFF) {
                            val dpiLabel = when (settings.dpiEvasionMode) {
                                DpiEvasionMode.STEALTH -> "STEALTH ${settings.dpiFragmentSize}B"
                                DpiEvasionMode.FRAGMENT -> "FRAG ${settings.dpiFragmentSize}B"
                                DpiEvasionMode.ANF -> "ANF"
                                DpiEvasionMode.TSFI -> "TSFI"
                                DpiEvasionMode.ANF_TSFI -> "ANF+TSFI"
                                DpiEvasionMode.OFF -> ""
                            }
                            if (dpiLabel.isNotEmpty()) {
                                StatusModeChip(
                                    icon = PhoenixIcons.Shield,
                                    text = dpiLabel,
                                    tint = cs.tertiary,
                                    contentDescription = null,
                                )
                            }
                        }
                    }
                }
            }

            // Atmospheric Hero Phoenix Connect Orb
            PhoenixConnectOrb(
                status = telemetry.status,
                accentColor = activeAccent,
                secondaryGlow = cs.secondary,
                actionHint = orbActionHint,
                connectedRegionCode = telemetry.connectedRegion,
                hop1RegionCode = telemetry.hop1Region,
                language = settings.language,
                onClick = onToggleConnection,
            )

            // Live step-by-step connection stage indicator right below the Connect button
            AnimatedVisibility(visible = connectionStage !is ConnectionStage.Idle) {
                ConnectionStageBanner(
                    stage = connectionStage,
                    language = settings.language,
                    accentColor = activeAccent,
                    isDoubleHopEnabled = settings.isDoubleHopActive,
                    isPsiphonInPsiphon = settings.psiphonInPsiphonEnabled,
                )
            }

            // Active Tunnel Controls: Kill Server + Reconnect (visible whenever server is running or in Ghost Standby)
            AnimatedVisibility(visible = isActiveOrBusy) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalButton(
                        onClick = onReconnect,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("reconnect_button"),
                        shape = RoundedCornerShape(50),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = strings.reconnect,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = strings.reconnect,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    OutlinedButton(
                        onClick = { showKillServerConfirmDialog = true },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("kill_server_button"),
                        shape = RoundedCornerShape(50),
                        border = BorderStroke(1.2.dp, cs.error.copy(alpha = 0.7f)),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = cs.errorContainer.copy(alpha = 0.35f),
                            contentColor = cs.error,
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.PowerOff,
                            contentDescription = strings.killServerBtn,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = strings.killServerBtn,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // Error banner
            AnimatedVisibility(visible = !telemetry.lastError.isNullOrBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = cs.errorContainer,
                    border = BorderStroke(1.dp, cs.error.copy(alpha = 0.45f)),
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.ErrorOutline,
                            contentDescription = strings.statusError,
                            tint = cs.error,
                        )
                        Text(
                            text = telemetry.lastError.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onErrorContainer,
                        )
                    }
                }
            }

            // Missing bootstrap banner (if user cleared everything)
            AnimatedVisibility(visible = !bootstrapStatus.isReady) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("bootstrap_missing_banner")
                        .clip(MaterialTheme.shapes.medium)
                        .clickable { onOpenSettingsTab() },
                    shape = MaterialTheme.shapes.medium,
                    color = cs.secondaryContainer.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, cs.secondary.copy(alpha = 0.5f)),
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.ErrorOutline,
                            contentDescription = strings.bootstrapMissingTitle,
                            tint = cs.secondary,
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = strings.bootstrapMissingTitle,
                                style = MaterialTheme.typography.titleSmall,
                                color = cs.onSurface,
                            )
                            Text(
                                text = strings.bootstrapMissingDesc,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = strings.navSettings,
                            tint = cs.secondary,
                        )
                    }
                }
            }

            // 1. Primary Country / Egress Region Selector Card — directly under the Connect button
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("region_selector_card")
                    .clip(MaterialTheme.shapes.large)
                    .clickable { showRegionSheet = true },
                shape = MaterialTheme.shapes.large,
                color = cs.surfaceContainer,
                border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.38f)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(cs.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = selectedRegionItem.flag,
                            fontSize = 23.sp,
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = strings.egressRegionTitle,
                            style = MaterialTheme.typography.labelMedium,
                            color = cs.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(2.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = selectedRegionItem.displayName(settings.language),
                                style = MaterialTheme.typography.titleMedium,
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (selectedRegionItem.code.isBlank()) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = cs.primary.copy(alpha = 0.14f),
                                ) {
                                    Text(
                                        text = "AUTO",
                                        fontFamily = MonoFontFamily,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = cs.primary,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        if (settings.psiphonCloudflareEnabled && settings.cfSelectedProxyIp.isNotBlank()) {
                            Text(
                                text = "ProxyIP: ${settings.cfSelectedProxyIp}",
                                fontFamily = MonoFontFamily,
                                fontSize = 11.sp,
                                color = cs.tertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else if (telemetry.connectedRegion.isNotBlank() && telemetry.status == TunnelStatus.CONNECTED) {
                            val liveItem = EgressRegions.findByCode(telemetry.connectedRegion)
                            Text(
                                text = "${liveItem.flag} ${liveItem.displayName(settings.language)}" +
                                    if (telemetry.clientAddress.isNotBlank()) " • ${telemetry.clientAddress}" else "",
                                fontFamily = MonoFontFamily,
                                fontSize = 11.sp,
                                color = cs.tertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else if (settings.egressRegion.isBlank() && settings.lastConnectedRegion.isNotBlank()) {
                            val lastItem = EgressRegions.findByCode(settings.lastConnectedRegion)
                            Text(
                                text = "${lastItem.flag} ${lastItem.displayName(settings.language)}",
                                fontFamily = MonoFontFamily,
                                fontSize = 11.sp,
                                color = cs.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = strings.selectRegionTitle,
                        tint = cs.onSurfaceVariant,
                    )
                }
            }

            // 2. Auto Mode Card (Default ON)
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("auto_mode_card")
                    .clip(MaterialTheme.shapes.large)
                    .clickable { requestToggleAutoMode(!settings.autoModeEnabled) },
                shape = MaterialTheme.shapes.large,
                color = cs.surfaceContainer,
                border = BorderStroke(
                    1.dp,
                    if (settings.autoModeEnabled) cs.primary.copy(alpha = 0.48f) else cs.outline.copy(alpha = 0.38f),
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (settings.autoModeEnabled) cs.primaryContainer else cs.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.AutoAwesome,
                            contentDescription = strings.autoModeTitle,
                            tint = if (settings.autoModeEnabled) cs.onPrimaryContainer else cs.onSurfaceVariant,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = strings.autoModeTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = cs.onSurface,
                        )
                        Text(
                            text = if (settings.autoModeEnabled) strings.autoModeSubtitleOn else strings.autoModeSubtitleOff,
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = strings.autoModeWaitHint,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontWeight = FontWeight.Bold,
                                fontStyle = FontStyle.Italic,
                            ),
                            color = cs.primary,
                            modifier = Modifier.testTag("auto_mode_wait_hint"),
                        )
                    }
                    Switch(
                        checked = settings.autoModeEnabled,
                        onCheckedChange = requestToggleAutoMode,
                        modifier = Modifier.testTag("auto_mode_switch"),
                    )
                }
            }

            // 2B. DNS Hunter Mode Toggle Card + Settings Gear Shortcut (directly below Auto Mode)
            val activeDnsList = remember(settings.customDnsEnabled, settings.customDnsServers) {
                if (settings.customDnsEnabled) settings.parsedCustomDnsServers() else emptyList()
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("dns_hunter_home_card")
                    .clip(MaterialTheme.shapes.large)
                    .clickable { onToggleDnsHunter(!settings.dnsHunterAutoResolveEnabled) },
                shape = MaterialTheme.shapes.large,
                color = cs.surfaceContainer,
                border = BorderStroke(
                    1.dp,
                    if (settings.dnsHunterAutoResolveEnabled) cs.tertiary.copy(alpha = 0.52f) else cs.outline.copy(alpha = 0.38f),
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (settings.dnsHunterAutoResolveEnabled) cs.tertiaryContainer else cs.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.Dns,
                            contentDescription = strings.dnsHunterHomeTitle,
                            tint = if (settings.dnsHunterAutoResolveEnabled) cs.onTertiaryContainer else cs.onSurfaceVariant,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = strings.dnsHunterHomeTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = cs.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (settings.dnsHunterAutoResolveEnabled) {
                                strings.dnsHunterHomeSubtitleOn
                            } else {
                                strings.dnsHunterHomeSubtitleOff
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (activeDnsList.isNotEmpty()) {
                            Text(
                                text = "DNS: ${activeDnsList.take(2).joinToString(" • ")}",
                                fontFamily = MonoFontFamily,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.tertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    IconButton(
                        onClick = onOpenDnsHunterSettings,
                        modifier = Modifier.testTag("dns_hunter_settings_gear_button"),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = cs.surfaceContainerHigh,
                            border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.42f)),
                        ) {
                            Box(
                                modifier = Modifier.size(36.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = PhoenixIcons.Settings,
                                    contentDescription = strings.dnsHunterSettingsDesc,
                                    tint = cs.tertiary,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }
                    }
                    Switch(
                        checked = settings.dnsHunterAutoResolveEnabled,
                        onCheckedChange = onToggleDnsHunter,
                        modifier = Modifier.testTag("dns_hunter_home_switch"),
                    )
                }
            }

            // 3. Psiphon-in-Psiphon (Double-Hop Country Lock) Card — directly under Auto Mode
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("psiphon_in_psiphon_card")
                    .clip(MaterialTheme.shapes.large)
                    .clickable { onTogglePsiphonInPsiphon(!settings.psiphonInPsiphonEnabled) },
                shape = MaterialTheme.shapes.large,
                color = cs.surfaceContainer,
                border = BorderStroke(
                    1.dp,
                    if (settings.psiphonInPsiphonEnabled) cs.secondary.copy(alpha = 0.50f) else cs.outline.copy(alpha = 0.38f),
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (settings.psiphonInPsiphonEnabled) cs.secondaryContainer else cs.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.DoubleHop,
                            contentDescription = strings.psiphonInPsiphonTitle,
                            tint = if (settings.psiphonInPsiphonEnabled) cs.onSecondaryContainer else cs.onSurfaceVariant,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = strings.psiphonInPsiphonTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (settings.psiphonInPsiphonEnabled) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = cs.secondaryContainer,
                                ) {
                                    Text(
                                        text = strings.psiphonInPsiphonBadge,
                                        fontFamily = MonoFontFamily,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 10.sp,
                                        color = cs.onSecondaryContainer,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                    )
                                }
                            }
                        }
                        Text(
                            text = if (settings.psiphonInPsiphonEnabled) {
                                strings.psiphonInPsiphonSubtitleOn
                            } else {
                                strings.psiphonInPsiphonSubtitleOff
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Switch(
                        checked = settings.psiphonInPsiphonEnabled,
                        onCheckedChange = onTogglePsiphonInPsiphon,
                        modifier = Modifier.testTag("psiphon_in_psiphon_switch"),
                    )
                }
            }

            // Real Delay Interactive Card
            RealDelayDashboardCard(
                realDelayState = realDelayState,
                targetHost = settings.realDelayHost,
                isCoreAlive = isCoreAlive,
                onTestRealDelay = onTestRealDelay,
            )

            // Glass-Layered Live Traffic Card + Glowing Sparkline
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
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        TrafficMetricBlock(
                            icon = PhoenixIcons.ArrowDownward,
                            label = strings.downloadLabel,
                            speed = NetworkUtils.formatSpeed(telemetry.speedDownBps),
                            total = NetworkUtils.formatBytes(telemetry.bytesReceived),
                            accent = cs.tertiary,
                            modifier = Modifier.weight(1f),
                        )
                        TrafficMetricBlock(
                            icon = PhoenixIcons.ArrowUpward,
                            label = strings.uploadLabel,
                            speed = NetworkUtils.formatSpeed(telemetry.speedUpBps),
                            total = NetworkUtils.formatBytes(telemetry.bytesSent),
                            accent = cs.primary,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    ThroughputSparkline(
                        samples = telemetry.speedHistory,
                        lineColor = activeAccent,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp),
                    )
                }
            }

            // Collapsible Advanced Routing & Tunnel Modes (Psiphon+CloudFlare & MUX)
            var showAdvancedModes by remember {
                mutableStateOf(settings.psiphonCloudflareEnabled)
            }
            val advancedModesTitle = when (settings.language) {
                AppLanguage.FA -> "حالت‌های پیشرفته تونل و مسیریابی"
                AppLanguage.ZH -> "高级隧道与路由模式"
                AppLanguage.RU -> "Расширенные режимы туннеля"
                AppLanguage.EN -> "Advanced Tunnel Modes"
            }
            val activeModesSummary = buildList {
                if (settings.psiphonCloudflareEnabled) add(strings.psiphonCloudflareBadge)
                if (settings.muxEnabled) add("${strings.muxBadge} ${settings.muxConcurrency}x")
            }.joinToString(" • ").ifBlank {
                when (settings.language) {
                    AppLanguage.FA -> "استاندارد"
                    AppLanguage.ZH -> "标准"
                    AppLanguage.RU -> "Стандартный"
                    AppLanguage.EN -> "Standard"
                }
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = cs.surfaceContainer,
                border = BorderStroke(
                    1.dp,
                    if (settings.psiphonCloudflareEnabled) cs.tertiary.copy(alpha = 0.45f) else cs.outline.copy(alpha = 0.36f),
                ),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("advanced_modes_toggle")
                            .clickable { showAdvancedModes = !showAdvancedModes }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(cs.surfaceContainerHigh),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = PhoenixIcons.Tune,
                                contentDescription = advancedModesTitle,
                                tint = cs.primary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = advancedModesTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = activeModesSummary,
                                fontFamily = MonoFontFamily,
                                fontSize = 11.sp,
                                color = if (settings.psiphonCloudflareEnabled) cs.tertiary else cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(
                            imageVector = if (showAdvancedModes) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                            contentDescription = advancedModesTitle,
                            tint = cs.onSurfaceVariant,
                        )
                    }

                    AnimatedVisibility(visible = showAdvancedModes) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            HorizontalDivider(color = cs.outline.copy(alpha = 0.25f))

                            // Psiphon + CloudFlare (Distinct Cloud Icon)
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("psiphon_cloudflare_card")
                                    .clip(MaterialTheme.shapes.medium)
                                    .clickable { onTogglePsiphonCloudflare(!settings.psiphonCloudflareEnabled) },
                                shape = MaterialTheme.shapes.medium,
                                color = cs.surfaceContainerHigh.copy(alpha = 0.65f),
                                border = BorderStroke(
                                    1.dp,
                                    if (settings.psiphonCloudflareEnabled) cs.tertiary.copy(alpha = 0.50f) else cs.outline.copy(alpha = 0.24f),
                                ),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(38.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(if (settings.psiphonCloudflareEnabled) cs.tertiaryContainer else cs.surfaceContainer),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.CloudUpload,
                                            contentDescription = strings.psiphonCloudflareTitle,
                                            tint = if (settings.psiphonCloudflareEnabled) cs.onTertiaryContainer else cs.onSurfaceVariant,
                                            modifier = Modifier.size(19.dp),
                                        )
                                    }
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = strings.psiphonCloudflareTitle,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = cs.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            if (settings.psiphonCloudflareEnabled) {
                                                Surface(
                                                    shape = RoundedCornerShape(50),
                                                    color = cs.tertiaryContainer,
                                                ) {
                                                    Text(
                                                        text = strings.psiphonCloudflareBadge,
                                                        fontFamily = MonoFontFamily,
                                                        fontWeight = FontWeight.Bold,
                                                        fontSize = 10.sp,
                                                        color = cs.onTertiaryContainer,
                                                        maxLines = 1,
                                                        softWrap = false,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            text = if (settings.psiphonCloudflareEnabled) {
                                                strings.psiphonCloudflareSubtitleOn
                                            } else {
                                                strings.psiphonCloudflareSubtitleOff
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Switch(
                                        checked = settings.psiphonCloudflareEnabled,
                                        onCheckedChange = onTogglePsiphonCloudflare,
                                        modifier = Modifier.testTag("psiphon_cloudflare_switch"),
                                    )
                                }
                            }

                            // MUX (Multiplexing)
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("mux_card")
                                    .clip(MaterialTheme.shapes.medium)
                                    .clickable { onToggleMux(!settings.muxEnabled) },
                                shape = MaterialTheme.shapes.medium,
                                color = cs.surfaceContainerHigh.copy(alpha = 0.65f),
                                border = BorderStroke(
                                    1.dp,
                                    if (settings.muxEnabled) cs.primary.copy(alpha = 0.45f) else cs.outline.copy(alpha = 0.24f),
                                ),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(38.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(if (settings.muxEnabled) cs.primaryContainer else cs.surfaceContainer),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.Hub,
                                            contentDescription = strings.muxTitle,
                                            tint = if (settings.muxEnabled) cs.onPrimaryContainer else cs.onSurfaceVariant,
                                            modifier = Modifier.size(19.dp),
                                        )
                                    }
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = strings.muxTitle,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = cs.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            if (settings.muxEnabled) {
                                                Surface(
                                                    shape = RoundedCornerShape(50),
                                                    color = cs.primaryContainer,
                                                ) {
                                                    Text(
                                                        text = "${strings.muxBadge} ${settings.muxConcurrency}x",
                                                        fontFamily = MonoFontFamily,
                                                        fontWeight = FontWeight.Bold,
                                                        fontSize = 10.sp,
                                                        color = cs.onPrimaryContainer,
                                                        maxLines = 1,
                                                        softWrap = false,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            text = if (settings.muxEnabled) strings.muxSubtitleOn else strings.muxSubtitleOff,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Switch(
                                        checked = settings.muxEnabled,
                                        onCheckedChange = onToggleMux,
                                        modifier = Modifier.testTag("mux_switch"),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Quick Feature Status Tiles (Per-App + Settings/Fronting/Multi-Conn)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val perAppLabel = when (settings.perAppMode) {
                    PerAppMode.ALL_APPS -> strings.perAppSummaryAll
                    PerAppMode.PROXY_SELECTED -> String.format(strings.perAppSummaryProxy, settings.selectedPackages.size)
                    PerAppMode.BYPASS_SELECTED -> String.format(strings.perAppSummaryBypass, settings.selectedPackages.size)
                }

                QuickStatusPillCard(
                    icon = PhoenixIcons.Apps,
                    title = strings.navApps,
                    value = perAppLabel,
                    highlighted = settings.perAppMode != PerAppMode.ALL_APPS,
                    onClick = onOpenAppsTab,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("quick_per_app_card"),
                )

                val settingsSummary = when {
                    settings.autoModeEnabled -> "Auto Mode"
                    settings.multiConnectionEnabled -> String.format(strings.multiConnActiveBadge, settings.multiConnectionCount)
                    settings.domainFrontingEnabled && settings.ipFrontingEnabled -> "Domain + IP"
                    settings.domainFrontingEnabled -> "Domain Fronting"
                    settings.ipFrontingEnabled -> "IP Fronting"
                    settings.lanProxyEnabled -> "LAN :${settings.localSocksPort}"
                    settings.upstreamProxyEnabled -> settings.upstreamProtocol.label
                    else -> strings.localOnlyMode
                }

                QuickStatusPillCard(
                    icon = when {
                        settings.autoModeEnabled -> PhoenixIcons.AutoAwesome
                        settings.multiConnectionEnabled -> PhoenixIcons.Bolt
                        else -> PhoenixIcons.Settings
                    },
                    title = strings.navSettings,
                    value = settingsSummary,
                    highlighted = settings.autoModeEnabled ||
                        settings.multiConnectionEnabled ||
                        settings.lanProxyEnabled ||
                        settings.upstreamProxyEnabled ||
                        settings.domainFrontingEnabled ||
                        settings.ipFrontingEnabled,
                    onClick = onOpenSettingsTab,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("quick_settings_card"),
                )
            }

            // Local Proxy Endpoints Card (SOCKS5 + HTTP)
            val socksPort = telemetry.activeSocksPort.takeIf { it > 0 } ?: settings.localSocksPort
            val httpPort = telemetry.activeHttpPort.takeIf { it > 0 } ?: settings.localHttpPort
            val bindHost = if (settings.lanProxyEnabled) lanIp else "127.0.0.1"
            val socksUri = "socks5://$bindHost:$socksPort"
            val httpUri = "http://$bindHost:$httpPort"

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = cs.surfaceContainer,
                border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.4f)),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = PhoenixIcons.Shield,
                                contentDescription = null,
                                tint = cs.primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = strings.localEndpointsTitle,
                                style = MaterialTheme.typography.titleSmall,
                                color = cs.onSurface,
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (settings.lanProxyEnabled) cs.tertiaryContainer else cs.surfaceContainerHigh,
                        ) {
                            Text(
                                text = if (settings.lanProxyEnabled) "LAN" else "LOCAL",
                                fontFamily = MonoFontFamily,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (settings.lanProxyEnabled) cs.onTertiaryContainer else cs.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }

                    EndpointCopyRow(
                        protocol = "SOCKS5",
                        uri = socksUri,
                        copyDesc = strings.copy,
                        onCopy = { onCopyText(socksUri) },
                    )
                    HorizontalDivider(color = cs.outline.copy(alpha = 0.28f))
                    EndpointCopyRow(
                        protocol = "HTTP",
                        uri = httpUri,
                        copyDesc = strings.copy,
                        onCopy = { onCopyText(httpUri) },
                    )

                    if (settings.upstreamProxyEnabled && settings.upstreamHost.isNotBlank()) {
                        HorizontalDivider(color = cs.outline.copy(alpha = 0.28f))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = PhoenixIcons.Hub,
                                contentDescription = null,
                                tint = cs.secondary,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "${strings.upstreamActiveBadge}: ${settings.buildUpstreamDisplayUrl(maskPassword = true)}",
                                fontFamily = MonoFontFamily,
                                fontSize = 11.sp,
                                color = cs.secondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
        }
    }

    if (showRegionSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val combinedRegions = remember(telemetry.availableRegions, countryRaceState.resultsByRegion) {
            val baseCodes = EgressRegions.defaultList.map { it.code }.toSet()
            val excludedCodes = setOf("IL", "IR")
            val extra = telemetry.availableRegions
                .filter {
                    val up = it.trim().uppercase()
                    up.isNotBlank() && up !in baseCodes && up !in excludedCodes
                }
                .map { EgressRegions.findByCode(it) }
            val all = EgressRegions.defaultList + extra
            val results = countryRaceState.resultsByRegion
            if (results.isEmpty()) {
                all
            } else {
                val autoItem = all.filter { it.code.isBlank() }
                val countriesSorted = all.filter { it.code.isNotBlank() }.sortedWith(
                    compareBy<EgressRegionItem> { item ->
                        val p = results[item.code.uppercase()]
                        when {
                            p == null -> 1
                            p.reachable -> 0
                            else -> 2
                        }
                    }.thenBy { item ->
                        val p = results[item.code.uppercase()]
                        if (p != null && p.reachable) p.latencyMs else Long.MAX_VALUE
                    },
                )
                autoItem + countriesSorted
            }
        }
        val showCfProxyCountryList = settings.psiphonCloudflareEnabled && cfProxyGroups.isNotEmpty()

        ModalBottomSheet(
            onDismissRequest = { showRegionSheet = false },
            sheetState = sheetState,
            containerColor = cs.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = PhoenixIcons.Public,
                        contentDescription = null,
                        tint = if (showCfProxyCountryList) cs.tertiary else cs.primary,
                    )
                    Text(
                        text = if (showCfProxyCountryList) {
                            String.format(
                                strings.cfProxyCountriesTitle,
                                cfProxyGroups.size,
                                cfProxyGroups.sumOf { it.proxies.size },
                            )
                        } else {
                            strings.selectRegionTitle
                        },
                        style = MaterialTheme.typography.titleLarge,
                        color = cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (!showCfProxyCountryList) {
                        FilledTonalButton(
                            onClick = onTestAllCountries,
                            enabled = !countryRaceState.isTesting,
                            shape = RoundedCornerShape(50),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier.testTag("test_all_countries_button"),
                        ) {
                            if (countryRaceState.isTesting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = cs.primary,
                                )
                                Spacer(Modifier.width(6.dp))
                                val progressText = if (countryRaceState.totalServersCount > 0) {
                                    String.format(
                                        strings.testingCountriesProgress,
                                        countryRaceState.testedServersCount,
                                        countryRaceState.totalServersCount,
                                    )
                                } else {
                                    String.format(
                                        strings.testingCountriesProgress,
                                        countryRaceState.completedCount,
                                        countryRaceState.totalCount.coerceAtLeast(1),
                                    )
                                }
                                Text(
                                    text = progressText,
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            } else {
                                Icon(
                                    imageVector = PhoenixIcons.Bolt,
                                    contentDescription = strings.testAllCountriesBtn,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = strings.testAllCountriesBtn,
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = strings.autoRegionHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
                if (!showCfProxyCountryList && countryRaceState.isTesting &&
                    (countryRaceState.totalServersCount > 0 || countryRaceState.totalCount > 0)
                ) {
                    val progressFraction = if (countryRaceState.totalServersCount > 0) {
                        (countryRaceState.testedServersCount.toFloat() / countryRaceState.totalServersCount.toFloat()).coerceIn(0f, 1f)
                    } else {
                        (countryRaceState.completedCount.toFloat() / countryRaceState.totalCount.toFloat()).coerceIn(0f, 1f)
                    }
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { progressFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(50)),
                        color = cs.primary,
                        trackColor = cs.primary.copy(alpha = 0.18f),
                    )
                }
                Spacer(Modifier.height(12.dp))

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(400.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    if (showCfProxyCountryList) {
                        item(key = "CF_MIXED_ALL") {
                            val isMixedSelected = settings.cfSelectedCountry.isBlank()
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.medium)
                                    .clickable {
                                        showRegionSheet = false
                                        if (!isMixedSelected) {
                                            pendingCountryChange = PendingCountryChange(
                                                displayName = strings.cfProxyMixedAll,
                                                flag = "\uD83C\uDF10",
                                                isCfCountry = true,
                                                targetCode = "",
                                            )
                                        }
                                    },
                                shape = MaterialTheme.shapes.medium,
                                color = if (isMixedSelected) cs.tertiaryContainer else cs.surfaceContainer,
                                border = BorderStroke(
                                    1.dp,
                                    if (isMixedSelected) cs.tertiary else cs.outline.copy(alpha = 0.35f),
                                ),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(42.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(if (isMixedSelected) cs.tertiary.copy(alpha = 0.22f) else cs.surfaceContainerHigh),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(text = "\uD83C\uDF10", fontSize = 22.sp)
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = strings.cfProxyMixedAll,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = if (isMixedSelected) cs.onTertiaryContainer else cs.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "${cfProxyGroups.sumOf { it.proxies.size }} ProxyIPs • CloudFlare",
                                            fontFamily = MonoFontFamily,
                                            fontSize = 11.sp,
                                            color = if (isMixedSelected) cs.tertiary else cs.onSurfaceVariant,
                                        )
                                    }
                                    if (isMixedSelected) {
                                        Icon(
                                            imageVector = Icons.Rounded.CheckCircle,
                                            contentDescription = null,
                                            tint = cs.tertiary,
                                        )
                                    }
                                }
                            }
                        }
                        items(cfProxyGroups, key = { "CF_${it.regionCode}_${it.countryLabel}" }) { group ->
                            val code = group.regionCode
                            val regionItem = EgressRegions.findByCode(code.ifBlank { group.countryLabel })
                            val fullName = regionItem.displayName(settings.language)
                            val secondaryName = regionItem.nameEn.takeIf { !it.equals(fullName, ignoreCase = true) }
                            val flag = if (code.length == 2) EgressRegions.flagForCode(code) else regionItem.flag
                            val keyToStore = code.ifBlank { group.countryLabel }
                            val isSelected = settings.cfSelectedCountry.equals(keyToStore, ignoreCase = true) ||
                                settings.cfSelectedCountry.equals(group.countryLabel, ignoreCase = true)
                            val bestPing = group.bestPingMs()
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.medium)
                                    .clickable {
                                        showRegionSheet = false
                                        if (!isSelected) {
                                            pendingCountryChange = PendingCountryChange(
                                                displayName = fullName,
                                                flag = flag,
                                                isCfCountry = true,
                                                targetCode = keyToStore,
                                            )
                                        }
                                    },
                                shape = MaterialTheme.shapes.medium,
                                color = if (isSelected) cs.tertiaryContainer else cs.surfaceContainer,
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) cs.tertiary else cs.outline.copy(alpha = 0.35f),
                                ),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(42.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(if (isSelected) cs.tertiary.copy(alpha = 0.22f) else cs.surfaceContainerHigh),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(text = flag, fontSize = 22.sp)
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = fullName,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = if (isSelected) cs.onTertiaryContainer else cs.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = buildString {
                                                if (!secondaryName.isNullOrBlank()) append(secondaryName).append(" • ")
                                                append("${group.proxies.size} ProxyIP")
                                                if (bestPing != null) append(" • ${bestPing}ms")
                                            },
                                            fontFamily = MonoFontFamily,
                                            fontSize = 11.sp,
                                            color = if (isSelected) cs.tertiary else cs.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (isSelected) {
                                        Icon(
                                            imageVector = Icons.Rounded.CheckCircle,
                                            contentDescription = null,
                                            tint = cs.tertiary,
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        items(combinedRegions, key = { it.code.ifBlank { "AUTO" } }) { item: EgressRegionItem ->
                            val isSelected = item.code.equals(settings.egressRegion, ignoreCase = true)
                            val primaryName = item.displayName(settings.language)
                            val probeResult = item.code.takeIf { it.isNotBlank() }?.let {
                                countryRaceState.resultsByRegion[it.uppercase()]
                            }
                            val subtitleLine = when {
                                item.code.isBlank() -> item.nameEn.takeIf { !it.equals(primaryName, ignoreCase = true) }.orEmpty()
                                settings.language == AppLanguage.EN -> ""
                                else -> item.nameEn.takeIf { !it.equals(primaryName, ignoreCase = true) }.orEmpty()
                            }
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.medium)
                                    .clickable {
                                        showRegionSheet = false
                                        if (!isSelected) {
                                            pendingCountryChange = PendingCountryChange(
                                                displayName = primaryName,
                                                flag = item.flag,
                                                isCfCountry = false,
                                                targetCode = item.code,
                                            )
                                        }
                                    },
                                shape = MaterialTheme.shapes.medium,
                                color = if (isSelected) cs.primaryContainer else cs.surfaceContainer,
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) cs.primary else cs.outline.copy(alpha = 0.35f),
                                ),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(42.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(if (isSelected) cs.primary.copy(alpha = 0.22f) else cs.surfaceContainerHigh),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = item.flag,
                                            fontSize = 22.sp,
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = primaryName,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = if (isSelected) cs.onPrimaryContainer else cs.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (subtitleLine.isNotBlank()) {
                                            Text(
                                                text = subtitleLine,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (isSelected) cs.primary else cs.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    if (item.code.isNotBlank()) {
                                        val isThisCountryTesting = countryRaceState.isTesting && (
                                            countryRaceState.targetRegionCode.equals(item.code, ignoreCase = true) ||
                                                (countryRaceState.targetRegionCode.isBlank() && probeResult == null)
                                            )
                                        when {
                                            isThisCountryTesting -> {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(16.dp),
                                                    strokeWidth = 2.dp,
                                                    color = cs.primary,
                                                )
                                            }
                                            probeResult != null && probeResult.reachable -> {
                                                val badgeLabel = if (probeResult.serverCount > 0) {
                                                    "${probeResult.latencyMs}ms • ${probeResult.reachableServerCount}/${probeResult.serverCount}"
                                                } else {
                                                    "${probeResult.latencyMs}ms"
                                                }
                                                Surface(
                                                    shape = RoundedCornerShape(8.dp),
                                                    color = cs.tertiary.copy(alpha = 0.16f),
                                                    border = BorderStroke(0.8.dp, cs.tertiary.copy(alpha = 0.42f)),
                                                ) {
                                                    Text(
                                                        text = badgeLabel,
                                                        fontFamily = MonoFontFamily,
                                                        fontSize = 10.5.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = cs.tertiary,
                                                        maxLines = 1,
                                                        softWrap = false,
                                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                                    )
                                                }
                                            }
                                            probeResult != null && !probeResult.reachable -> {
                                                val blockedLabel = if (probeResult.serverCount > 0) {
                                                    "${strings.countryUnreachableLabel} 0/${probeResult.serverCount}"
                                                } else {
                                                    strings.countryUnreachableLabel
                                                }
                                                Surface(
                                                    shape = RoundedCornerShape(8.dp),
                                                    color = cs.error.copy(alpha = 0.12f),
                                                    border = BorderStroke(0.8.dp, cs.error.copy(alpha = 0.35f)),
                                                ) {
                                                    Text(
                                                        text = blockedLabel,
                                                        fontFamily = MonoFontFamily,
                                                        fontSize = 10.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = cs.error,
                                                        maxLines = 1,
                                                        softWrap = false,
                                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                                    )
                                                }
                                            }
                                        }
                                        IconButton(
                                            onClick = { onTestCountryServers(item.code) },
                                            enabled = !countryRaceState.isTesting,
                                            modifier = Modifier.testTag("test_country_servers_${item.code.lowercase()}"),
                                        ) {
                                            Icon(
                                                imageVector = PhoenixIcons.Bolt,
                                                contentDescription = strings.testCountryServersDesc,
                                                tint = if (!countryRaceState.isTesting) cs.primary else cs.onSurfaceVariant.copy(alpha = 0.4f),
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                    if (isSelected) {
                                        Icon(
                                            imageVector = Icons.Rounded.CheckCircle,
                                            contentDescription = null,
                                            tint = cs.primary,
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

    if (showKillServerConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showKillServerConfirmDialog = false },
            icon = {
                Icon(
                    imageVector = PhoenixIcons.PowerOff,
                    contentDescription = strings.killServerConfirmTitle,
                    tint = cs.error,
                )
            },
            title = {
                Text(
                    text = strings.killServerConfirmTitle,
                    style = MaterialTheme.typography.titleLarge,
                    color = cs.onSurface,
                )
            },
            text = {
                Text(
                    text = strings.killServerConfirmMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showKillServerConfirmDialog = false
                        onKillServer()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = cs.error,
                        contentColor = cs.onError,
                    ),
                    modifier = Modifier.testTag("confirm_kill_server_button"),
                ) {
                    Text(strings.killServerConfirmBtn)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showKillServerConfirmDialog = false },
                    modifier = Modifier.testTag("cancel_kill_server_button"),
                ) {
                    Text(strings.cancel)
                }
            },
        )
    }

    if (showDisableAutoModeConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showDisableAutoModeConfirmDialog = false },
            icon = {
                Icon(
                    imageVector = PhoenixIcons.AutoAwesome,
                    contentDescription = strings.confirmDisableAutoModeTitle,
                    tint = cs.primary,
                )
            },
            title = {
                Text(
                    text = strings.confirmDisableAutoModeTitle,
                    style = MaterialTheme.typography.titleLarge,
                    color = cs.onSurface,
                )
            },
            text = {
                Text(
                    text = strings.confirmDisableAutoModeMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDisableAutoModeConfirmDialog = false
                        onToggleAutoMode(false)
                    },
                    modifier = Modifier.testTag("confirm_disable_auto_mode_button"),
                ) {
                    Text(strings.confirmActionBtn)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDisableAutoModeConfirmDialog = false },
                    modifier = Modifier.testTag("cancel_disable_auto_mode_button"),
                ) {
                    Text(strings.cancel)
                }
            },
        )
    }

    val pendingCountry = pendingCountryChange
    if (pendingCountry != null) {
        AlertDialog(
            onDismissRequest = { pendingCountryChange = null },
            icon = {
                Text(
                    text = pendingCountry.flag,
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
                    text = String.format(strings.confirmChangeCountryMessage, pendingCountry.displayName),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val choice = pendingCountry
                        pendingCountryChange = null
                        if (choice.isCfCountry) {
                            onSelectCfCountry(choice.targetCode, "")
                        } else {
                            onSelectRegion(choice.targetCode)
                        }
                    },
                    modifier = Modifier.testTag("confirm_change_country_button"),
                ) {
                    Text(strings.confirmActionBtn)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingCountryChange = null },
                    modifier = Modifier.testTag("cancel_change_country_button"),
                ) {
                    Text(strings.cancel)
                }
            },
        )
    }
}

private data class PendingCountryChange(
    val displayName: String,
    val flag: String,
    val isCfCountry: Boolean,
    val targetCode: String,
)

@Composable
private fun StatusModeChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    tint: Color,
    contentDescription: String?,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(50),
        color = cs.surfaceContainer.copy(alpha = 0.88f),
        border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.38f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = text,
                fontFamily = MonoFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp,
                color = cs.onSurface,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun PhoenixConnectOrb(
    status: TunnelStatus,
    accentColor: Color,
    secondaryGlow: Color,
    actionHint: String,
    connectedRegionCode: String,
    hop1RegionCode: String = "",
    language: AppLanguage = AppLanguage.EN,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val isConnecting = status == TunnelStatus.CONNECTING || status == TunnelStatus.WAITING_FOR_NETWORK || status == TunnelStatus.STOPPING
    val isConnected = status == TunnelStatus.CONNECTED
    val isGhost = status == TunnelStatus.GHOST_STANDBY

    val infiniteTransition = rememberInfiniteTransition(label = "orb_anim")
    val sweepAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "sweep_angle",
    )

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier.size(176.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val ringRadius = (size.minDimension / 2f) - 7.dp.toPx()

                // Subtle single outer track
                drawCircle(
                    color = cs.outline.copy(alpha = 0.34f),
                    radius = ringRadius,
                    center = center,
                    style = Stroke(width = 2.5.dp.toPx()),
                )

                // Clean single status ring (no flashy neon blooms or multi-ring glow)
                if (isConnecting || isConnected || isGhost) {
                    val arcTopLeft = Offset(center.x - ringRadius, center.y - ringRadius)
                    val arcSize = Size(ringRadius * 2f, ringRadius * 2f)
                    drawArc(
                        color = accentColor,
                        startAngle = if (isConnecting) sweepAngle else -90f,
                        sweepAngle = when {
                            isConnecting -> 110f
                            isGhost -> 220f
                            else -> 360f
                        },
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round),
                    )
                }
            }

            // Calm, high-contrast center connect button (10% more compact)
            Surface(
                modifier = Modifier
                    .size(137.dp)
                    .testTag("connect_toggle_button")
                    .clip(CircleShape)
                    .clickable(onClick = onClick),
                shape = CircleShape,
                color = cs.surfaceContainerHigh.copy(alpha = 0.96f),
                border = BorderStroke(
                    width = 1.5.dp,
                    color = if (isConnected || isConnecting || isGhost) {
                        accentColor.copy(alpha = 0.65f)
                    } else {
                        cs.outline.copy(alpha = 0.48f)
                    },
                ),
                tonalElevation = 2.dp,
                shadowElevation = 4.dp,
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = if (isGhost) PhoenixIcons.Ghost else PhoenixIcons.PowerSettingsNew,
                            contentDescription = actionHint,
                            tint = accentColor,
                            modifier = Modifier.size(43.dp),
                        )
                        if ((isConnected || isGhost) && connectedRegionCode.isNotBlank()) {
                            val liveRegion = EgressRegions.findByCode(connectedRegionCode)
                            val badgeText = if (hop1RegionCode.isNotBlank()) {
                                "${EgressRegions.flagForCode(hop1RegionCode)}→${liveRegion.flag} ${liveRegion.displayName(language)}"
                            } else {
                                "${liveRegion.flag} ${liveRegion.displayName(language)}"
                            }
                            Text(
                                text = badgeText,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 14.dp),
                            )
                        }
                    }
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(50),
            color = cs.surfaceContainer.copy(alpha = 0.78f),
        ) {
            Text(
                text = actionHint,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = cs.onSurface,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
            )
        }
    }
}

@Composable
private fun ConnectionStageBanner(
    stage: ConnectionStage,
    language: AppLanguage,
    accentColor: Color,
    isDoubleHopEnabled: Boolean,
    isPsiphonInPsiphon: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme

    fun formatRegionLabel(code: String): String {
        val clean = code.trim().uppercase()
        if (clean.isBlank()) return strings.stageAnyCountry
        val item = EgressRegions.findByCode(clean)
        return "${item.flag} ${item.displayName(language)}"
    }

    fun formatChainLabel(hop1: String, hop2: String): String {
        return if (hop1.isNotBlank()) {
            "${formatRegionLabel(hop1)} → ${formatRegionLabel(hop2)}"
        } else {
            formatRegionLabel(hop2)
        }
    }

    val stageMessage = when (stage) {
        is ConnectionStage.Idle -> ""
        is ConnectionStage.AssessingNetwork -> {
            if (stage.networkType.isNotBlank() && stage.qualityLabel.isNotBlank()) {
                if (stage.rttMs > 0L) {
                    String.format(strings.stageAssessingNetworkResult, stage.networkType, stage.qualityLabel, stage.rttMs)
                } else {
                    "${strings.stageAssessingNetwork} (${stage.networkType} • ${stage.qualityLabel})"
                }
            } else {
                strings.stageAssessingNetwork
            }
        }
        is ConnectionStage.CheckingCacheIps -> {
            val base = String.format(strings.stageCheckingCache, stage.ipCount)
            if (stage.bgScoutThreads > 0) "$base • +${stage.bgScoutThreads}T" else base
        }
        is ConnectionStage.TestingCountries -> {
            if (stage.targetRegionCode.isNotBlank() && stage.totalServers > 0) {
                val base = String.format(
                    strings.stageTestingCountryServers,
                    stage.testedServers,
                    stage.totalServers,
                    formatRegionLabel(stage.targetRegionCode),
                    stage.reachableServers,
                )
                if (stage.fastestLatencyMs > 0L) "$base • ${stage.fastestLatencyMs}ms" else base
            } else {
                val base = String.format(
                    strings.stageTestingCountries,
                    stage.completed,
                    stage.total,
                    stage.reachableCount,
                )
                val withServers = if (stage.totalServers > 0) {
                    "$base • ${stage.testedServers}/${stage.totalServers}"
                } else {
                    base
                }
                if (stage.fastestRegion.isNotBlank() && stage.fastestLatencyMs > 0L) {
                    "$withServers • ${EgressRegions.flagForCode(stage.fastestRegion)} ${stage.fastestLatencyMs}ms"
                } else {
                    withServers
                }
            }
        }
        is ConnectionStage.ConnectingCached -> {
            val base = String.format(
                strings.stageConnectingCached,
                formatRegionLabel(stage.regionCode),
                stage.tunnels,
                stage.ipCount,
            )
            if (stage.bgScoutFound > 0) "$base • +${stage.bgScoutFound} IP" else base
        }
        is ConnectionStage.CacheFallbackToAuto -> strings.stageCacheFallback
        is ConnectionStage.ScanningAkamai -> {
            val base = String.format(
                strings.stageScanningAkamai,
                stage.threads,
                stage.scanned,
                stage.total,
                stage.cleanFound,
            )
            if (stage.bestLatencyMs > 0L) "$base • ${stage.bestLatencyMs}ms" else base
        }
        is ConnectionStage.SelectingBestRoute -> String.format(
            strings.stageSelectingRoute,
            stage.cleanFound,
            stage.tunnels,
            stage.bestLatencyMs,
        )
        is ConnectionStage.ConnectingRegion -> String.format(
            strings.stageConnectingRegion,
            formatRegionLabel(stage.regionCode),
            stage.tunnels,
            stage.ipCount,
        )
        is ConnectionStage.ConnectingHop2 -> String.format(
            if (isPsiphonInPsiphon) strings.stageConnectingHop2Psiphon else strings.stageConnectingHop2,
            formatRegionLabel(stage.targetRegion),
            formatRegionLabel(stage.hop1Region),
        )
        is ConnectionStage.SwitchingCountry -> String.format(
            strings.stageSwitchingCountry,
            formatRegionLabel(stage.failedRegion),
        )
        is ConnectionStage.Retrying -> String.format(
            strings.stageRetrying,
            stage.round,
        )
        is ConnectionStage.Connected -> String.format(
            strings.stageConnectedSummary,
            formatChainLabel(stage.hop1Region, stage.regionCode),
            stage.tunnels,
            if (stage.fromCache) strings.stageSourceCache else strings.stageSourceAuto,
        )
        is ConnectionStage.GhostStandby -> String.format(
            strings.stageGhostStandby,
            formatChainLabel(stage.hop1Region, stage.regionCode),
            stage.tunnels,
        )
        is ConnectionStage.Disconnecting -> strings.stageDisconnecting
    }

    val totalSteps = if (isDoubleHopEnabled || stage is ConnectionStage.ConnectingHop2) 6 else 5

    val currentStepIndex = when (stage) {
        is ConnectionStage.AssessingNetwork, is ConnectionStage.CheckingCacheIps -> 1
        is ConnectionStage.TestingCountries, is ConnectionStage.ConnectingCached -> 2
        is ConnectionStage.CacheFallbackToAuto, is ConnectionStage.ScanningAkamai, is ConnectionStage.Retrying -> 3
        is ConnectionStage.SelectingBestRoute -> 4
        is ConnectionStage.ConnectingRegion, is ConnectionStage.SwitchingCountry -> 5
        is ConnectionStage.ConnectingHop2 -> 6
        is ConnectionStage.Connected, is ConnectionStage.GhostStandby -> totalSteps
        else -> 0
    }

    val isDone = stage is ConnectionStage.Connected
    val isGhost = stage is ConnectionStage.GhostStandby
    val bannerTint = when {
        isDone -> cs.tertiary
        isGhost -> cs.secondary
        else -> accentColor
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("connection_stage_banner"),
        shape = MaterialTheme.shapes.medium,
        color = cs.surfaceContainer.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, bannerTint.copy(alpha = 0.44f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when {
                    isDone -> {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = cs.tertiary,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    isGhost -> {
                        Icon(
                            imageVector = PhoenixIcons.Ghost,
                            contentDescription = null,
                            tint = cs.secondary,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    else -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(17.dp),
                            strokeWidth = 2.2.dp,
                            color = bannerTint,
                        )
                    }
                }
                Text(
                    text = stageMessage,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }

            if (stage is ConnectionStage.ScanningAkamai && stage.total > 0) {
                val fraction = (stage.scanned.toFloat() / stage.total.toFloat()).coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(50)),
                    color = bannerTint,
                    trackColor = bannerTint.copy(alpha = 0.18f),
                )
            } else if (stage is ConnectionStage.TestingCountries && (stage.totalServers > 0 || stage.total > 0)) {
                val fraction = if (stage.totalServers > 0) {
                    (stage.testedServers.toFloat() / stage.totalServers.toFloat()).coerceIn(0f, 1f)
                } else {
                    (stage.completed.toFloat() / stage.total.toFloat()).coerceIn(0f, 1f)
                }
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(50)),
                    color = bannerTint,
                    trackColor = bannerTint.copy(alpha = 0.18f),
                )
            } else if (currentStepIndex in 1..totalSteps && !isDone && !isGhost) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (step in 1..totalSteps) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(3.5.dp)
                                .clip(RoundedCornerShape(50))
                                .background(
                                    if (step <= currentStepIndex) bannerTint else bannerTint.copy(alpha = 0.18f),
                                ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RealDelayDashboardCard(
    realDelayState: RealDelayState,
    targetHost: String,
    isCoreAlive: Boolean,
    onTestRealDelay: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme
    val hostDisplay = targetHost.trim().ifBlank { "google.com" }

    val badgeColor = when (realDelayState) {
        is RealDelayState.Success -> when {
            realDelayState.latencyMs <= 450L -> cs.tertiary
            realDelayState.latencyMs <= 950L -> cs.secondary
            else -> cs.error
        }
        is RealDelayState.Failure -> cs.error
        is RealDelayState.Testing -> cs.secondary
        is RealDelayState.Idle -> if (isCoreAlive) cs.primary else cs.onSurfaceVariant
    }

    val subtitleText = when (realDelayState) {
        is RealDelayState.Testing -> "${strings.realDelayTesting} ($hostDisplay)"
        is RealDelayState.Success -> "$hostDisplay • ${strings.realDelayTapHint}"
        is RealDelayState.Failure -> if (isCoreAlive) "$hostDisplay • ${strings.realDelayFailed}" else strings.realDelayNeedConnect
        is RealDelayState.Idle -> if (isCoreAlive) "$hostDisplay • ${strings.realDelayTapHint}" else strings.realDelayNeedConnect
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("real_delay_card")
            .clip(MaterialTheme.shapes.large)
            .clickable(enabled = realDelayState !is RealDelayState.Testing) { onTestRealDelay() },
        shape = MaterialTheme.shapes.large,
        color = cs.surfaceContainer,
        border = BorderStroke(
            1.dp,
            if (isCoreAlive) badgeColor.copy(alpha = 0.45f) else cs.outline.copy(alpha = 0.35f),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(badgeColor.copy(alpha = if (isCoreAlive) 0.16f else 0.08f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = PhoenixIcons.NetworkCheck,
                    contentDescription = strings.realDelayTitle,
                    tint = badgeColor,
                    modifier = Modifier.size(22.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = strings.realDelayTitle,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = cs.onSurface,
                )
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = badgeColor.copy(alpha = 0.15f),
                border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.35f)),
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    when (realDelayState) {
                        is RealDelayState.Testing -> {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = badgeColor,
                            )
                        }
                        is RealDelayState.Success -> {
                            Text(
                                text = "${realDelayState.latencyMs} ms",
                                fontFamily = MonoFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                color = badgeColor,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        is RealDelayState.Failure -> {
                            Text(
                                text = "ERR",
                                fontFamily = MonoFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = cs.error,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        is RealDelayState.Idle -> {
                            Text(
                                text = if (isCoreAlive) "TEST" else "-- ms",
                                fontFamily = MonoFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = badgeColor,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrafficMetricBlock(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    speed: String,
    total: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = cs.surfaceContainerHigh.copy(alpha = 0.7f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.16f)),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(accent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = label,
                        tint = accent,
                        modifier = Modifier.size(14.dp),
                    )
                }
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurfaceVariant,
                )
            }
            Text(
                text = speed,
                fontFamily = MonoFontFamily,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Bold,
                color = cs.onSurface,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = total,
                fontFamily = MonoFontFamily,
                fontSize = 11.sp,
                color = cs.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ThroughputSparkline(
    samples: List<Float>,
    lineColor: Color,
    modifier: Modifier = Modifier,
) {
    val gridColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f)
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        drawLine(
            color = gridColor,
            start = Offset(0f, h - 2f),
            end = Offset(w, h - 2f),
            strokeWidth = 1.dp.toPx(),
        )
        if (samples.size < 2) return@Canvas
        val maxVal = (samples.maxOrNull() ?: 0f).coerceAtLeast(10f)
        val stepX = w / (samples.size - 1).coerceAtLeast(1)

        val linePath = Path()
        val fillPath = Path()
        samples.forEachIndexed { idx, value ->
            val x = idx * stepX
            val normalized = (value / maxVal).coerceIn(0f, 1f)
            val y = h - 4f - normalized * (h - 8f)
            if (idx == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, h)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }
        fillPath.lineTo(w, h)
        fillPath.close()

        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(lineColor.copy(alpha = 0.30f), Color.Transparent),
            ),
        )
        drawPath(
            path = linePath,
            color = lineColor,
            style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}

@Composable
private fun QuickStatusPillCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    value: String,
    highlighted: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = modifier
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        color = if (highlighted) cs.primaryContainer.copy(alpha = 0.45f) else cs.surfaceContainer,
        border = BorderStroke(
            1.dp,
            if (highlighted) cs.primary.copy(alpha = 0.5f) else cs.outline.copy(alpha = 0.4f),
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (highlighted) cs.primary.copy(alpha = 0.18f) else cs.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = if (highlighted) cs.primary else cs.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.labelLarge,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun EndpointCopyRow(
    protocol: String,
    uri: String,
    copyDesc: String,
    onCopy: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(7.dp),
            color = cs.primary.copy(alpha = 0.12f),
        ) {
            Text(
                text = protocol,
                fontFamily = MonoFontFamily,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold,
                color = cs.primary,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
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
                contentDescription = copyDesc,
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
