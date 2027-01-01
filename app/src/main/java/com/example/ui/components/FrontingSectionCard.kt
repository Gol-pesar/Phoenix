package com.example.ui.components

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.example.ui.theme.PhoenixIcons
import kotlin.math.roundToInt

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
    onSaveMultiConnection: (enabled: Boolean, count: Int) -> Unit,
    onStartScan: (
        provider: FrontingCdnProvider,
        fullScan: Boolean,
        sniDomain: String,
        emptySni: Boolean,
        meekHost: String,
        customCidr: String,
        ipv6Only: Boolean,
    ) -> Unit,
    onStopScan: () -> Unit,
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
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme
    val context = androidx.compose.ui.platform.LocalContext.current
    val deviceMaxTunnels = remember(context) {
        com.example.data.AutoModeOptimizer.detectDeviceProfile(context).maxParallelTunnels.coerceIn(4, 24)
    }
    val deviceHasIpv6 = remember(context) {
        com.example.data.NetworkUtils.hasGlobalIpv6Connectivity(context)
    }

    val importIpsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) onImportCleanIpsFile(uri)
    }

    var domainEnabled by remember(settings.domainFrontingEnabled) { mutableStateOf(settings.domainFrontingEnabled) }
    var ipEnabled by remember(settings.ipFrontingEnabled) { mutableStateOf(settings.ipFrontingEnabled) }
    var multiEnabled by remember(settings.multiConnectionEnabled) { mutableStateOf(settings.multiConnectionEnabled) }
    var multiCount by remember(settings.multiConnectionCount, deviceMaxTunnels) {
        mutableIntStateOf(settings.multiConnectionCount.coerceIn(2, deviceMaxTunnels))
    }
    var provider by remember(settings.frontingCdnProvider) { mutableStateOf(settings.frontingCdnProvider) }
    var sniDomain by remember(settings.frontingSniDomain) { mutableStateOf(settings.frontingSniDomain) }
    var emptySni by remember(settings.frontingEmptySni) { mutableStateOf(settings.frontingEmptySni) }
    var meekHost by remember(settings.frontingMeekHost) { mutableStateOf(settings.frontingMeekHost) }
    var cleanIp by remember(settings.frontingCleanIp) { mutableStateOf(settings.frontingCleanIp) }
    var customCidr by remember(settings.frontingCustomCidr) { mutableStateOf(settings.frontingCustomCidr) }
    var ipScanConcurrency by remember(settings.ipScanConcurrency) {
        mutableIntStateOf(settings.ipScanConcurrency.coerceIn(20, 1000))
    }
    var ipScanTimeoutMs by remember(settings.ipScanTimeoutMs) {
        mutableIntStateOf(settings.ipScanTimeoutMs.coerceIn(0, 10_000))
    }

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

    val anyFrontingEnabled = domainEnabled || ipEnabled || multiEnabled
    val bothFrontingEnabled = domainEnabled && ipEnabled
    val activeCleanIps = settings.parsedCleanFrontingIps()

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 0. Akamai IPv6 Controls (Use IPv6 + Prioritize IPv6)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = cs.surfaceContainer,
            border = BorderStroke(
                1.dp,
                if (settings.useIpv6Enabled) cs.tertiary.copy(alpha = 0.6f) else cs.outline.copy(alpha = 0.4f),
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
                            .background(if (settings.useIpv6Enabled) cs.tertiary.copy(alpha = 0.18f) else cs.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "v6",
                            fontFamily = MonoFontFamily,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 14.sp,
                            color = if (settings.useIpv6Enabled) cs.tertiary else cs.onSurfaceVariant,
                        )
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = strings.useIpv6Title,
                                style = MaterialTheme.typography.titleMedium,
                                color = cs.onSurface,
                            )
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = if (deviceHasIpv6) cs.tertiaryContainer else cs.surfaceContainerHigh,
                            ) {
                                Text(
                                    text = if (deviceHasIpv6) strings.ipv6StatusActive else strings.ipv6StatusUnavailable,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (deviceHasIpv6) cs.onTertiaryContainer else cs.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                        Text(
                            text = strings.useIpv6Subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.useIpv6Enabled,
                        onCheckedChange = { checked -> onSetUseIpv6(checked) },
                        modifier = Modifier.testTag("use_ipv6_switch"),
                    )
                }

                AnimatedVisibility(visible = settings.useIpv6Enabled) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        HorizontalDivider(color = cs.outline.copy(alpha = 0.25f))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = strings.prioritizeIpv6Title,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = cs.onSurface,
                                )
                                Text(
                                    text = strings.prioritizeIpv6Subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = settings.prioritizeIpv6Enabled,
                                onCheckedChange = { checked -> onSetPrioritizeIpv6(checked) },
                                modifier = Modifier.testTag("prioritize_ipv6_switch"),
                            )
                        }
                    }
                }
            }
        }

        // 1. Dedicated Multi-Connection Booster Card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = cs.surfaceContainer,
            border = BorderStroke(
                1.dp,
                if (multiEnabled) cs.secondary.copy(alpha = 0.65f) else cs.outline.copy(alpha = 0.4f),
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
                            .background(if (multiEnabled) cs.secondary.copy(alpha = 0.18f) else cs.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.Bolt,
                            contentDescription = strings.multiConnTitle,
                            tint = if (multiEnabled) cs.secondary else cs.onSurfaceVariant,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = strings.multiConnTitle,
                            style = MaterialTheme.typography.titleMedium,
                            color = cs.onSurface,
                        )
                        Text(
                            text = strings.multiConnSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = multiEnabled,
                        onCheckedChange = { checked ->
                            multiEnabled = checked
                            onSaveMultiConnection(checked, multiCount)
                            if (checked && !ipEnabled) {
                                ipEnabled = true
                                persist(ip = true)
                            }
                        },
                        modifier = Modifier.testTag("multi_connection_switch"),
                    )
                }

                AnimatedVisibility(visible = multiEnabled) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = String.format(strings.multiConnCountLabel, multiCount) + " (Max ${deviceMaxTunnels}x)",
                                style = MaterialTheme.typography.labelLarge,
                                color = cs.secondary,
                            )
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = cs.secondaryContainer.copy(alpha = 0.7f),
                            ) {
                                Text(
                                    text = "${activeCleanIps.size} IPs",
                                    fontFamily = MonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp,
                                    color = cs.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }

                        Slider(
                            value = multiCount.toFloat(),
                            onValueChange = { raw -> multiCount = raw.roundToInt().coerceIn(2, deviceMaxTunnels) },
                            onValueChangeFinished = { onSaveMultiConnection(multiEnabled, multiCount) },
                            valueRange = 2f..deviceMaxTunnels.toFloat(),
                            steps = (deviceMaxTunnels - 3).coerceAtLeast(0),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("multi_connection_slider"),
                        )

                        if (scanProgress.results.size >= 2) {
                            FilledTonalButton(
                                onClick = { onSelectTopScannedIps(multiCount) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("pick_top_clean_ips_button"),
                            ) {
                                Icon(
                                    imageVector = PhoenixIcons.Bolt,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(String.format(strings.useTopCleanIpsBtn, multiCount))
                            }
                        }
                    }
                }
            }
        }

        // 2. Domain Fronting, IP Fronting & Clean IP Scanner Card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = cs.surfaceContainer,
            border = BorderStroke(
                1.dp,
                when {
                    bothFrontingEnabled -> cs.tertiary.copy(alpha = 0.65f)
                    anyFrontingEnabled -> cs.primary.copy(alpha = 0.5f)
                    else -> cs.outline.copy(alpha = 0.4f)
                },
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
                            .background(if (anyFrontingEnabled) cs.primary.copy(alpha = 0.16f) else cs.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.Security,
                            contentDescription = strings.frontingSectionTitle,
                            tint = if (bothFrontingEnabled) cs.tertiary else cs.primary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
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

                AnimatedVisibility(visible = bothFrontingEnabled) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = cs.tertiaryContainer,
                        border = BorderStroke(1.dp, cs.tertiary.copy(alpha = 0.45f)),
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

                // Switches
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = cs.surfaceContainerHigh,
                ) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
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

                        HorizontalDivider(color = cs.outline.copy(alpha = 0.3f))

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
                                    selected = true,
                                    onClick = {
                                        provider = cdn
                                        persist(cdn = cdn, empty = false)
                                    },
                                    label = {
                                        Text(
                                            text = "${cdn.label} Only",
                                            style = MaterialTheme.typography.labelLarge,
                                        )
                                    },
                                    modifier = Modifier.testTag("cdn_chip_${cdn.name.lowercase()}"),
                                )
                            }
                        }

                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = cs.primaryContainer.copy(alpha = 0.32f),
                            border = BorderStroke(1.dp, cs.primary.copy(alpha = 0.25f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = strings.scanTipAkamai,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurface,
                                modifier = Modifier.padding(11.dp),
                            )
                        }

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
                            SuggestionChip(
                                onClick = {
                                    val allMulti = "ALL"
                                    sniDomain = allMulti
                                    persist(sni = allMulti)
                                },
                                label = {
                                    Text(
                                        text = "ALL Akamai + IR (${provider.allScanSnis.size})",
                                        fontFamily = MonoFontFamily,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 11.sp,
                                    )
                                },
                                modifier = Modifier.testTag("sni_preset_all_akamai_ir"),
                            )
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

                        if (provider.iranSniPresets.isNotEmpty()) {
                            Text(
                                text = "Akamai Iran SNIs (${provider.iranSniPresets.size} — BuiltWith)",
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                            )
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                items(provider.iranSniPresets, key = { it }) { iranSni ->
                                    SuggestionChip(
                                        onClick = {
                                            sniDomain = iranSni
                                            persist(sni = iranSni)
                                        },
                                        label = {
                                            Text(
                                                text = iranSni,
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

                        // IP Fronting + Clean IP Scanner + Per-IP Upload Test
                        if (ipEnabled || multiEnabled) {
                            HorizontalDivider(color = cs.outline.copy(alpha = 0.3f))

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

                            // Akamai IPv6 Ranges for testing & scanning
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = strings.akamaiIpv6RangesTitle,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = cs.tertiary,
                                    )
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = cs.tertiaryContainer,
                                    ) {
                                        Text(
                                            text = "IPv6 • ${provider.ipv6Cidrs.size}",
                                            fontFamily = MonoFontFamily,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 10.sp,
                                            color = cs.onTertiaryContainer,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    provider.ipv6Cidrs.forEachIndexed { idx, ipv6Cidr ->
                                        val isChosen = customCidr.trim().equals(ipv6Cidr, ignoreCase = true)
                                        FilterChip(
                                            selected = isChosen,
                                            onClick = {
                                                val next = if (isChosen) "" else ipv6Cidr
                                                customCidr = next
                                                persist(cidr = next)
                                            },
                                            label = {
                                                Text(
                                                    text = ipv6Cidr,
                                                    fontFamily = MonoFontFamily,
                                                    fontSize = 11.sp,
                                                )
                                            },
                                            modifier = Modifier.testTag("ipv6_cidr_chip_$idx"),
                                        )
                                    }
                                }
                            }

                            // Configurable IP Scan Count (20..1000, default 200) & Timeout (0ms..10s, default 1000ms)
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = cs.surfaceContainerHigh,
                                border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.3f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    // 1) IP Scan Count control (20..1000, default 200 across diverse ranges)
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = String.format(strings.ipScanConcurrencyLabel, ipScanConcurrency),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = cs.primary,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = cs.primaryContainer,
                                        ) {
                                            Text(
                                                text = "$ipScanConcurrency IP",
                                                fontFamily = MonoFontFamily,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 11.sp,
                                                color = cs.onPrimaryContainer,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                            )
                                        }
                                    }

                                    Slider(
                                        value = ipScanConcurrency.toFloat(),
                                        onValueChange = { raw ->
                                            val snapped = ((raw / 20f).roundToInt() * 20).coerceIn(20, 1000)
                                            ipScanConcurrency = snapped
                                        },
                                        onValueChangeFinished = {
                                            onSaveIpScanConcurrency(ipScanConcurrency)
                                        },
                                        valueRange = 20f..1000f,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("ip_scan_concurrency_slider"),
                                    )

                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        listOf(50, 100, 200, 300, 500, 1000).forEach { preset ->
                                            FilterChip(
                                                selected = ipScanConcurrency == preset,
                                                onClick = {
                                                    ipScanConcurrency = preset
                                                    onSaveIpScanConcurrency(preset)
                                                },
                                                label = {
                                                    Text(
                                                        text = preset.toString(),
                                                        fontFamily = MonoFontFamily,
                                                        style = MaterialTheme.typography.labelMedium,
                                                    )
                                                },
                                                modifier = Modifier.testTag("scan_concurrency_chip_$preset"),
                                            )
                                        }
                                    }

                                    HorizontalDivider(color = cs.outline.copy(alpha = 0.2f))

                                    // 2) IP Scan Timeout control (0ms..10,000ms, default 1000ms = 1s)
                                    val formattedTimeout = when {
                                        ipScanTimeoutMs == 0 -> strings.ipScanTimeoutUnlimited
                                        ipScanTimeoutMs < 1000 -> "${ipScanTimeoutMs}ms"
                                        ipScanTimeoutMs % 1000 == 0 -> "${ipScanTimeoutMs / 1000}s (${ipScanTimeoutMs}ms)"
                                        else -> String.format("%.1fs (%dms)", ipScanTimeoutMs / 1000f, ipScanTimeoutMs)
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = strings.ipScanTimeoutLabel,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = cs.primary,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = cs.tertiaryContainer,
                                        ) {
                                            Text(
                                                text = formattedTimeout,
                                                fontFamily = MonoFontFamily,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 11.sp,
                                                color = cs.onTertiaryContainer,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                            )
                                        }
                                    }

                                    Slider(
                                        value = ipScanTimeoutMs.toFloat(),
                                        onValueChange = { raw ->
                                            val snapped = ((raw / 100f).roundToInt() * 100).coerceIn(0, 10_000)
                                            ipScanTimeoutMs = snapped
                                        },
                                        onValueChangeFinished = {
                                            onSaveIpScanTimeoutMs(ipScanTimeoutMs)
                                        },
                                        valueRange = 0f..10_000f,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("ip_scan_timeout_slider"),
                                    )

                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        listOf(
                                            0 to "0ms",
                                            500 to "500ms",
                                            1_000 to "1s",
                                            2_000 to "2s",
                                            5_000 to "5s",
                                            10_000 to "10s",
                                        ).forEach { (presetMs, chipLabel) ->
                                            FilterChip(
                                                selected = ipScanTimeoutMs == presetMs,
                                                onClick = {
                                                    ipScanTimeoutMs = presetMs
                                                    onSaveIpScanTimeoutMs(presetMs)
                                                },
                                                label = {
                                                    Text(
                                                        text = chipLabel,
                                                        fontFamily = MonoFontFamily,
                                                        style = MaterialTheme.typography.labelMedium,
                                                    )
                                                },
                                                modifier = Modifier.testTag("scan_timeout_chip_$presetMs"),
                                            )
                                        }
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = strings.ipScanAutoDefaultHint,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (settings.ipScanCustomized || ipScanConcurrency != 200 || ipScanTimeoutMs != 1000) {
                                            TextButton(
                                                onClick = {
                                                    ipScanConcurrency = 200
                                                    ipScanTimeoutMs = 1000
                                                    onResetIpScanDefaults()
                                                },
                                                modifier = Modifier.testTag("reset_ip_scan_defaults_button"),
                                            ) {
                                                Text(
                                                    text = strings.ipScanResetDefaultsBtn,
                                                    style = MaterialTheme.typography.labelSmall,
                                                )
                                            }
                                        }
                                    }
                                }
                            }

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
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Button(
                                            onClick = {
                                                onStartScan(provider, false, sniDomain, emptySni, meekHost, customCidr, false)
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
                                                onStartScan(provider, true, sniDomain, emptySni, meekHost, customCidr, false)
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

                                    FilledTonalButton(
                                        onClick = {
                                            onStartScan(provider, false, sniDomain, emptySni, meekHost, customCidr, true)
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("scan_ipv6_button"),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.Radar,
                                            contentDescription = strings.scanIpv6RangesBtn,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = strings.scanIpv6RangesBtn,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }

                            if (scanProgress.isScanning || scanProgress.totalCount > 0) {
                                val progressFraction = if (scanProgress.totalCount > 0) {
                                    scanProgress.scannedCount.toFloat() / scanProgress.totalCount.toFloat()
                                } else 0f

                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    LinearProgressIndicator(
                                        progress = { progressFraction.coerceIn(0f, 1f) },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(6.dp)
                                            .clip(RoundedCornerShape(50)),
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

                            if (scanProgress.results.isNotEmpty()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = strings.scanResultsTitle,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = cs.onSurface,
                                    )
                                    OutlinedButton(
                                        onClick = onTestAllIpUploads,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                        modifier = Modifier.testTag("test_all_uploads_button"),
                                    ) {
                                        Icon(
                                            imageVector = PhoenixIcons.CloudUpload,
                                            contentDescription = strings.testAllUploadsBtn,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(Modifier.width(5.dp))
                                        Text(
                                            text = strings.testAllUploadsBtn,
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    }
                                }

                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    scanProgress.results.take(12).forEach { result ->
                                        ScannedIpRow(
                                            result = result,
                                            isSelected = result.ip in activeCleanIps,
                                            useLabel = strings.useThisIpBtn,
                                            activeLabel = strings.activeIpBadge,
                                            uploadBtnLabel = strings.uploadTestBtn,
                                            uploadTestingLabel = strings.uploadTestingLabel,
                                            uploadFailedLabel = strings.uploadFailedLabel,
                                            onSelect = { onToggleScannedIp(result.ip, result.provider) },
                                            onTestUpload = { onTestIpUploadSpeed(result.ip) },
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
}

@Composable
private fun ScannedIpRow(
    result: ScannedIpResult,
    isSelected: Boolean,
    useLabel: String,
    activeLabel: String,
    uploadBtnLabel: String,
    uploadTestingLabel: String,
    uploadFailedLabel: String,
    onSelect: () -> Unit,
    onTestUpload: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val latencyColor = when {
        result.latencyMs <= 250L -> cs.tertiary
        result.latencyMs <= 600L -> cs.secondary
        else -> cs.primary
    }

    val uploadLabelText = result.uploadSpeedKbps?.let { kbps ->
        if (kbps >= 1024L) {
            "↑ ${"%.1f".format(kbps / 1024.0)} MB/s"
        } else {
            "↑ $kbps KB/s"
        }
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isSelected) cs.tertiaryContainer.copy(alpha = 0.45f) else cs.surfaceContainerHigh,
        border = BorderStroke(
            1.dp,
            if (isSelected) cs.tertiary else cs.outline.copy(alpha = 0.35f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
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
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (result.ip.contains(':')) {
                            Surface(
                                shape = RoundedCornerShape(5.dp),
                                color = cs.tertiaryContainer,
                            ) {
                                Text(
                                    text = "IPv6",
                                    fontFamily = MonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 9.5.sp,
                                    color = cs.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                                )
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(5.dp),
                            color = latencyColor.copy(alpha = 0.16f),
                        ) {
                            Text(
                                text = "${result.latencyMs}ms",
                                fontFamily = MonoFontFamily,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 10.sp,
                                color = latencyColor,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                            )
                        }
                        if (uploadLabelText != null) {
                            Surface(
                                shape = RoundedCornerShape(5.dp),
                                color = cs.primary.copy(alpha = 0.18f),
                            ) {
                                Text(
                                    text = uploadLabelText,
                                    fontFamily = MonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 10.sp,
                                    color = cs.primary,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        } else if (result.uploadError != null) {
                            Surface(
                                shape = RoundedCornerShape(5.dp),
                                color = cs.errorContainer,
                            ) {
                                Text(
                                    text = uploadFailedLabel,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 10.sp,
                                    color = cs.error,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    val sniSuffix = if (result.matchedSni.isNotBlank()) " • ${result.matchedSni}" else ""
                    Text(
                        text = "${result.provider.label} • HTTP ${result.httpStatus}$sniSuffix • ${result.cidr}",
                        fontFamily = MonoFontFamily,
                        fontSize = 10.5.sp,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onTestUpload,
                    enabled = !result.isTestingUpload,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("upload_test_ip_${result.ip}"),
                ) {
                    if (result.isTestingUpload) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = uploadTestingLabel,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    } else {
                        Icon(
                            imageVector = PhoenixIcons.CloudUpload,
                            contentDescription = uploadBtnLabel,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = uploadBtnLabel,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }

                if (isSelected) {
                    FilledTonalButton(
                        onClick = onSelect,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = cs.tertiary,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = activeLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = cs.tertiary,
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = onSelect,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = useLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = cs.primary,
                        )
                    }
                }
            }
        }
    }
}
