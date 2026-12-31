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
import com.example.model.AppLanguage
import com.example.model.ConnectionStage
import com.example.model.EgressRegionItem
import com.example.model.EgressRegions
import com.example.model.PerAppMode
import com.example.model.PhoenixSettings
import com.example.model.RealDelayState
import com.example.model.TunnelStatus
import com.example.model.TunnelTelemetry
import com.example.ui.components.WavingFlagBackground
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.PhoenixIcons
import com.example.vpn.BootstrapConfigStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TunnelDashboardScreen(
    settings: PhoenixSettings,
    telemetry: TunnelTelemetry,
    connectionStage: ConnectionStage,
    realDelayState: RealDelayState,
    bootstrapStatus: BootstrapConfigStatus,
    lanIp: String,
    elapsedSeconds: Long,
    onToggleConnection: () -> Unit,
    onReconnect: () -> Unit,
    onKillServer: () -> Unit,
    onTestRealDelay: () -> Unit,
    onToggleAutoMode: (Boolean) -> Unit,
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
        // Matte waving country flag backdrop when connected (toggleable in Appearance settings)
        WavingFlagBackground(
            regionCode = telemetry.connectedRegion,
            visible = settings.wavingFlagBackgroundEnabled && isCoreAlive && telemetry.connectedRegion.isNotBlank(),
            modifier = Modifier.fillMaxSize(),
        )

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

                    if (settings.psiphonInPsiphonEnabled) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = cs.secondaryContainer.copy(alpha = 0.80f),
                            border = BorderStroke(1.dp, cs.secondary.copy(alpha = 0.55f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = PhoenixIcons.DoubleHop,
                                    contentDescription = strings.psiphonInPsiphonTitle,
                                    tint = cs.secondary,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = strings.psiphonInPsiphonBadge,
                                    fontFamily = MonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp,
                                    color = cs.onSecondaryContainer,
                                )
                            }
                        }
                    }

                    if (settings.psiphonCloudflareEnabled) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = cs.tertiaryContainer.copy(alpha = 0.78f),
                            border = BorderStroke(1.dp, cs.tertiary.copy(alpha = 0.5f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = PhoenixIcons.DoubleHop,
                                    contentDescription = strings.psiphonCloudflareTitle,
                                    tint = cs.tertiary,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = strings.psiphonCloudflareBadge,
                                    fontFamily = MonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp,
                                    color = cs.onTertiaryContainer,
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
                        onClick = onKillServer,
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

            // Real Delay Interactive Card right on the main screen
            RealDelayDashboardCard(
                realDelayState = realDelayState,
                targetHost = settings.realDelayHost,
                isCoreAlive = isCoreAlive,
                onTestRealDelay = onTestRealDelay,
            )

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

            // Psiphon in Psiphon (Country Lock on Hop 2) Card — right beneath Auto Mode
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("psiphon_in_psiphon_card")
                    .clip(MaterialTheme.shapes.large)
                    .clickable { onTogglePsiphonInPsiphon(!settings.psiphonInPsiphonEnabled) },
                shape = MaterialTheme.shapes.large,
                color = if (settings.psiphonInPsiphonEnabled) cs.secondaryContainer.copy(alpha = 0.45f) else cs.surfaceContainer,
                border = BorderStroke(
                    1.dp,
                    if (settings.psiphonInPsiphonEnabled) cs.secondary.copy(alpha = 0.6f) else cs.outline.copy(alpha = 0.4f),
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
                                if (settings.psiphonInPsiphonEnabled) {
                                    Brush.linearGradient(
                                        colors = listOf(
                                            cs.secondary.copy(alpha = 0.28f),
                                            cs.primary.copy(alpha = 0.22f),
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
                            imageVector = PhoenixIcons.DoubleHop,
                            contentDescription = strings.psiphonInPsiphonTitle,
                            tint = if (settings.psiphonInPsiphonEnabled) cs.secondary else cs.onSurfaceVariant,
                            modifier = Modifier.size(23.dp),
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
                                text = strings.psiphonInPsiphonTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = cs.onSurface,
                            )
                            if (settings.psiphonInPsiphonEnabled) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = cs.secondary.copy(alpha = 0.18f),
                                ) {
                                    Text(
                                        text = strings.psiphonInPsiphonBadge,
                                        fontFamily = MonoFontFamily,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 10.sp,
                                        color = cs.secondary,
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
                            maxLines = 3,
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

            // Psiphon + CloudFlare (CloudFlare Worker Bridge) Card — right beneath Psiphon in Psiphon
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("psiphon_cloudflare_card")
                    .clip(MaterialTheme.shapes.large)
                    .clickable { onTogglePsiphonCloudflare(!settings.psiphonCloudflareEnabled) },
                shape = MaterialTheme.shapes.large,
                color = if (settings.psiphonCloudflareEnabled) cs.tertiaryContainer.copy(alpha = 0.45f) else cs.surfaceContainer,
                border = BorderStroke(
                    1.dp,
                    if (settings.psiphonCloudflareEnabled) cs.tertiary.copy(alpha = 0.6f) else cs.outline.copy(alpha = 0.4f),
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
                                if (settings.psiphonCloudflareEnabled) {
                                    Brush.linearGradient(
                                        colors = listOf(
                                            cs.tertiary.copy(alpha = 0.28f),
                                            cs.primary.copy(alpha = 0.22f),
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
                            imageVector = PhoenixIcons.DoubleHop,
                            contentDescription = strings.psiphonCloudflareTitle,
                            tint = if (settings.psiphonCloudflareEnabled) cs.tertiary else cs.onSurfaceVariant,
                            modifier = Modifier.size(23.dp),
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
                            )
                            if (settings.psiphonCloudflareEnabled) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = cs.tertiary.copy(alpha = 0.18f),
                                ) {
                                    Text(
                                        text = strings.psiphonCloudflareBadge,
                                        fontFamily = MonoFontFamily,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 10.sp,
                                        color = cs.tertiary,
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

            // MUX (Multiplexing) Quick Toggle Card — right beneath Psiphon + CloudFlare
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("mux_card")
                    .clip(MaterialTheme.shapes.large)
                    .clickable { onToggleMux(!settings.muxEnabled) },
                shape = MaterialTheme.shapes.large,
                color = if (settings.muxEnabled) cs.secondaryContainer.copy(alpha = 0.42f) else cs.surfaceContainer,
                border = BorderStroke(
                    1.dp,
                    if (settings.muxEnabled) cs.secondary.copy(alpha = 0.58f) else cs.outline.copy(alpha = 0.4f),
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
                                if (settings.muxEnabled) {
                                    Brush.linearGradient(
                                        colors = listOf(
                                            cs.secondary.copy(alpha = 0.28f),
                                            cs.tertiary.copy(alpha = 0.22f),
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
                            imageVector = PhoenixIcons.Hub,
                            contentDescription = strings.muxTitle,
                            tint = if (settings.muxEnabled) cs.secondary else cs.onSurfaceVariant,
                            modifier = Modifier.size(23.dp),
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
                            )
                            if (settings.muxEnabled) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = cs.secondary.copy(alpha = 0.18f),
                                ) {
                                    Text(
                                        text = "${strings.muxBadge} ${settings.muxConcurrency}x",
                                        fontFamily = MonoFontFamily,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 10.sp,
                                        color = cs.secondary,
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
                                        onSelectCfCountry("", "")
                                        showRegionSheet = false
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
                                        onSelectCfCountry(keyToStore, "")
                                        showRegionSheet = false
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
                            accentColor.copy(alpha = if (isConnected || isConnecting || isGhost) 0.30f else 0.16f),
                            secondaryGlow.copy(alpha = if (isConnected || isGhost) 0.12f else 0.05f),
                            Color.Transparent,
                        ),
                        center = center,
                        radius = maxR * (if (isConnected || isConnecting || isGhost) pulseRadius else 0.92f),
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
                if (isConnecting || isConnected || isGhost) {
                    val ringRadius = maxR * 0.85f
                    val arcTopLeft = Offset(center.x - ringRadius, center.y - ringRadius)
                    val arcSize = Size(ringRadius * 2f, ringRadius * 2f)
                    drawArc(
                        brush = Brush.sweepGradient(
                            colors = listOf(accentColor, secondaryGlow, accentColor),
                            center = center,
                        ),
                        startAngle = sweepAngle,
                        sweepAngle = when {
                            isConnecting -> 125f
                            isGhost -> 210f
                            else -> 360f
                        },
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
                                    accentColor.copy(alpha = if (isConnected || isGhost) 0.26f else 0.13f),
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
                            imageVector = if (isGhost) PhoenixIcons.Ghost else PhoenixIcons.PowerSettingsNew,
                            contentDescription = actionHint,
                            tint = accentColor,
                            modifier = Modifier.size(54.dp),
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
                                fontWeight = FontWeight.Bold,
                                color = accentColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 12.dp),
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
        is ConnectionStage.CheckingCacheIps -> {
            val base = String.format(strings.stageCheckingCache, stage.ipCount)
            if (stage.bgScoutThreads > 0) "$base • +${stage.bgScoutThreads}T" else base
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
        is ConnectionStage.CheckingCacheIps -> 1
        is ConnectionStage.ConnectingCached -> 2
        is ConnectionStage.CacheFallbackToAuto, is ConnectionStage.ScanningAkamai -> 3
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
        color = bannerTint.copy(alpha = 0.11f),
        border = BorderStroke(1.dp, bannerTint.copy(alpha = 0.36f)),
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
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 13.sp,
                                color = badgeColor,
                            )
                        }
                        is RealDelayState.Failure -> {
                            Text(
                                text = "ERR",
                                fontFamily = MonoFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = cs.error,
                            )
                        }
                        is RealDelayState.Idle -> {
                            Text(
                                text = if (isCoreAlive) "TEST" else "-- ms",
                                fontFamily = MonoFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = badgeColor,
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
