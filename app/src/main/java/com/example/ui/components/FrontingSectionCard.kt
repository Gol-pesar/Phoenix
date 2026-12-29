package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import com.example.ui.theme.PhoenixIcons
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.i18n.LocalAppStrings
import com.example.model.FrontingCdnProvider
import com.example.model.IpScanProgress
import com.example.model.PhoenixSettings
import com.example.model.ScannedIpResult
import com.example.ui.theme.MonoFontFamily

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FrontingSectionCard(
    settings: PhoenixSettings,
    scanProgress: IpScanProgress,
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
    onStartScan: (
        provider: FrontingCdnProvider,
        fullScan: Boolean,
        sniDomain: String,
        emptySni: Boolean,
        meekHost: String,
        customCidr: String,
    ) -> Unit,
    onStopScan: () -> Unit,
    onSelectScannedIp: (ip: String, provider: FrontingCdnProvider) -> Unit,
    onImportCleanIpsFile: (uri: Uri) -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme

    val importIpsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) onImportCleanIpsFile(uri)
    }

    var domainEnabled by remember(settings.domainFrontingEnabled) { mutableStateOf(settings.domainFrontingEnabled) }
    var ipEnabled by remember(settings.ipFrontingEnabled) { mutableStateOf(settings.ipFrontingEnabled) }
    var provider by remember(settings.frontingCdnProvider) { mutableStateOf(settings.frontingCdnProvider) }
    var sniDomain by remember(settings.frontingSniDomain) { mutableStateOf(settings.frontingSniDomain) }
    var emptySni by remember(settings.frontingEmptySni) { mutableStateOf(settings.frontingEmptySni) }
    var meekHost by remember(settings.frontingMeekHost) { mutableStateOf(settings.frontingMeekHost) }
    var cleanIp by remember(settings.frontingCleanIp) { mutableStateOf(settings.frontingCleanIp) }
    var customCidr by remember(settings.frontingCustomCidr) { mutableStateOf(settings.frontingCustomCidr) }

    fun persist(
        dom: Boolean = domainEnabled,
        ip: Boolean = ipEnabled,
        cdn: FrontingCdnProvider = provider,
        sni: String = sniDomain,
        empty: Boolean = emptySni,
        meek: String = meekHost,
        selectedIp: String = cleanIp,
        cidr: String = customCidr,
    ) {
        onSaveFronting(dom, ip, cdn, sni, empty, meek, selectedIp, cidr)
    }

    val anyFrontingEnabled = domainEnabled || ipEnabled
    val bothFrontingEnabled = domainEnabled && ipEnabled

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = cs.surfaceContainer,
        border = BorderStroke(
            1.dp,
            when {
                bothFrontingEnabled -> cs.tertiary.copy(alpha = 0.7f)
                anyFrontingEnabled -> cs.primary.copy(alpha = 0.55f)
                else -> cs.outline.copy(alpha = 0.5f)
            },
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Section Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = PhoenixIcons.Security,
                    contentDescription = strings.frontingSectionTitle,
                    tint = if (bothFrontingEnabled) cs.tertiary else cs.primary,
                    modifier = Modifier.size(24.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.frontingSectionTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = cs.onSurface,
                    )
                    Text(
                        text = strings.frontingSectionSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }

            // Combined Mode Indicator when BOTH are ON simultaneously
            AnimatedVisibility(visible = bothFrontingEnabled) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = cs.tertiaryContainer,
                    border = BorderStroke(1.dp, cs.tertiary.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = cs.tertiary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = strings.bothFrontingActiveBadge,
                            style = MaterialTheme.typography.labelLarge,
                            color = cs.onTertiaryContainer,
                        )
                    }
                }
            }

            // Simultaneous Independent Switches: Domain Fronting & IP Fronting
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = cs.surfaceContainerHigh,
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = strings.enableDomainFronting,
                            style = MaterialTheme.typography.titleSmall,
                            color = cs.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = domainEnabled,
                            onCheckedChange = { checked ->
                                domainEnabled = checked
                                persist(dom = checked)
                            },
                            modifier = Modifier.testTag("domain_fronting_switch"),
                        )
                    }

                    HorizontalDivider(color = cs.outline.copy(alpha = 0.35f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = strings.enableIpFronting,
                            style = MaterialTheme.typography.titleSmall,
                            color = cs.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = ipEnabled,
                            onCheckedChange = { checked ->
                                ipEnabled = checked
                                persist(ip = checked)
                            },
                            modifier = Modifier.testTag("ip_fronting_switch"),
                        )
                    }
                }
            }

            AnimatedVisibility(visible = anyFrontingEnabled) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    // CDN Provider Selector (Akamai / Fastly / Azure)
                    Text(
                        text = strings.cdnProviderLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = cs.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FrontingCdnProvider.entries.forEach { cdn ->
                            FilterChip(
                                selected = provider == cdn,
                                onClick = {
                                    provider = cdn
                                    val newSni = cdn.defaultSni
                                    sniDomain = newSni
                                    if (cdn != FrontingCdnProvider.FASTLY && emptySni) {
                                        emptySni = false
                                    }
                                    persist(cdn = cdn, sni = newSni, empty = if (cdn != FrontingCdnProvider.FASTLY) false else emptySni)
                                },
                                label = {
                                    Text(
                                        text = cdn.label,
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                },
                                modifier = Modifier.testTag("cdn_chip_${cdn.name.lowercase()}"),
                            )
                        }
                    }

                    // Provider Scan Strategy Tip
                    val providerTip = when (provider) {
                        FrontingCdnProvider.AKAMAI -> strings.scanTipAkamai
                        FrontingCdnProvider.FASTLY -> strings.scanTipFastly
                        FrontingCdnProvider.AZURE -> strings.scanTipAzure
                        FrontingCdnProvider.CLOUDFRONT -> strings.scanTipCloudFront
                        FrontingCdnProvider.GOOGLE_CDN -> strings.scanTipGoogleCdn
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = cs.primaryContainer.copy(alpha = 0.35f),
                        border = BorderStroke(1.dp, cs.primary.copy(alpha = 0.3f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = providerTip,
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurface,
                            modifier = Modifier.padding(10.dp),
                        )
                    }

                    // Domain Fronting Configuration (SNI, Empty SNI for Fastly, meekFrontingHost)
                    if (domainEnabled || ipEnabled) {
                        if (provider == FrontingCdnProvider.FASTLY) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = strings.emptySniFastlyLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(
                                    checked = emptySni,
                                    onCheckedChange = { checked ->
                                        emptySni = checked
                                        persist(empty = checked)
                                    },
                                    modifier = Modifier.testTag("empty_sni_switch"),
                                )
                            }
                        }

                        if (!emptySni) {
                            OutlinedTextField(
                                value = sniDomain,
                                onValueChange = { value ->
                                    sniDomain = value
                                    persist(sni = value)
                                },
                                label = { Text(strings.sniDomainLabel) },
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("fronting_sni_input"),
                            )

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                provider.sniPresets.forEach { preset ->
                                    SuggestionChip(
                                        onClick = {
                                            sniDomain = preset
                                            persist(sni = preset)
                                        },
                                        label = {
                                            Text(
                                                text = preset,
                                                fontFamily = MonoFontFamily,
                                                fontSize = 11.sp,
                                            )
                                        },
                                    )
                                }
                            }
                        }

                        OutlinedTextField(
                            value = meekHost,
                            onValueChange = { value ->
                                meekHost = value
                                persist(meek = value)
                            },
                            label = { Text(strings.meekFrontingHostLabel) },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("meek_host_input"),
                        )
                    }

                    // IP Fronting + Real Anycast CDN IP Scanner
                    if (ipEnabled) {
                        HorizontalDivider(color = cs.outline.copy(alpha = 0.35f))

                        OutlinedTextField(
                            value = cleanIp,
                            onValueChange = { value ->
                                cleanIp = value
                                persist(selectedIp = value)
                            },
                            label = { Text(strings.cleanFrontingIpLabel) },
                            leadingIcon = {
                                Icon(
                                    imageVector = PhoenixIcons.Dns,
                                    contentDescription = null,
                                    tint = cs.tertiary,
                                )
                            },
                            minLines = 1,
                            maxLines = 4,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("clean_fronting_ip_input"),
                        )

                        OutlinedButton(
                            onClick = { importIpsLauncher.launch(arrayOf("text/plain", "*/*")) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("import_clean_ips_button"),
                        ) {
                            Icon(
                                imageVector = PhoenixIcons.FileOpen,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(strings.importCleanIpsBtn)
                        }

                        OutlinedTextField(
                            value = customCidr,
                            onValueChange = { value ->
                                customCidr = value
                                persist(cidr = value)
                            },
                            label = { Text(strings.customCidrOptionalLabel) },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("custom_cidr_input"),
                        )

                        // Priority CIDR chips for quick inspection
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            provider.priorityCidrs.forEach { cidr ->
                                SuggestionChip(
                                    onClick = {
                                        customCidr = cidr
                                        persist(cidr = cidr)
                                    },
                                    label = {
                                        Text(
                                            text = cidr,
                                            fontFamily = MonoFontFamily,
                                            fontSize = 11.sp,
                                        )
                                    },
                                )
                            }
                        }

                        // Scanner Control Buttons
                        if (scanProgress.isScanning) {
                            Button(
                                onClick = onStopScan,
                                colors = ButtonDefaults.buttonColors(containerColor = cs.error),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("stop_scan_button"),
                            ) {
                                Icon(
                                    imageVector = PhoenixIcons.Stop,
                                    contentDescription = strings.stopScanBtn,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(strings.stopScanBtn)
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(
                                    onClick = {
                                        onStartScan(provider, false, sniDomain, emptySni, meekHost, customCidr)
                                    },
                                    modifier = Modifier
                                        .weight(1.2f)
                                        .testTag("scan_priority_button"),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                                ) {
                                    Icon(
                                        imageVector = PhoenixIcons.Radar,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = strings.scanPriorityRangesBtn,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        onStartScan(provider, true, sniDomain, emptySni, meekHost, customCidr)
                                    },
                                    modifier = Modifier
                                        .weight(0.9f)
                                        .testTag("scan_all_button"),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp),
                                ) {
                                    Text(
                                        text = strings.scanAllRangesBtn,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }

                        // Live Scan Progress Bar
                        if (scanProgress.isScanning || scanProgress.totalCount > 0) {
                            val progressFraction = if (scanProgress.totalCount > 0) {
                                scanProgress.scannedCount.toFloat() / scanProgress.totalCount.toFloat()
                            } else 0f

                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                LinearProgressIndicator(
                                    progress = { progressFraction.coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp),
                                    color = cs.tertiary,
                                )
                                Text(
                                    text = String.format(
                                        strings.scanningProgressFormat,
                                        scanProgress.scannedCount,
                                        scanProgress.totalCount,
                                        scanProgress.cleanCount,
                                    ) + if (scanProgress.isScanning && scanProgress.currentIp.isNotBlank()) " • ${scanProgress.currentIp}" else "",
                                    fontFamily = MonoFontFamily,
                                    fontSize = 11.sp,
                                    color = cs.onSurfaceVariant,
                                )
                            }
                        }

                        // Discovered Clean IPs List
                        if (scanProgress.results.isNotEmpty()) {
                            Text(
                                text = strings.scanResultsTitle,
                                style = MaterialTheme.typography.labelLarge,
                                color = cs.onSurface,
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                scanProgress.results.take(12).forEach { result ->
                                    ScannedIpRow(
                                        result = result,
                                        isSelected = result.ip in settings.parsedCleanFrontingIps(),
                                        useLabel = strings.useThisIpBtn,
                                        activeLabel = strings.activeIpBadge,
                                        onSelect = {
                                            cleanIp = result.ip
                                            onSelectScannedIp(result.ip, result.provider)
                                        },
                                    )
                                }
                            }
                        } else if (!scanProgress.isScanning) {
                            Text(
                                text = strings.noCleanIpsYet,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScannedIpRow(
    result: ScannedIpResult,
    isSelected: Boolean,
    useLabel: String,
    activeLabel: String,
    onSelect: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val latencyColor = when {
        result.latencyMs <= 250L -> cs.tertiary
        result.latencyMs <= 600L -> cs.secondary
        else -> cs.primary
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isSelected) cs.tertiaryContainer.copy(alpha = 0.5f) else cs.surfaceContainerHigh,
        border = BorderStroke(
            1.dp,
            if (isSelected) cs.tertiary else cs.outline.copy(alpha = 0.4f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = result.ip,
                        fontFamily = MonoFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        color = cs.onSurface,
                    )
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = latencyColor.copy(alpha = 0.16f),
                    ) {
                        Text(
                            text = "${result.latencyMs}ms",
                            fontFamily = MonoFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 10.sp,
                            color = latencyColor,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = cs.surfaceContainer,
                    ) {
                        Text(
                            text = "HTTP ${result.httpStatus}",
                            fontFamily = MonoFontFamily,
                            fontSize = 10.sp,
                            color = cs.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
                Text(
                    text = "${result.provider.label} • ${result.cidr}",
                    fontFamily = MonoFontFamily,
                    fontSize = 10.5.sp,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            OutlinedButton(
                onClick = onSelect,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    text = if (isSelected) activeLabel else useLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isSelected) cs.tertiary else cs.primary,
                )
            }
        }
    }
}
