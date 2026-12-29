package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.i18n.LocalAppStrings
import com.example.model.PhoenixSettings
import com.example.model.TlsProfilePreset
import com.example.model.TunnelProtocolPreset
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.PhoenixIcons
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TunnelTuningSectionCard(
    settings: PhoenixSettings,
    onSaveTunnelTuning: (
        protocolPreset: TunnelProtocolPreset,
        tlsProfile: TlsProfilePreset,
        latencyMultiplier: Float,
        disableTimeouts: Boolean,
    ) -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme

    var selectedProtocol by remember(settings.tunnelProtocolPreset) { mutableStateOf(settings.tunnelProtocolPreset) }
    var selectedTls by remember(settings.tlsProfilePreset) { mutableStateOf(settings.tlsProfilePreset) }
    var latencyMultiplier by remember(settings.networkLatencyMultiplier) { mutableFloatStateOf(settings.networkLatencyMultiplier) }
    var disableTimeouts by remember(settings.disableTimeouts) { mutableStateOf(settings.disableTimeouts) }

    val isCustomized = selectedProtocol != TunnelProtocolPreset.AUTO ||
        selectedTls != TlsProfilePreset.AUTO ||
        latencyMultiplier > 1.05f ||
        disableTimeouts

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = cs.surfaceContainer,
        border = BorderStroke(
            1.dp,
            if (isCustomized) cs.primary.copy(alpha = 0.55f) else cs.outline.copy(alpha = 0.5f),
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
                Icon(
                    imageVector = PhoenixIcons.Tune,
                    contentDescription = strings.tunnelTuningTitle,
                    tint = if (isCustomized) cs.primary else cs.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.tunnelTuningTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = cs.onSurface,
                    )
                    Text(
                        text = strings.tunnelTuningSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }

            // LimitTunnelProtocols chips
            Text(
                text = strings.protocolPresetLabel,
                style = MaterialTheme.typography.labelMedium,
                color = cs.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TunnelProtocolPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = selectedProtocol == preset,
                        onClick = {
                            selectedProtocol = preset
                            onSaveTunnelTuning(preset, selectedTls, latencyMultiplier, disableTimeouts)
                        },
                        label = {
                            Text(
                                text = preset.label,
                                fontFamily = MonoFontFamily,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        },
                        modifier = Modifier.testTag("protocol_chip_${preset.name.lowercase()}"),
                    )
                }
            }

            HorizontalDivider(color = cs.outline.copy(alpha = 0.35f))

            // CustomTLSProfile chips
            Text(
                text = strings.tlsProfileLabel,
                style = MaterialTheme.typography.labelMedium,
                color = cs.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TlsProfilePreset.entries.forEach { profile ->
                    FilterChip(
                        selected = selectedTls == profile,
                        onClick = {
                            selectedTls = profile
                            onSaveTunnelTuning(selectedProtocol, profile, latencyMultiplier, disableTimeouts)
                        },
                        label = {
                            Text(
                                text = profile.label,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        },
                        modifier = Modifier.testTag("tls_chip_${profile.name.lowercase()}"),
                    )
                }
            }

            HorizontalDivider(color = cs.outline.copy(alpha = 0.35f))

            // NetworkLatencyMultiplier Slider (1.0x - 3.0x)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = String.format(strings.latencyMultiplierLabel, latencyMultiplier),
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurface,
                )
                Slider(
                    value = latencyMultiplier,
                    onValueChange = { raw ->
                        val snapped = (raw * 2f).roundToInt() / 2f
                        latencyMultiplier = snapped.coerceIn(1.0f, 3.0f)
                    },
                    onValueChangeFinished = {
                        onSaveTunnelTuning(selectedProtocol, selectedTls, latencyMultiplier, disableTimeouts)
                    },
                    valueRange = 1.0f..3.0f,
                    steps = 3,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("latency_multiplier_slider"),
                )
            }

            // DisableTimeouts switch
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = strings.disableTimeoutsLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = disableTimeouts,
                    onCheckedChange = { checked ->
                        disableTimeouts = checked
                        onSaveTunnelTuning(selectedProtocol, selectedTls, latencyMultiplier, checked)
                    },
                    modifier = Modifier.testTag("disable_timeouts_switch"),
                )
            }
        }
    }
}
