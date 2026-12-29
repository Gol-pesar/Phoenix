package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.example.model.AppLanguage
import com.example.model.PhoenixSettings
import com.example.model.UpstreamProxyProtocol
import com.example.ui.theme.MonoFontFamily
import com.example.viewmodel.UpstreamTestState
import com.example.vpn.PsiphonConfigBuilder

private const val PSIPHON_RELEASES_URL = "https://github.com/Psiphon-Labs/psiphon-tunnel-core/releases"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProxySettingsScreen(
    settings: PhoenixSettings,
    lanIp: String,
    upstreamTestState: UpstreamTestState,
    onRefreshLanIp: () -> Unit,
    onSaveLanProxy: (enabled: Boolean, socksPort: Int, httpPort: Int) -> Unit,
    onSaveUpstreamProxy: (
        enabled: Boolean,
        protocol: UpstreamProxyProtocol,
        host: String,
        port: Int,
        username: String,
        password: String,
    ) -> Unit,
    onTestUpstreamProxy: (host: String, port: Int) -> Unit,
    onSaveCustomCoreConfig: (configJson: String, serverEntries: String) -> Unit,
    onSelectLanguage: (AppLanguage) -> Unit,
    onToggleDarkTheme: (Boolean) -> Unit,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current

    // Local editable state synchronized with DataStore
    var lanEnabled by remember(settings.lanProxyEnabled) { mutableStateOf(settings.lanProxyEnabled) }
    var socksPortText by remember(settings.localSocksPort) { mutableStateOf(settings.localSocksPort.toString()) }
    var httpPortText by remember(settings.localHttpPort) { mutableStateOf(settings.localHttpPort.toString()) }

    var upstreamEnabled by remember(settings.upstreamProxyEnabled) { mutableStateOf(settings.upstreamProxyEnabled) }
    var upstreamProtocol by remember(settings.upstreamProtocol) { mutableStateOf(settings.upstreamProtocol) }
    var upstreamHost by remember(settings.upstreamHost) { mutableStateOf(settings.upstreamHost) }
    var upstreamPortText by remember(settings.upstreamPort) { mutableStateOf(settings.upstreamPort.toString()) }
    var upstreamUser by remember(settings.upstreamUsername) { mutableStateOf(settings.upstreamUsername) }
    var upstreamPass by remember(settings.upstreamPassword) { mutableStateOf(settings.upstreamPassword) }
    var showPassword by remember { mutableStateOf(false) }

    var showCoreConfigDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        onRefreshLanIp()
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = strings.proxyScreenTitle,
                style = MaterialTheme.typography.headlineSmall,
                color = cs.onSurface,
            )

            // 1. LAN Proxy Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = cs.surfaceContainer,
                border = BorderStroke(
                    1.dp,
                    if (lanEnabled) cs.tertiary.copy(alpha = 0.55f) else cs.outline.copy(alpha = 0.5f),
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
                            imageVector = Icons.Rounded.Router,
                            contentDescription = strings.lanProxyTitle,
                            tint = if (lanEnabled) cs.tertiary else cs.primary,
                            modifier = Modifier.size(24.dp),
                        )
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

                    // Detected LAN IP banner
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

            // 2. Upstream Proxy Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = cs.surfaceContainer,
                border = BorderStroke(
                    1.dp,
                    if (upstreamEnabled) cs.secondary.copy(alpha = 0.55f) else cs.outline.copy(alpha = 0.5f),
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
                            imageVector = Icons.Rounded.Hub,
                            contentDescription = strings.upstreamProxyTitle,
                            tint = if (upstreamEnabled) cs.secondary else cs.primary,
                            modifier = Modifier.size(24.dp),
                        )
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
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                UpstreamProxyProtocol.entries.forEach { proto ->
                                    FilterChip(
                                        selected = upstreamProtocol == proto,
                                        onClick = {
                                            upstreamProtocol = proto
                                            onSaveUpstreamProxy(
                                                upstreamEnabled,
                                                proto,
                                                upstreamHost,
                                                upstreamPortText.toIntOrNull() ?: 8080,
                                                upstreamUser,
                                                upstreamPass,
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

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                OutlinedTextField(
                                    value = upstreamHost,
                                    onValueChange = { value ->
                                        upstreamHost = value
                                        onSaveUpstreamProxy(
                                            upstreamEnabled,
                                            upstreamProtocol,
                                            value,
                                            upstreamPortText.toIntOrNull() ?: 8080,
                                            upstreamUser,
                                            upstreamPass,
                                        )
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
                                        )
                                    },
                                    label = { Text(strings.passwordOptional) },
                                    singleLine = true,
                                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { showPassword = !showPassword }) {
                                            Icon(
                                                imageVector = if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                                contentDescription = strings.passwordOptional,
                                            )
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }

                            // Resolved Preview URI
                            val previewUrl = settings.copy(
                                upstreamProxyEnabled = upstreamEnabled,
                                upstreamProtocol = upstreamProtocol,
                                upstreamHost = upstreamHost,
                                upstreamPort = upstreamPortText.toIntOrNull() ?: 8080,
                                upstreamUsername = upstreamUser,
                                upstreamPassword = upstreamPass,
                            ).buildUpstreamProxyUrl(maskPassword = true)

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

                            // Real Reachability Test Action
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        val port = upstreamPortText.toIntOrNull() ?: 8080
                                        onTestUpstreamProxy(upstreamHost, port)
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
                                            imageVector = Icons.Rounded.NetworkCheck,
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
                                                imageVector = Icons.Rounded.ErrorOutline,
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

            // 3. Language & Theme Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = cs.surfaceContainer,
                border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.5f)),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Language,
                            contentDescription = strings.languageSectionTitle,
                            tint = cs.primary,
                        )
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
                        AppLanguage.entries.forEach { lang ->
                            FilterChip(
                                selected = settings.language == lang,
                                onClick = { onSelectLanguage(lang) },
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

                    HorizontalDivider(color = cs.outline.copy(alpha = 0.35f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DarkMode,
                                contentDescription = strings.appearanceDarkTheme,
                                tint = cs.onSurfaceVariant,
                            )
                            Text(
                                text = strings.appearanceDarkTheme,
                                style = MaterialTheme.typography.titleSmall,
                                color = cs.onSurface,
                            )
                        }
                        Switch(
                            checked = settings.useDarkTheme,
                            onCheckedChange = onToggleDarkTheme,
                            modifier = Modifier.testTag("dark_theme_switch"),
                        )
                    }
                }
            }

            // 4. Psiphon Tunnel Core Info & Custom JSON Config Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = cs.surfaceContainer,
                border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.5f)),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Terminal,
                            contentDescription = strings.coreSectionTitle,
                            tint = cs.primary,
                        )
                        Text(
                            text = strings.coreSectionTitle,
                            style = MaterialTheme.typography.titleMedium,
                            color = cs.onSurface,
                        )
                    }

                    Text(
                        text = strings.coreVersionLabel,
                        fontFamily = MonoFontFamily,
                        fontSize = 12.sp,
                        color = cs.onSurfaceVariant,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = { showCoreConfigDialog = true },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("custom_core_config_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Code,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = strings.customConfigButton,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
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
                            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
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
                    imageVector = Icons.Rounded.ContentCopy,
                    contentDescription = copyLabel,
                    tint = cs.tertiary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
