package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.DnsHunterEngine
import com.example.data.DnsHunterProgress
import com.example.data.DnsHunterResolverResult
import com.example.data.DnsResolverCategory
import com.example.i18n.LocalAppStrings
import com.example.model.PhoenixSettings
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.PhoenixIcons

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DnsHunterSectionCard(
    settings: PhoenixSettings,
    dnsHunterProgress: DnsHunterProgress,
    onSetAutoResolve: (Boolean) -> Unit,
    onUpdateCustomDns: (enabled: Boolean, servers: String) -> Unit,
    onToggleCustomDnsResolver: (String) -> Unit,
    onStartHunt: (targetDomains: String, customResolvers: String) -> Unit,
    onStopHunt: () -> Unit,
    onApplyAkamaiIps: () -> Unit,
    onConnectViaDnsResolver: (DnsHunterResolverResult) -> Unit,
    onConnectBestDnsBridge: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme

    var targetDomainText by remember {
        mutableStateOf(DnsHunterEngine.DEFAULT_AKAMAI_SNI_SUITE.joinToString(", "))
    }
    var customResolversInput by remember { mutableStateOf("") }
    var customDnsEnabled by remember(settings.customDnsEnabled) { mutableStateOf(settings.customDnsEnabled) }
    var customDnsServersText by remember(settings.customDnsServers) { mutableStateOf(settings.customDnsServers) }
    val selectedDnsSet = remember(settings.customDnsServers) { settings.parsedCustomDnsServers().toSet() }
    val winningResolversCount = remember(dnsHunterProgress.resolverResults) {
        dnsHunterProgress.resolverResults.count { it.hasAkamaiPath }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = cs.surfaceContainer,
        border = BorderStroke(
            1.dp,
            if (dnsHunterProgress.isHunting || settings.customDnsEnabled || settings.dnsHunterAutoResolveEnabled) {
                cs.tertiary.copy(alpha = 0.55f)
            } else {
                cs.outline.copy(alpha = 0.4f)
            },
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Card Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(cs.tertiary.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PhoenixIcons.Dns,
                        contentDescription = strings.dnsHunterTitle,
                        tint = cs.tertiary,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = strings.dnsHunterTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = cs.onSurface,
                    )
                    Text(
                        text = strings.dnsHunterSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }

            // Toggle 1: Auto-Bridge Akamai through responding DNS during Auto & Manual Connect
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(cs.surfaceContainerHigh.copy(alpha = 0.65f))
                    .clickable { onSetAutoResolve(!settings.dnsHunterAutoResolveEnabled) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = strings.dnsHunterAutoTitle,
                        style = MaterialTheme.typography.labelLarge,
                        color = cs.onSurface,
                    )
                    Text(
                        text = strings.dnsHunterAutoSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.dnsHunterAutoResolveEnabled,
                    onCheckedChange = onSetAutoResolve,
                    modifier = Modifier.testTag("dns_hunter_auto_switch"),
                )
            }

            // Toggle 2: Apply selected DNS Hunter resolvers inside VPN Tunnel & Anti-DPI Proxy
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(cs.surfaceContainerHigh.copy(alpha = 0.65f))
                    .clickable {
                        val next = !customDnsEnabled
                        customDnsEnabled = next
                        onUpdateCustomDns(next, customDnsServersText)
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = strings.dnsHunterCustomDnsTitle,
                        style = MaterialTheme.typography.labelLarge,
                        color = cs.onSurface,
                    )
                    Text(
                        text = strings.dnsHunterCustomDnsSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = customDnsEnabled,
                    onCheckedChange = { checked ->
                        customDnsEnabled = checked
                        onUpdateCustomDns(checked, customDnsServersText)
                    },
                    modifier = Modifier.testTag("custom_dns_switch"),
                )
            }

            AnimatedVisibility(visible = customDnsEnabled) {
                OutlinedTextField(
                    value = customDnsServersText,
                    onValueChange = { value ->
                        customDnsServersText = value
                        onUpdateCustomDns(customDnsEnabled, value)
                    },
                    label = { Text("DNS (e.g. 217.218.127.127, 178.22.122.100)") },
                    minLines = 1,
                    maxLines = 3,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_dns_servers_input"),
                )
            }

            HorizontalDivider(color = cs.outline.copy(alpha = 0.25f))

            // Step 1: Select Akamai SNIs to ping across DNS servers (multi-select toggle chips)
            Text(
                text = strings.dnsHunterSniStepLabel,
                style = MaterialTheme.typography.labelMedium,
                color = cs.primary,
                fontWeight = FontWeight.SemiBold,
            )

            val selectedSnis = remember(targetDomainText) {
                targetDomainText
                    .split(',', ';', '\n', ' ')
                    .map { it.trim().lowercase() }
                    .filter { it.isNotEmpty() }
                    .distinct()
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DnsHunterEngine.QUICK_AKAMAI_DOMAINS.forEach { domain ->
                    val isIncluded = selectedSnis.any { it.equals(domain, ignoreCase = true) }
                    FilterChip(
                        selected = isIncluded,
                        onClick = {
                            val next = if (isIncluded) {
                                val remaining = selectedSnis.filterNot { it.equals(domain, ignoreCase = true) }
                                if (remaining.isEmpty()) listOf(domain) else remaining
                            } else {
                                (selectedSnis + domain).distinct()
                            }
                            targetDomainText = next.joinToString(", ")
                        },
                        label = {
                            Text(
                                text = domain,
                                fontFamily = MonoFontFamily,
                                fontSize = 11.sp,
                            )
                        },
                        modifier = Modifier.testTag("dns_hunter_domain_chip_$domain"),
                    )
                }
            }

            OutlinedTextField(
                value = targetDomainText,
                onValueChange = { targetDomainText = it },
                label = { Text(strings.dnsHunterDomainLabel) },
                minLines = 1,
                maxLines = 2,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("dns_hunter_domain_input"),
            )

            OutlinedTextField(
                value = customResolversInput,
                onValueChange = { customResolversInput = it },
                label = { Text(strings.dnsHunterCustomResolversLabel) },
                placeholder = { Text("217.218.127.127, 85.15.1.14, 185.55.226.0/24", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("dns_hunter_custom_resolvers_input"),
            )

            // Start / Stop DNS Hunter Button
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (dnsHunterProgress.isHunting) {
                    OutlinedButton(
                        onClick = onStopHunt,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("stop_dns_hunter_button"),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.error),
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.Stop,
                            contentDescription = strings.dnsHunterStopBtn,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(strings.dnsHunterStopBtn)
                    }
                } else {
                    Button(
                        onClick = { onStartHunt(targetDomainText, customResolversInput) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("start_dns_hunter_button"),
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.Radar,
                            contentDescription = strings.dnsHunterStartBtn,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(strings.dnsHunterStartBtn)
                    }
                }
            }

            // Live Progress & Stats
            AnimatedVisibility(
                visible = dnsHunterProgress.isHunting ||
                    dnsHunterProgress.resolverResults.isNotEmpty() ||
                    dnsHunterProgress.verifiedAkamaiIps.isNotEmpty(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (dnsHunterProgress.isHunting) {
                        val phaseText = if (dnsHunterProgress.phase == 2) {
                            String.format(
                                strings.dnsHunterPhaseEdges,
                                dnsHunterProgress.testedAkamaiIps,
                                dnsHunterProgress.totalAkamaiIps.coerceAtLeast(1),
                            )
                        } else {
                            String.format(
                                strings.dnsHunterPhaseResolvers,
                                dnsHunterProgress.testedResolvers,
                                dnsHunterProgress.totalResolvers.coerceAtLeast(1),
                            )
                        }
                        val fraction = if (dnsHunterProgress.phase == 2 && dnsHunterProgress.totalAkamaiIps > 0) {
                            (dnsHunterProgress.testedAkamaiIps.toFloat() / dnsHunterProgress.totalAkamaiIps.toFloat()).coerceIn(0f, 1f)
                        } else if (dnsHunterProgress.totalResolvers > 0) {
                            (dnsHunterProgress.testedResolvers.toFloat() / dnsHunterProgress.totalResolvers.toFloat()).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            Text(
                                text = phaseText,
                                style = MaterialTheme.typography.labelMedium,
                                color = cs.primary,
                            )
                        }
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(4.dp)),
                        )
                    }

                    // Summary KPI Pills
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Surface(
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            color = cs.surfaceContainerHigh,
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = "$winningResolversCount",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontFamily = MonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    color = cs.tertiary,
                                )
                                Text(
                                    text = strings.dnsHunterCleanResolversLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Surface(
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            color = cs.surfaceContainerHigh,
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = "${dnsHunterProgress.verifiedAkamaiIps.size}",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontFamily = MonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    color = cs.primary,
                                )
                                Text(
                                    text = strings.dnsHunterVerifiedAkamaiLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    // Primary CTA: Connect directly to Akamai through the top responding DNS servers!
                    if (winningResolversCount > 0) {
                        Button(
                            onClick = onConnectBestDnsBridge,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("connect_best_dns_bridge_button"),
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
                                text = String.format(
                                    strings.dnsHunterConnectBestDnsBtn,
                                    winningResolversCount.coerceAtMost(3),
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    // Secondary Action: Save verified live Akamai IPs without connecting immediately
                    if (dnsHunterProgress.verifiedAkamaiIps.isNotEmpty()) {
                        OutlinedButton(
                            onClick = onApplyAkamaiIps,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("apply_dns_hunter_ips_button"),
                        ) {
                            Text(
                                text = String.format(
                                    strings.dnsHunterApplyAkamaiIpsBtn,
                                    dnsHunterProgress.verifiedAkamaiIps.size,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        // Preview top verified live Akamai IPs with their matched SNI
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            dnsHunterProgress.verifiedAkamaiIps.take(6).forEach { edge ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = cs.primaryContainer.copy(alpha = 0.65f),
                                ) {
                                    Text(
                                        text = "${edge.ip} • ${edge.latencyMs}ms${if (edge.matchedSni.isNotBlank()) " (${edge.matchedSni})" else ""}",
                                        fontFamily = MonoFontFamily,
                                        fontSize = 10.sp,
                                        color = cs.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        }
                    }

                    // Top Responding DNS Resolvers List (up to 12 best, showing per-SNI pings & 1-tap Connect!)
                    if (dnsHunterProgress.resolverResults.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            dnsHunterProgress.resolverResults.take(12).forEach { resolver ->
                                DnsResolverResultRow(
                                    resolver = resolver,
                                    isSelected = resolver.ip in selectedDnsSet,
                                    onToggleSelect = { onToggleCustomDnsResolver(resolver.ip) },
                                    onConnectViaThisDns = { onConnectViaDnsResolver(resolver) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DnsResolverResultRow(
    resolver: DnsHunterResolverResult,
    isSelected: Boolean,
    onToggleSelect: () -> Unit,
    onConnectViaThisDns: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme
    val categoryTag = when (resolver.category) {
        DnsResolverCategory.IRAN_ISP -> "ISP"
        DnsResolverCategory.ANTI_SANCTION -> "IR-DNS"
        DnsResolverCategory.GLOBAL -> "GLOBAL"
        DnsResolverCategory.CUSTOM -> "CUSTOM"
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = if (isSelected) cs.secondaryContainer.copy(alpha = 0.45f) else cs.surfaceContainerHigh,
        border = BorderStroke(
            1.dp,
            when {
                resolver.isPoisoned -> cs.error.copy(alpha = 0.45f)
                resolver.hasAkamaiPath && isSelected -> cs.tertiary.copy(alpha = 0.75f)
                resolver.hasAkamaiPath -> cs.tertiary.copy(alpha = 0.35f)
                else -> cs.outline.copy(alpha = 0.2f)
            },
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = resolver.ip,
                            fontFamily = MonoFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            color = cs.onSurface,
                        )
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = cs.surfaceContainerHighest,
                        ) {
                            Text(
                                text = categoryTag,
                                fontFamily = MonoFontFamily,
                                fontSize = 9.sp,
                                color = cs.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                        if (resolver.hasAkamaiPath) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = cs.tertiaryContainer,
                            ) {
                                Text(
                                    text = String.format(
                                        strings.dnsHunterAkamaiPathBadge,
                                        resolver.cleanSniCount,
                                        resolver.totalSnisTested.coerceAtLeast(1),
                                    ),
                                    fontFamily = MonoFontFamily,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = cs.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                        }
                        Text(
                            text = "${resolver.latencyMs}ms",
                            fontFamily = MonoFontFamily,
                            fontSize = 11.sp,
                            color = if (resolver.isPoisoned) cs.error else cs.tertiary,
                        )
                    }
                    Text(
                        text = buildString {
                            append(resolver.name)
                            if (resolver.meekReadyCount > 0) {
                                append(" • MEEK ✓")
                            } else if (resolver.verifiedAkamaiCount > 0) {
                                append(" • ${resolver.verifiedAkamaiCount} TLS:443")
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (resolver.isPoisoned) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = cs.errorContainer,
                    ) {
                        Text(
                            text = strings.dnsHunterPoisonedBadge,
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            // Per-SNI ping pills: shows exactly WHICH Akamai SNIs pinged cleanly on this DNS!
            if (resolver.cleanSniHits.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    resolver.cleanSniHits.take(4).forEach { hit ->
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = cs.surfaceContainerHighest.copy(alpha = 0.85f),
                        ) {
                            Text(
                                text = "${hit.sni} ${hit.dnsLatencyMs}ms",
                                fontFamily = MonoFontFamily,
                                fontSize = 10.sp,
                                color = cs.onSurface,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }

            // Action Buttons for clean resolvers: one-tap Connect via this DNS + Select toggle
            if (!resolver.isPoisoned && resolver.hasAkamaiPath) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = onConnectViaThisDns,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("connect_via_dns_${resolver.ip}"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cs.tertiary,
                            contentColor = cs.onTertiary,
                        ),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.Bolt,
                            contentDescription = strings.dnsHunterConnectViaDnsBtn,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = strings.dnsHunterConnectViaDnsBtn,
                            fontSize = 12.sp,
                            maxLines = 1,
                        )
                    }
                    OutlinedButton(
                        onClick = onToggleSelect,
                        modifier = Modifier.testTag("use_dns_resolver_${resolver.ip}"),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = strings.dnsHunterSelectedDnsBadge,
                                tint = cs.tertiary,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(strings.dnsHunterSelectedDnsBadge, fontSize = 11.sp)
                        } else {
                            Text(strings.dnsHunterUseDnsBtn, fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}
