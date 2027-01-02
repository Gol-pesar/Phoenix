package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.EscapeRecommendation
import com.example.data.EscapeVectorKind
import com.example.data.EscapeVectorProbeResult
import com.example.data.IntranetEscapeReport
import com.example.data.OpenRecursiveDnsResult
import com.example.i18n.LocalAppStrings
import com.example.i18n.PhoenixStrings
import com.example.model.PhoenixSettings
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.PhoenixIcons

@Composable
fun IntranetEscapeRadarCard(
    settings: PhoenixSettings,
    report: IntranetEscapeReport,
    onToggleIntranetSurvival: (Boolean) -> Unit,
    onStartScan: () -> Unit,
    onStopScan: () -> Unit,
    onConnectBestEscapeVector: () -> Unit,
    onToggleCustomDnsResolver: (String) -> Unit,
    onCopyDnsIp: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme
    val selectedDnsSet = remember(settings.customDnsEnabled, settings.customDnsServers) {
        if (settings.customDnsEnabled) settings.parsedCustomDnsServers().toSet() else emptySet()
    }

    val vectorsByKind = remember(report.vectors) {
        report.vectors.associateBy { it.kind }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("intranet_escape_radar_card"),
        shape = MaterialTheme.shapes.large,
        color = cs.surfaceContainer,
        border = BorderStroke(
            width = 1.dp,
            color = if (settings.intranetSurvivalModeEnabled) cs.tertiary.copy(alpha = 0.55f) else cs.outline.copy(alpha = 0.4f),
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(cs.tertiaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PhoenixIcons.Radar,
                        contentDescription = strings.intranetRadarTitle,
                        tint = cs.onTertiaryContainer,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = strings.intranetRadarTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = cs.onSurface,
                    )
                    Text(
                        text = strings.intranetRadarSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }

            // Intranet Survival Mode Switch Row
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = if (settings.intranetSurvivalModeEnabled) {
                    cs.tertiaryContainer.copy(alpha = 0.35f)
                } else {
                    cs.surfaceContainerHigh
                },
                border = BorderStroke(
                    1.dp,
                    if (settings.intranetSurvivalModeEnabled) cs.tertiary.copy(alpha = 0.5f) else cs.outline.copy(alpha = 0.3f),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .clickable { onToggleIntranetSurvival(!settings.intranetSurvivalModeEnabled) },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = PhoenixIcons.Shield,
                        contentDescription = strings.intranetSurvivalHomeTitle,
                        tint = if (settings.intranetSurvivalModeEnabled) cs.tertiary else cs.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = strings.intranetSurvivalHomeTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.onSurface,
                        )
                        Text(
                            text = if (settings.intranetSurvivalModeEnabled) {
                                strings.intranetSurvivalHomeSubtitleOn
                            } else {
                                strings.intranetSurvivalHomeSubtitleOff
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.intranetSurvivalModeEnabled,
                        onCheckedChange = onToggleIntranetSurvival,
                        modifier = Modifier.testTag("intranet_radar_survival_switch"),
                    )
                }
            }

            // Scan / Stop Button
            if (report.isScanning) {
                OutlinedButton(
                    onClick = onStopScan,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("intranet_radar_stop_button"),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.error),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = cs.error,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "${strings.intranetRadarStopBtn} (${report.completedVectors}/${report.totalVectors})",
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    LinearProgressIndicator(
                        progress = {
                            if (report.totalVectors > 0) {
                                (report.completedVectors.toFloat() / report.totalVectors.toFloat()).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = cs.tertiary,
                        trackColor = cs.surfaceContainerHighest,
                    )
                    Text(
                        text = String.format(
                            strings.intranetRadarScanningProgress,
                            report.completedVectors,
                            report.totalVectors,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            } else {
                Button(
                    onClick = onStartScan,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("intranet_radar_scan_button"),
                ) {
                    Icon(
                        imageVector = PhoenixIcons.Radar,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = strings.intranetRadarScanBtn,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            // 6-Vector Matrix
            if (!report.hasScannedOnce && !report.isScanning) {
                Text(
                    text = strings.intranetRadarEmptyHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EscapeVectorKind.entries.forEach { kind ->
                        EscapeVectorRow(
                            kind = kind,
                            result = vectorsByKind[kind],
                            isScanning = report.isScanning,
                            strings = strings,
                        )
                    }
                }
            }

            // Diagnosis Banner & Direct Connect Action (after scan finishes)
            if (report.hasScannedOnce && !report.isScanning) {
                val hasDirectEscape = report.recommendation != EscapeRecommendation.FULL_ISOLATION &&
                    report.recommendation != EscapeRecommendation.DNS_TUNNEL_ONLY

                val diagnosisText = when (report.recommendation) {
                    EscapeRecommendation.CONDUIT_INPROXY -> strings.intranetRecConduit
                    EscapeRecommendation.QUIC_NATIVE_RACE -> strings.intranetRecQuic
                    EscapeRecommendation.IPV6_SURVIVAL -> strings.intranetRecIpv6
                    EscapeRecommendation.MULTI_CDN_FRAGMENT -> strings.intranetRecMultiCdn
                    EscapeRecommendation.ALT_PORT_DIRECT -> strings.intranetRecAltPort
                    EscapeRecommendation.DNS_TUNNEL_ONLY -> strings.intranetRecDnsTunnelOnly
                    EscapeRecommendation.FULL_ISOLATION -> strings.intranetRecFullIsolation
                }

                val bannerBg = when {
                    hasDirectEscape -> cs.tertiaryContainer.copy(alpha = 0.55f)
                    report.recommendation == EscapeRecommendation.DNS_TUNNEL_ONLY -> cs.secondaryContainer.copy(alpha = 0.55f)
                    else -> cs.errorContainer.copy(alpha = 0.45f)
                }
                val bannerFg = when {
                    hasDirectEscape -> cs.onTertiaryContainer
                    report.recommendation == EscapeRecommendation.DNS_TUNNEL_ONLY -> cs.onSecondaryContainer
                    else -> cs.onErrorContainer
                }
                val bannerIcon = when {
                    hasDirectEscape -> Icons.Rounded.CheckCircle
                    report.recommendation == EscapeRecommendation.DNS_TUNNEL_ONLY -> PhoenixIcons.Dns
                    else -> PhoenixIcons.ErrorOutline
                }

                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = bannerBg,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("intranet_diagnosis_banner"),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(
                            imageVector = bannerIcon,
                            contentDescription = null,
                            tint = bannerFg,
                            modifier = Modifier
                                .padding(top = 2.dp)
                                .size(18.dp),
                        )
                        Text(
                            text = diagnosisText,
                            style = MaterialTheme.typography.bodySmall,
                            color = bannerFg,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                if (hasDirectEscape) {
                    Button(
                        onClick = onConnectBestEscapeVector,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("intranet_connect_best_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cs.tertiary,
                            contentColor = cs.onTertiary,
                        ),
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.Bolt,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = strings.intranetConnectBestBtn,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }

            // Verified Uncached Recursive DNS List (for dnstt / Slipstream)
            if (report.openRecursiveDns.isNotEmpty()) {
                HorizontalDivider(color = cs.outline.copy(alpha = 0.25f))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = strings.intranetOpenDnsTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = cs.onSurface,
                        )
                        Text(
                            text = strings.intranetOpenDnsSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                    }

                    report.openRecursiveDns.take(8).forEach { dns ->
                        OpenRecursiveDnsRow(
                            dns = dns,
                            isSelected = dns.ip in selectedDnsSet,
                            strings = strings,
                            onCopy = { onCopyDnsIp(dns.ip) },
                            onToggleUse = { onToggleCustomDnsResolver(dns.ip) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EscapeVectorRow(
    kind: EscapeVectorKind,
    result: EscapeVectorProbeResult?,
    isScanning: Boolean,
    strings: PhoenixStrings,
) {
    val cs = MaterialTheme.colorScheme
    val (title, icon) = vectorPresentation(kind, strings)
    val isPending = result == null && isScanning
    val isOpen = result?.isOpen == true

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = if (isOpen) cs.tertiaryContainer.copy(alpha = 0.28f) else cs.surfaceContainerHigh,
        border = BorderStroke(
            width = 1.dp,
            color = if (isOpen) cs.tertiary.copy(alpha = 0.45f) else cs.outline.copy(alpha = 0.25f),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("escape_vector_${kind.name.lowercase()}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        when {
                            isOpen -> cs.tertiaryContainer
                            else -> cs.surfaceContainerHighest
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = if (isOpen) cs.onTertiaryContainer else cs.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val detail = result?.detail.orEmpty()
                if (detail.isNotBlank()) {
                    Text(
                        text = detail,
                        fontFamily = MonoFontFamily,
                        fontSize = 11.sp,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (isPending) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = cs.primary,
                )
            } else if (result != null) {
                val badgeBg = if (isOpen) cs.tertiaryContainer else cs.surfaceContainerHighest
                val badgeFg = if (isOpen) cs.onTertiaryContainer else cs.onSurfaceVariant
                val badgeText = if (isOpen && result.latencyMs > 0L) {
                    "${strings.intranetVectorOpenBadge} • ${result.latencyMs}ms"
                } else if (isOpen) {
                    strings.intranetVectorOpenBadge
                } else {
                    strings.intranetVectorBlockedBadge
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = badgeBg,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(if (isOpen) cs.tertiary else cs.error.copy(alpha = 0.75f)),
                        )
                        Text(
                            text = badgeText,
                            fontFamily = MonoFontFamily,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = badgeFg,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OpenRecursiveDnsRow(
    dns: OpenRecursiveDnsResult,
    isSelected: Boolean,
    strings: PhoenixStrings,
    onCopy: () -> Unit,
    onToggleUse: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = if (isSelected) cs.primaryContainer.copy(alpha = 0.35f) else cs.surfaceContainerHigh,
        border = BorderStroke(
            1.dp,
            if (isSelected) cs.primary.copy(alpha = 0.55f) else cs.outline.copy(alpha = 0.25f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = dns.ip,
                        fontFamily = MonoFontFamily,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = cs.onSurface,
                        maxLines = 1,
                    )
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = cs.tertiaryContainer,
                    ) {
                        Text(
                            text = if (dns.supportsTxtReflection) "TXT" else "SOA",
                            fontFamily = MonoFontFamily,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = cs.onTertiaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                Text(
                    text = "${dns.providerName} • ${dns.latencyMs}ms",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            IconButton(
                onClick = onCopy,
                modifier = Modifier.testTag("copy_open_dns_${dns.ip}"),
            ) {
                Icon(
                    imageVector = PhoenixIcons.ContentCopy,
                    contentDescription = strings.intranetCopyDnsDesc,
                    tint = cs.secondary,
                    modifier = Modifier.size(19.dp),
                )
            }

            OutlinedButton(
                onClick = onToggleUse,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("use_open_dns_${dns.ip}"),
                colors = if (isSelected) {
                    ButtonDefaults.outlinedButtonColors(
                        containerColor = cs.primaryContainer,
                        contentColor = cs.onPrimaryContainer,
                    )
                } else {
                    ButtonDefaults.outlinedButtonColors()
                },
            ) {
                Text(
                    text = if (isSelected) strings.intranetSelectedDnsBadge else strings.intranetUseDnsBtn,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

private fun vectorPresentation(
    kind: EscapeVectorKind,
    strings: PhoenixStrings,
): Pair<String, ImageVector> = when (kind) {
    EscapeVectorKind.WEBRTC_CONDUIT -> strings.intranetVectorWebRtcConduit to PhoenixIcons.Hub
    EscapeVectorKind.QUIC_UDP443 -> strings.intranetVectorQuicUdp to PhoenixIcons.Bolt
    EscapeVectorKind.IPV6_DIRECT -> strings.intranetVectorIpv6Direct to PhoenixIcons.Public
    EscapeVectorKind.MULTI_CDN -> strings.intranetVectorMultiCdn to PhoenixIcons.Router
    EscapeVectorKind.ALT_PORTS -> strings.intranetVectorAltPorts to PhoenixIcons.NetworkCheck
    EscapeVectorKind.DNS_TUNNEL_RECURSIVE -> strings.intranetVectorDnsRecursive to PhoenixIcons.Dns
}
