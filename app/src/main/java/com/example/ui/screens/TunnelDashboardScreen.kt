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
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.NetworkUtils
import com.example.i18n.LocalAppStrings
import com.example.model.EgressRegionItem
import com.example.model.EgressRegions
import com.example.model.PerAppMode
import com.example.model.PhoenixSettings
import com.example.model.TunnelStatus
import com.example.model.TunnelTelemetry
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.PhoenixIcons
import com.example.vpn.BootstrapConfigStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TunnelDashboardScreen(
    settings: PhoenixSettings,
    telemetry: TunnelTelemetry,
    bootstrapStatus: BootstrapConfigStatus,
    lanIp: String,
    elapsedSeconds: Long,
    onToggleConnection: () -> Unit,
    onReconnect: () -> Unit,
    onToggleAutoMode: (Boolean) -> Unit,
    onSelectRegion: (String) -> Unit,
    onOpenSettingsTab: () -> Unit,
    onOpenAppsTab: () -> Unit,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme
    var showRegionSheet by remember { mutableStateOf(false) }

    val activeAccent by animateColorAsState(
        targetValue = when (telemetry.status) {
            TunnelStatus.CONNECTED -> cs.tertiary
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
        TunnelStatus.WAITING_FOR_NETWORK -> strings.statusWaitingNetwork
        TunnelStatus.STOPPING -> strings.statusStopping
        TunnelStatus.ERROR -> strings.statusError
    }

    val isActiveOrBusy = telemetry.status == TunnelStatus.CONNECTED ||
        telemetry.status == TunnelStatus.CONNECTING ||
        telemetry.status == TunnelStatus.WAITING_FOR_NETWORK

    val selectedRegionItem = remember(settings.egressRegion) {
        EgressRegions.findByCode(settings.egressRegion)
    }

    val scrollState = rememberScrollState()

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        activeAccent.copy(alpha = 0.12f),
                        cs.secondary.copy(alpha = 0.04f),
                        cs.background,
                        cs.background,
                    ),
                ),
            ),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Top Status Capsules Row (Connection Status + Multi-Conn Badge + Session Timer)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = activeAccent.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, activeAccent.copy(alpha = 0.35f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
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
                                color = activeAccent,
                            )
                        }
                    }

                    if (settings.autoModeEnabled) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = cs.primaryContainer.copy(alpha = 0.72f),
                            border = BorderStroke(1.dp, cs.primary.copy(alpha = 0.45f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = PhoenixIcons.AutoAwesome,
                                    contentDescription = strings.autoModeTitle,
                                    tint = cs.primary,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = strings.autoModeBadge,
                                    fontFamily = MonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp,
                                    color = cs.onPrimaryContainer,
                                )
                            }
                        }
                    }

                    if (settings.multiConnectionEnabled) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = cs.secondaryContainer.copy(alpha = 0.7f),
                            border = BorderStroke(1.dp, cs.secondary.copy(alpha = 0.45f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = PhoenixIcons.Bolt,
                                    contentDescription = null,
                                    tint = cs.secondary,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = "${settings.multiConnectionCount}x",
                                    fontFamily = MonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.5.sp,
                                    color = cs.onSecondaryContainer,
                                )
                            }
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(50),
                    color = cs.surfaceContainer.copy(alpha = 0.9f),
                    border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.35f)),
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
                        )
                    }
                }
            }

            // Atmospheric Hero Phoenix Connect Orb
            PhoenixConnectOrb(
                status = telemetry.status,
                accentColor = activeAccent,
                secondaryGlow = cs.secondary,
                actionHint = if (isActiveOrBusy) strings.tapToDisconnect else strings.tapToConnect,
                connectedRegionCode = telemetry.connectedRegion,
                onClick = onToggleConnection,
            )

            // Quick Reconnect Pill while active
            AnimatedVisibility(visible = isActiveOrBusy) {
                FilledTonalButton(
                    onClick = onReconnect,
                    modifier = Modifier.testTag("reconnect_button"),
                    shape = RoundedCornerShape(50),
                    contentPadding = PaddingValues(horizontal = 22.dp, vertical = 11.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = strings.reconnect,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(text = strings.reconnect, style = MaterialTheme.typography.labelLarge)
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

            // Beginner-Friendly Auto Mode Card (Default ON)
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("auto_mode_card")
                    .clip(MaterialTheme.shapes.large)
                    .clickable { onToggleAutoMode(!settings.autoModeEnabled) },
                shape = MaterialTheme.shapes.large,
                color = if (settings.autoModeEnabled) cs.primaryContainer.copy(alpha = 0.45f) else cs.surfaceContainer,
                border = BorderStroke(
                    1.dp,
                    if (settings.autoModeEnabled) cs.primary.copy(alpha = 0.55f) else cs.outline.copy(alpha = 0.4f),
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
                            .size(44.dp)
                            .clip(RoundedCornerShape(13.dp))
                            .background(
                                if (settings.autoModeEnabled) {
                                    Brush.linearGradient(
                                        colors = listOf(
                                            cs.primary.copy(alpha = 0.25f),
                                            cs.secondary.copy(alpha = 0.25f),
                                        ),
                                    )
                                } else {
                                    Brush.linearGradient(
                                        colors = listOf(cs.surfaceContainerHigh, cs.surfaceContainerHigh),
                                    )
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.AutoAwesome,
                            contentDescription = strings.autoModeTitle,
                            tint = if (settings.autoModeEnabled) cs.primary else cs.onSurfaceVariant,
                            modifier = Modifier.size(23.dp),
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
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
                    }
                    Switch(
                        checked = settings.autoModeEnabled,
                        onCheckedChange = onToggleAutoMode,
                        modifier = Modifier.testTag("auto_mode_switch"),
                    )
                }
            }

            // Elevated Egress Server Region Selector Card
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("region_selector_card")
                    .clip(MaterialTheme.shapes.large)
                    .clickable { showRegionSheet = true },
                shape = MaterialTheme.shapes.large,
                color = cs.surfaceContainer,
                border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.4f)),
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
                            .size(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                Brush.linearGradient(
                                    colors = listOf(
                                        cs.primaryContainer,
                                        cs.secondaryContainer.copy(alpha = 0.65f),
                                    ),
                                ),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = selectedRegionItem.flag,
                            fontSize = 24.sp,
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
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = cs.primary.copy(alpha = 0.14f),
                            ) {
                                Text(
                                    text = selectedRegionItem.badge,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = cs.primary,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                        if (telemetry.connectedRegion.isNotBlank() && telemetry.status == TunnelStatus.CONNECTED) {
                            Text(
                                text = "${EgressRegions.flagForCode(telemetry.connectedRegion)} ${telemetry.connectedRegion.uppercase()}" +
                                    if (telemetry.clientAddress.isNotBlank()) " • ${telemetry.clientAddress}" else "",
                                fontFamily = MonoFontFamily,
                                fontSize = 11.sp,
                                color = cs.tertiary,
                            )
                        } else if (settings.egressRegion.isBlank() && settings.lastConnectedRegion.isNotBlank()) {
                            val lastItem = EgressRegions.findByCode(settings.lastConnectedRegion)
                            Text(
                                text = "${lastItem.flag} ${lastItem.displayName(settings.language)} (${lastItem.badge})",
                                fontFamily = MonoFontFamily,
                                fontSize = 11.sp,
                                color = cs.primary,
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
                                text = "${strings.upstreamActiveBadge}: ${settings.buildUpstreamProxyUrl(maskPassword = true)}",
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
        val combinedRegions = remember(telemetry.availableRegions) {
            val baseCodes = EgressRegions.defaultList.map { it.code }.toSet()
            val extra = telemetry.availableRegions
                .filter { it.isNotBlank() && it.uppercase() !in baseCodes }
                .map { EgressRegions.findByCode(it) }
            EgressRegions.defaultList + extra
        }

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
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = PhoenixIcons.Public,
                        contentDescription = null,
                        tint = cs.primary,
                    )
                    Text(
                        text = strings.selectRegionTitle,
                        style = MaterialTheme.typography.titleLarge,
                        color = cs.onSurface,
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = strings.autoRegionHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(380.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    items(combinedRegions, key = { it.code.ifBlank { "AUTO" } }) { item: EgressRegionItem ->
                        val isSelected = item.code.equals(settings.egressRegion, ignoreCase = true)
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .clickable {
                                    onSelectRegion(item.code)
                                    showRegionSheet = false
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
                                        text = item.displayName(settings.language),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = if (isSelected) cs.onPrimaryContainer else cs.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = item.badge,
                                        fontFamily = MonoFontFamily,
                                        fontSize = 11.sp,
                                        color = if (isSelected) cs.primary else cs.onSurfaceVariant,
                                    )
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

@Composable
private fun PhoenixConnectOrb(
    status: TunnelStatus,
    accentColor: Color,
    secondaryGlow: Color,
    actionHint: String,
    connectedRegionCode: String,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val isConnecting = status == TunnelStatus.CONNECTING || status == TunnelStatus.WAITING_FOR_NETWORK || status == TunnelStatus.STOPPING
    val isConnected = status == TunnelStatus.CONNECTED

    val infiniteTransition = rememberInfiniteTransition(label = "orb_anim")
    val sweepAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1650, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "sweep_angle",
    )
    val pulseRadius by infiniteTransition.animateFloat(
        initialValue = 0.88f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse_radius",
    )

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier.size(230.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val maxR = size.minDimension / 2f

                // Outer dual-tone atmospheric bloom
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            accentColor.copy(alpha = if (isConnected || isConnecting) 0.30f else 0.16f),
                            secondaryGlow.copy(alpha = if (isConnected) 0.10f else 0.05f),
                            Color.Transparent,
                        ),
                        center = center,
                        radius = maxR * (if (isConnected || isConnecting) pulseRadius else 0.92f),
                    ),
                    radius = maxR,
                    center = center,
                )

                // Outer dashed/faint orbital track
                drawCircle(
                    color = accentColor.copy(alpha = 0.18f),
                    radius = maxR * 0.85f,
                    center = center,
                    style = Stroke(width = 1.5.dp.toPx()),
                )

                // Secondary inner halo ring
                drawCircle(
                    color = accentColor.copy(alpha = 0.12f),
                    radius = maxR * 0.74f,
                    center = center,
                    style = Stroke(width = 1.dp.toPx()),
                )

                // Active animated gradient sweep arc
                if (isConnecting || isConnected) {
                    val ringRadius = maxR * 0.85f
                    val arcTopLeft = Offset(center.x - ringRadius, center.y - ringRadius)
                    val arcSize = Size(ringRadius * 2f, ringRadius * 2f)
                    drawArc(
                        brush = Brush.sweepGradient(
                            colors = listOf(accentColor, secondaryGlow, accentColor),
                            center = center,
                        ),
                        startAngle = sweepAngle,
                        sweepAngle = if (isConnecting) 125f else 360f,
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = Stroke(width = 4.5.dp.toPx(), cap = StrokeCap.Round),
                    )
                }
            }

            // Center tactile glass connect core
            Surface(
                modifier = Modifier
                    .size(152.dp)
                    .testTag("connect_toggle_button")
                    .clip(CircleShape)
                    .clickable(onClick = onClick),
                shape = CircleShape,
                color = cs.surfaceContainerHigh,
                border = BorderStroke(
                    width = 2.dp,
                    brush = Brush.linearGradient(
                        colors = listOf(
                            accentColor.copy(alpha = 0.85f),
                            secondaryGlow.copy(alpha = 0.45f),
                        ),
                    ),
                ),
                tonalElevation = 10.dp,
                shadowElevation = 12.dp,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.radialGradient(
                                colors = listOf(
                                    accentColor.copy(alpha = if (isConnected) 0.26f else 0.13f),
                                    Color.Transparent,
                                ),
                            ),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.PowerSettingsNew,
                            contentDescription = actionHint,
                            tint = accentColor,
                            modifier = Modifier.size(54.dp),
                        )
                        if (isConnected && connectedRegionCode.isNotBlank()) {
                            Text(
                                text = "${EgressRegions.flagForCode(connectedRegionCode)} ${connectedRegionCode.uppercase()}",
                                fontFamily = MonoFontFamily,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = accentColor,
                            )
                        }
                    }
                }
            }
        }

        Text(
            text = actionHint,
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
        )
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
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = cs.onSurface,
                maxLines = 1,
            )
            Text(
                text = total,
                fontFamily = MonoFontFamily,
                fontSize = 11.sp,
                color = cs.onSurfaceVariant,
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
