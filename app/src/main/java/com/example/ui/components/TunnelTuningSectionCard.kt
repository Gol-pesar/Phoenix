package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.i18n.LocalAppStrings
import com.example.model.DpiEvasionMode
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
    onSaveDpiEvasion: (
        mode: DpiEvasionMode,
        fragmentSize: Int,
        jitterMs: Int,
        autoTlsRotate: Boolean,
    ) -> Unit,
    onSaveMux: (enabled: Boolean, concurrency: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme

    var selectedProtocol by remember(settings.tunnelProtocolPreset) { mutableStateOf(settings.tunnelProtocolPreset) }
    var selectedTls by remember(settings.tlsProfilePreset) { mutableStateOf(settings.tlsProfilePreset) }
    var latencyMultiplier by remember(settings.networkLatencyMultiplier) { mutableFloatStateOf(settings.networkLatencyMultiplier) }
    var disableTimeouts by remember(settings.disableTimeouts) { mutableStateOf(settings.disableTimeouts) }
    var muxEnabled by remember(settings.muxEnabled) { mutableStateOf(settings.muxEnabled) }
    var muxConcurrency by remember(settings.muxConcurrency) { mutableIntStateOf(settings.muxConcurrency.coerceIn(2, 32)) }
    var dpiMode by remember(settings.dpiEvasionMode) { mutableStateOf(settings.dpiEvasionMode) }
    var dpiFragSize by remember(settings.dpiFragmentSize) { mutableIntStateOf(settings.dpiFragmentSize.coerceIn(4, 32)) }
    var dpiJitterMs by remember(settings.dpiFragmentJitterMs) { mutableIntStateOf(settings.dpiFragmentJitterMs.coerceIn(0, 10)) }
    var dpiAutoTlsRotate by remember(settings.dpiAutoTlsRotate) { mutableStateOf(settings.dpiAutoTlsRotate) }

    val isCustomized = muxEnabled ||
        dpiMode != DpiEvasionMode.OFF ||
        selectedProtocol != TunnelProtocolPreset.AUTO ||
        selectedTls != TlsProfilePreset.AUTO ||
        latencyMultiplier < 2.95f ||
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

            // MUX (Multiplexing) Control Block
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = if (muxEnabled) cs.tertiaryContainer.copy(alpha = 0.35f) else cs.surfaceContainerHigh,
                border = BorderStroke(
                    1.dp,
                    if (muxEnabled) cs.tertiary.copy(alpha = 0.45f) else cs.outline.copy(alpha = 0.3f),
                ),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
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
                                if (muxEnabled) {
                                    Surface(
                                        shape = RoundedCornerShape(50),
                                        color = cs.tertiary.copy(alpha = 0.18f),
                                    ) {
                                        Text(
                                            text = "${strings.muxBadge} ${muxConcurrency}x",
                                            fontFamily = MonoFontFamily,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 10.sp,
                                            color = cs.tertiary,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                            }
                            Text(
                                text = if (muxEnabled) strings.muxSubtitleOn else strings.muxSubtitleOff,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = muxEnabled,
                            onCheckedChange = { checked ->
                                muxEnabled = checked
                                onSaveMux(checked, muxConcurrency)
                            },
                            modifier = Modifier.testTag("protocol_mux_switch"),
                        )
                    }

                    AnimatedVisibility(visible = muxEnabled) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = String.format(strings.muxConcurrencyLabel, muxConcurrency),
                                style = MaterialTheme.typography.labelMedium,
                                color = cs.tertiary,
                            )
                            Slider(
                                value = muxConcurrency.toFloat(),
                                onValueChange = { raw ->
                                    muxConcurrency = raw.roundToInt().coerceIn(2, 32)
                                },
                                onValueChangeFinished = {
                                    onSaveMux(muxEnabled, muxConcurrency)
                                },
                                valueRange = 2f..32f,
                                steps = 14,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("mux_concurrency_slider"),
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                listOf(4, 8, 12, 16, 24, 32).forEach { preset ->
                                    FilterChip(
                                        selected = muxConcurrency == preset,
                                        onClick = {
                                            muxConcurrency = preset
                                            onSaveMux(muxEnabled, preset)
                                        },
                                        label = {
                                            Text(
                                                text = "${preset}x",
                                                fontFamily = MonoFontFamily,
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        },
                                        modifier = Modifier.testTag("mux_concurrency_chip_$preset"),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Anti-DPI Evasion Engine Control Block
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = if (dpiMode != DpiEvasionMode.OFF) cs.primaryContainer.copy(alpha = 0.34f) else cs.surfaceContainerHigh,
                border = BorderStroke(
                    1.dp,
                    if (dpiMode != DpiEvasionMode.OFF) cs.primary.copy(alpha = 0.45f) else cs.outline.copy(alpha = 0.3f),
                ),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.Shield,
                            contentDescription = strings.dpiSectionTitle,
                            tint = if (dpiMode != DpiEvasionMode.OFF) cs.primary else cs.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = strings.dpiSectionTitle,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = cs.onSurface,
                                )
                                if (dpiMode != DpiEvasionMode.OFF) {
                                    Surface(
                                        shape = RoundedCornerShape(50),
                                        color = cs.primary.copy(alpha = 0.18f),
                                    ) {
                                        Text(
                                            text = strings.dpiActiveBadge,
                                            fontFamily = MonoFontFamily,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 10.sp,
                                            color = cs.primary,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                            }
                            Text(
                                text = strings.dpiSectionSubtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DpiEvasionMode.entries.forEach { mode ->
                            val modeLabel = when (mode) {
                                DpiEvasionMode.OFF -> strings.dpiModeOff
                                DpiEvasionMode.FRAGMENT -> strings.dpiModeFragment
                                DpiEvasionMode.STEALTH -> strings.dpiModeStealth
                                DpiEvasionMode.ANF -> strings.dpiModeAnf
                                DpiEvasionMode.TSFI -> strings.dpiModeTsfi
                                DpiEvasionMode.ANF_TSFI -> strings.dpiModeAnfTsfi
                            }
                            FilterChip(
                                selected = dpiMode == mode,
                                onClick = {
                                    dpiMode = mode
                                    onSaveDpiEvasion(mode, dpiFragSize, dpiJitterMs, dpiAutoTlsRotate)
                                },
                                label = {
                                    Text(
                                        text = modeLabel,
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                },
                                modifier = Modifier.testTag("dpi_mode_chip_${mode.key}"),
                            )
                        }
                    }

                    val modeHintText = when (dpiMode) {
                        DpiEvasionMode.ANF -> strings.dpiModeAnfHint
                        DpiEvasionMode.TSFI -> strings.dpiModeTsfiHint
                        DpiEvasionMode.ANF_TSFI -> strings.dpiModeAnfTsfiHint
                        else -> null
                    }
                    AnimatedVisibility(visible = modeHintText != null) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = cs.secondaryContainer.copy(alpha = 0.45f),
                            border = BorderStroke(1.dp, cs.secondary.copy(alpha = 0.35f)),
                        ) {
                            Text(
                                text = modeHintText.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }

                    AnimatedVisibility(visible = dpiMode == DpiEvasionMode.FRAGMENT || dpiMode == DpiEvasionMode.STEALTH) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = String.format(strings.dpiFragmentSizeLabel, dpiFragSize),
                                style = MaterialTheme.typography.labelMedium,
                                color = cs.primary,
                            )
                            Slider(
                                value = dpiFragSize.toFloat(),
                                onValueChange = { raw ->
                                    dpiFragSize = raw.roundToInt().coerceIn(4, 32)
                                },
                                onValueChangeFinished = {
                                    onSaveDpiEvasion(dpiMode, dpiFragSize, dpiJitterMs, dpiAutoTlsRotate)
                                },
                                valueRange = 4f..32f,
                                steps = 13,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("dpi_fragment_size_slider"),
                            )
                        }
                    }

                    AnimatedVisibility(visible = dpiMode != DpiEvasionMode.OFF && dpiMode != DpiEvasionMode.TSFI) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = String.format(strings.dpiFragmentJitterLabel, dpiJitterMs),
                                style = MaterialTheme.typography.labelMedium,
                                color = cs.onSurface,
                            )
                            Slider(
                                value = dpiJitterMs.toFloat(),
                                onValueChange = { raw ->
                                    dpiJitterMs = raw.roundToInt().coerceIn(0, 10)
                                },
                                onValueChangeFinished = {
                                    onSaveDpiEvasion(dpiMode, dpiFragSize, dpiJitterMs, dpiAutoTlsRotate)
                                },
                                valueRange = 0f..10f,
                                steps = 9,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("dpi_jitter_slider"),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = strings.dpiAutoTlsRotateLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = dpiAutoTlsRotate,
                            onCheckedChange = { checked ->
                                dpiAutoTlsRotate = checked
                                onSaveDpiEvasion(dpiMode, dpiFragSize, dpiJitterMs, checked)
                            },
                            modifier = Modifier.testTag("dpi_auto_tls_rotate_switch"),
                        )
                    }
                }
            }

            HorizontalDivider(color = cs.outline.copy(alpha = 0.35f))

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
