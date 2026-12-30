package com.example.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.i18n.AppStringsProvider
import com.example.i18n.LocalAppStrings
import com.example.model.AppLanguage
import com.example.model.LanguagePreference
import com.example.model.ThemeMode
import com.example.model.TunnelStatus
import com.example.ui.screens.LogsScreen
import com.example.ui.screens.PerAppRoutingScreen
import com.example.ui.screens.ProxySettingsScreen
import com.example.ui.screens.TunnelDashboardScreen
import com.example.ui.theme.BrandFontFamily
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.PhoenixIcons
import com.example.ui.theme.PhoenixTheme
import com.example.viewmodel.PhoenixViewModel
import kotlinx.coroutines.launch

private const val ROUTE_TUNNEL = "tunnel_dashboard"
private const val ROUTE_SETTINGS = "phoenix_settings"
private const val ROUTE_APPS = "per_app_routing"
private const val ROUTE_LOGS = "diagnostic_logs"

private data class NavDestination(
    val route: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val labelSelector: (com.example.i18n.PhoenixStrings) -> String,
    val testTag: String,
)

private val PhoenixNavDestinations = listOf(
    NavDestination(ROUTE_TUNNEL, PhoenixIcons.Shield, PhoenixIcons.ShieldOutlined, { it.navTunnel }, "nav_tunnel"),
    NavDestination(ROUTE_SETTINGS, PhoenixIcons.Settings, PhoenixIcons.SettingsOutlined, { it.navSettings }, "nav_settings"),
    NavDestination(ROUTE_APPS, PhoenixIcons.Apps, PhoenixIcons.AppsOutlined, { it.navApps }, "nav_apps"),
    NavDestination(ROUTE_LOGS, PhoenixIcons.Terminal, PhoenixIcons.TerminalOutlined, { it.navLogs }, "nav_logs"),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoenixApp(
    viewModel: PhoenixViewModel = viewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
    val logs by viewModel.logs.collectAsStateWithLifecycle()
    val installedApps by viewModel.installedApps.collectAsStateWithLifecycle()
    val isLoadingApps by viewModel.isLoadingApps.collectAsStateWithLifecycle()
    val lanIp by viewModel.lanIp.collectAsStateWithLifecycle()
    val elapsedSeconds by viewModel.elapsedSeconds.collectAsStateWithLifecycle()
    val upstreamTestState by viewModel.upstreamTestState.collectAsStateWithLifecycle()
    val scanProgress by viewModel.scanProgress.collectAsStateWithLifecycle()
    val bootstrapStatus by viewModel.bootstrapStatus.collectAsStateWithLifecycle()
    val connectionStage by viewModel.connectionStage.collectAsStateWithLifecycle()
    val realDelayState by viewModel.realDelayState.collectAsStateWithLifecycle()
    val cfProxyScanState by viewModel.cfProxyScanState.collectAsStateWithLifecycle()

    val resolvedLanguage = settings.language
    val strings = remember(resolvedLanguage) { AppStringsProvider.get(resolvedLanguage) }
    val layoutDirection = if (resolvedLanguage.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr

    val systemDark = isSystemInDarkTheme()
    val isDarkTheme = when (settings.themeMode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
    }

    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: ROUTE_TUNNEL

    var pendingGhostResume by remember { mutableStateOf(false) }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val resumeGhost = pendingGhostResume
        pendingGhostResume = false
        if (result.resultCode == Activity.RESULT_OK) {
            if (resumeGhost) {
                viewModel.resumeFromGhostMode()
            } else {
                viewModel.startVpnService()
            }
        } else {
            coroutineScope.launch {
                snackbarHostState.showSnackbar(strings.vpnPermissionDenied)
            }
        }
    }

    val startVpnWithPermissionCheck: (Boolean) -> Unit = { resumeGhost ->
        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null) {
            pendingGhostResume = resumeGhost
            vpnPermissionLauncher.launch(prepareIntent)
        } else if (resumeGhost) {
            viewModel.resumeFromGhostMode()
        } else {
            viewModel.startVpnService()
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ ->
        startVpnWithPermissionCheck(false)
    }

    val handleToggleConnection: () -> Unit = {
        when (telemetry.status) {
            TunnelStatus.GHOST_STANDBY -> {
                startVpnWithPermissionCheck(true)
            }
            TunnelStatus.CONNECTED -> {
                // Enters Ghost Mode if enabled, or kills server if Ghost Mode is disabled
                viewModel.stopVpnService()
            }
            TunnelStatus.CONNECTING, TunnelStatus.WAITING_FOR_NETWORK -> {
                viewModel.killVpnServer()
            }
            else -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    startVpnWithPermissionCheck(false)
                }
            }
        }
    }

    val copyToClipboard: (String) -> Unit = { text ->
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("Phoenix", text))
        coroutineScope.launch {
            snackbarHostState.showSnackbar(strings.copiedToClipboard)
        }
    }

    val navigateToTab: (String) -> Unit = { route ->
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    CompositionLocalProvider(
        LocalAppStrings provides strings,
        LocalLayoutDirection provides layoutDirection,
    ) {
        PhoenixTheme(
            darkTheme = isDarkTheme,
            palette = settings.colorPalette,
        ) {
            val cs = MaterialTheme.colorScheme
            var showLangMenu by remember { mutableStateOf(false) }

            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val useNavigationRail = maxWidth >= 600.dp

                Scaffold(
                    contentWindowInsets = WindowInsets.safeDrawing,
                    containerColor = cs.background,
                    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                    topBar = {
                        TopAppBar(
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = cs.background,
                                titleContentColor = cs.onBackground,
                            ),
                            title = {
                                Text(
                                    text = "PHOENIX",
                                    style = TextStyle(
                                        fontFamily = BrandFontFamily,
                                        fontWeight = FontWeight.ExtraBold,
                                        fontSize = 23.sp,
                                        letterSpacing = 3.4.sp,
                                        brush = Brush.linearGradient(
                                            colors = listOf(cs.primary, cs.secondary),
                                        ),
                                    ),
                                    modifier = Modifier.testTag("brand_wordmark"),
                                )
                            },
                            actions = {
                                // Instant Dark / Light Theme Toggle right in the Top Header
                                IconButton(
                                    onClick = { viewModel.toggleDarkLightFromHeader(isDarkTheme) },
                                    modifier = Modifier.testTag("top_theme_toggle_button"),
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = cs.surfaceContainer,
                                        border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.45f)),
                                    ) {
                                        Box(
                                            modifier = Modifier.size(36.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                imageVector = if (isDarkTheme) PhoenixIcons.LightMode else PhoenixIcons.DarkMode,
                                                contentDescription = if (isDarkTheme) strings.themeModeLight else strings.themeModeDark,
                                                tint = cs.secondary,
                                                modifier = Modifier.size(19.dp),
                                            )
                                        }
                                    }
                                }

                                // Language Selector Pill (Auto System + FA/EN/ZH/RU)
                                Box(modifier = Modifier.padding(end = 10.dp)) {
                                    Surface(
                                        onClick = { showLangMenu = true },
                                        shape = RoundedCornerShape(12.dp),
                                        color = cs.surfaceContainer,
                                        border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.45f)),
                                        modifier = Modifier.testTag("top_language_button"),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        ) {
                                            Icon(
                                                imageVector = PhoenixIcons.Language,
                                                contentDescription = strings.languageSectionTitle,
                                                tint = cs.primary,
                                                modifier = Modifier.size(17.dp),
                                            )
                                            Text(
                                                text = if (settings.languagePreference == LanguagePreference.SYSTEM) {
                                                    resolvedLanguage.shortBadge
                                                } else {
                                                    resolvedLanguage.shortBadge
                                                },
                                                fontFamily = MonoFontFamily,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 11.5.sp,
                                                color = cs.onSurface,
                                            )
                                        }
                                    }

                                    DropdownMenu(
                                        expanded = showLangMenu,
                                        onDismissRequest = { showLangMenu = false },
                                    ) {
                                        DropdownMenuItem(
                                            text = {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                ) {
                                                    Text(
                                                        text = "AUTO",
                                                        fontFamily = MonoFontFamily,
                                                        fontWeight = FontWeight.Bold,
                                                        color = if (settings.languagePreference == LanguagePreference.SYSTEM) cs.primary else cs.onSurfaceVariant,
                                                    )
                                                    Text(
                                                        text = strings.languageAutoSystem,
                                                        fontWeight = if (settings.languagePreference == LanguagePreference.SYSTEM) FontWeight.Bold else FontWeight.Normal,
                                                    )
                                                }
                                            },
                                            onClick = {
                                                viewModel.setLanguagePreference(LanguagePreference.SYSTEM)
                                                showLangMenu = false
                                            },
                                        )
                                        HorizontalDivider(color = cs.outline.copy(alpha = 0.3f))
                                        AppLanguage.entries.forEach { lang ->
                                            val pref = LanguagePreference.fromCode(lang.code)
                                            val selected = settings.languagePreference == pref
                                            DropdownMenuItem(
                                                text = {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                    ) {
                                                        Text(
                                                            text = lang.shortBadge,
                                                            fontFamily = MonoFontFamily,
                                                            fontWeight = FontWeight.Bold,
                                                            color = if (selected) cs.primary else cs.onSurfaceVariant,
                                                        )
                                                        Text(
                                                            text = lang.nativeName,
                                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                                        )
                                                    }
                                                },
                                                onClick = {
                                                    viewModel.setLanguagePreference(pref)
                                                    showLangMenu = false
                                                },
                                            )
                                        }
                                    }
                                }
                            },
                        )
                    },
                    bottomBar = {
                        if (!useNavigationRail) {
                            Surface(
                                color = cs.surface,
                                tonalElevation = 3.dp,
                                border = BorderStroke(0.5.dp, cs.outline.copy(alpha = 0.3f)),
                            ) {
                                NavigationBar(
                                    containerColor = cs.surface,
                                    tonalElevation = 0.dp,
                                ) {
                                    PhoenixNavDestinations.forEach { dest ->
                                        val selected = currentRoute == dest.route
                                        NavigationBarItem(
                                            selected = selected,
                                            onClick = { navigateToTab(dest.route) },
                                            colors = NavigationBarItemDefaults.colors(
                                                selectedIconColor = cs.primary,
                                                selectedTextColor = cs.primary,
                                                indicatorColor = cs.primaryContainer.copy(alpha = 0.7f),
                                                unselectedIconColor = cs.onSurfaceVariant,
                                                unselectedTextColor = cs.onSurfaceVariant,
                                            ),
                                            icon = {
                                                Icon(
                                                    imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                                    contentDescription = dest.labelSelector(strings),
                                                )
                                            },
                                            label = {
                                                Text(
                                                    text = dest.labelSelector(strings),
                                                    style = MaterialTheme.typography.labelMedium,
                                                )
                                            },
                                            modifier = Modifier.testTag(dest.testTag),
                                        )
                                    }
                                }
                            }
                        }
                    },
                ) { innerPadding ->
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                    ) {
                        if (useNavigationRail) {
                            NavigationRail(
                                containerColor = cs.surface,
                                modifier = Modifier.fillMaxHeight(),
                            ) {
                                PhoenixNavDestinations.forEach { dest ->
                                    val selected = currentRoute == dest.route
                                    NavigationRailItem(
                                        selected = selected,
                                        onClick = { navigateToTab(dest.route) },
                                        icon = {
                                            Icon(
                                                imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                                contentDescription = dest.labelSelector(strings),
                                            )
                                        },
                                        label = {
                                            Text(
                                                text = dest.labelSelector(strings),
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        },
                                        modifier = Modifier.testTag(dest.testTag),
                                    )
                                }
                            }
                        }

                        NavHost(
                            navController = navController,
                            startDestination = ROUTE_TUNNEL,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        ) {
                            composable(ROUTE_TUNNEL) {
                                TunnelDashboardScreen(
                                    settings = settings,
                                    telemetry = telemetry,
                                    connectionStage = connectionStage,
                                    realDelayState = realDelayState,
                                    bootstrapStatus = bootstrapStatus,
                                    lanIp = lanIp,
                                    elapsedSeconds = elapsedSeconds,
                                    onToggleConnection = handleToggleConnection,
                                    onReconnect = { viewModel.reconnectVpnService() },
                                    onKillServer = { viewModel.killVpnServer() },
                                    onTestRealDelay = { viewModel.testRealDelay() },
                                    onToggleAutoMode = { enabled -> viewModel.setAutoModeEnabled(enabled) },
                                    onTogglePsiphonCloudflare = { enabled -> viewModel.setPsiphonCloudflareEnabled(enabled) },
                                    onToggleMux = { enabled -> viewModel.updateMuxSettings(enabled, settings.muxConcurrency) },
                                    onSelectRegion = { code -> viewModel.setEgressRegion(code) },
                                    onSelectCfCountry = { country -> viewModel.setCfSelectedCountry(country) },
                                    onOpenSettingsTab = { navigateToTab(ROUTE_SETTINGS) },
                                    onOpenAppsTab = { navigateToTab(ROUTE_APPS) },
                                    onCopyText = copyToClipboard,
                                )
                            }
                            composable(ROUTE_SETTINGS) {
                                ProxySettingsScreen(
                                    settings = settings,
                                    bootstrapStatus = bootstrapStatus,
                                    lanIp = lanIp,
                                    upstreamTestState = upstreamTestState,
                                    scanProgress = scanProgress,
                                    cfProxyScanState = cfProxyScanState,
                                    onToggleGhostMode = { enabled -> viewModel.setGhostModeEnabled(enabled) },
                                    onTogglePsiphonCloudflare = { enabled -> viewModel.setPsiphonCloudflareEnabled(enabled) },
                                    onSaveCloudflareWorker = { url, cleanIp, domain ->
                                        viewModel.updateCloudflareWorkerSettings(url, cleanIp, domain)
                                    },
                                    onScanCfProxyIps = { url, cleanIp, domain ->
                                        viewModel.scanCloudflareProxyIps(url, cleanIp, domain)
                                    },
                                    onSelectCfCountry = { country -> viewModel.setCfSelectedCountry(country) },
                                    onSaveRealDelayHost = { host -> viewModel.updateRealDelayHost(host) },
                                    onToggleWavingFlagBg = { enabled -> viewModel.setWavingFlagBackgroundEnabled(enabled) },
                                    onRefreshLanIp = { viewModel.refreshLanIp() },
                                    onSaveLanProxy = { enabled, socks, http ->
                                        viewModel.updateLanProxy(enabled, socks, http)
                                    },
                                    onSaveUpstreamProxy = { enabled, proto, host, port, user, pass ->
                                        viewModel.updateUpstreamProxy(enabled, proto, host, port, user, pass)
                                    },
                                    onTestUpstreamProxy = { host, port ->
                                        viewModel.testUpstreamProxy(host, port)
                                    },
                                    onSaveFronting = { dom, ip, cdn, sni, emptySni, meek, cleanIp, cidr ->
                                        viewModel.updateFrontingSettings(dom, ip, cdn, sni, emptySni, meek, cleanIp, cidr)
                                    },
                                    onSaveMultiConnection = { enabled, count ->
                                        viewModel.updateMultiConnection(enabled, count)
                                    },
                                    onStartFrontingScan = { cdn, full, sni, emptySni, meek, cidr ->
                                        viewModel.startFrontingIpScan(cdn, full, sni, emptySni, meek, cidr)
                                    },
                                    onStopFrontingScan = { viewModel.stopFrontingIpScan() },
                                    onToggleScannedIp = { ip, cdn ->
                                        viewModel.toggleScannedFrontingIp(ip, cdn)
                                    },
                                    onSelectTopScannedIps = { count ->
                                        viewModel.selectTopScannedIps(count)
                                    },
                                    onTestIpUploadSpeed = { ip ->
                                        viewModel.testScannedIpUploadSpeed(ip)
                                    },
                                    onTestAllIpUploads = {
                                        viewModel.testAllScannedIpsUploadSpeed()
                                    },
                                    onImportCleanIpsFile = { uri ->
                                        viewModel.importCleanIpsFromUri(uri) { count ->
                                            coroutineScope.launch {
                                                snackbarHostState.showSnackbar(
                                                    if (count > 0) String.format(strings.cleanIpsImportedToast, count) else strings.importFailedToast,
                                                )
                                            }
                                        }
                                    },
                                    onSaveIpScanConcurrency = { count ->
                                        viewModel.setIpScanConcurrency(count)
                                    },
                                    onSaveTunnelTuning = { proto, tls, latency, disableTimeouts ->
                                        viewModel.updateTunnelTuning(proto, tls, latency, disableTimeouts)
                                    },
                                    onSaveMux = { enabled, concurrency ->
                                        viewModel.updateMuxSettings(enabled, concurrency)
                                    },
                                    onSaveCustomCoreConfig = { json, entries ->
                                        viewModel.updateCustomCoreConfig(json, entries)
                                    },
                                    onImportCoreFile = { uri, isServerEntries ->
                                        viewModel.importCoreFileFromUri(uri, isServerEntries) { ok ->
                                            coroutineScope.launch {
                                                snackbarHostState.showSnackbar(
                                                    if (ok) strings.importSuccessToast else strings.importFailedToast,
                                                )
                                            }
                                        }
                                    },
                                    onImportConfigUrl = { url, onDone ->
                                        viewModel.importConfigFromUrl(url) { ok ->
                                            onDone(ok)
                                            coroutineScope.launch {
                                                snackbarHostState.showSnackbar(
                                                    if (ok) strings.importUrlSuccessToast else strings.importUrlFailedToast,
                                                )
                                            }
                                        }
                                    },
                                    onResetPsiphonCache = {
                                        viewModel.resetPsiphonCache { ok ->
                                            if (ok) {
                                                coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(strings.cacheClearedToast)
                                                }
                                            }
                                        }
                                    },
                                    onSelectLanguagePreference = { pref -> viewModel.setLanguagePreference(pref) },
                                    onSelectThemeMode = { mode -> viewModel.setThemeMode(mode) },
                                    onSelectColorPalette = { palette -> viewModel.setColorPalette(palette) },
                                    onCopyText = copyToClipboard,
                                )
                            }
                            composable(ROUTE_APPS) {
                                PerAppRoutingScreen(
                                    settings = settings,
                                    installedApps = installedApps,
                                    isLoading = isLoadingApps,
                                    onModeChange = { mode -> viewModel.setPerAppMode(mode) },
                                    onTogglePackage = { pkg -> viewModel.togglePackageSelection(pkg) },
                                    onSelectAllVisible = { pkgs -> viewModel.selectAllVisiblePackages(pkgs) },
                                    onClearSelection = { viewModel.clearSelectedPackages() },
                                    onAddManualPackage = { pkg -> viewModel.addManualPackage(pkg) },
                                )
                            }
                            composable(ROUTE_LOGS) {
                                LogsScreen(
                                    logs = logs,
                                    onCopyLogs = copyToClipboard,
                                    onClearLogs = { viewModel.clearLogs() },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
