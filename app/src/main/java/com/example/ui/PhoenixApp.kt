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
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import com.example.ui.theme.PhoenixIcons
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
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
import com.example.R
import com.example.i18n.AppStringsProvider
import com.example.i18n.LocalAppStrings
import com.example.model.AppLanguage
import com.example.model.TunnelStatus
import com.example.ui.screens.LogsScreen
import com.example.ui.screens.PerAppRoutingScreen
import com.example.ui.screens.ProxySettingsScreen
import com.example.ui.screens.TunnelDashboardScreen
import com.example.ui.theme.DisplayFontFamily
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.PhoenixTheme
import com.example.viewmodel.PhoenixViewModel
import kotlinx.coroutines.launch

private const val ROUTE_TUNNEL = "tunnel_dashboard"
private const val ROUTE_PROXY = "proxy_settings"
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
    NavDestination(ROUTE_PROXY, PhoenixIcons.Hub, PhoenixIcons.HubOutlined, { it.navProxy }, "nav_proxy"),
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

    val strings = remember(settings.language) { AppStringsProvider.get(settings.language) }
    val layoutDirection = if (settings.language.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr

    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: ROUTE_TUNNEL

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            viewModel.startVpnService()
        } else {
            coroutineScope.launch {
                snackbarHostState.showSnackbar(strings.vpnPermissionDenied)
            }
        }
    }

    val startVpnWithPermissionCheck: () -> Unit = {
        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            viewModel.startVpnService()
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ ->
        // Proceed with VPN startup regardless of notification grant
        startVpnWithPermissionCheck()
    }

    val handleToggleConnection: () -> Unit = {
        val isActiveOrBusy = telemetry.status == TunnelStatus.CONNECTED ||
            telemetry.status == TunnelStatus.CONNECTING ||
            telemetry.status == TunnelStatus.WAITING_FOR_NETWORK
        if (isActiveOrBusy) {
            viewModel.stopVpnService()
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                startVpnWithPermissionCheck()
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
        PhoenixTheme(darkTheme = settings.useDarkTheme) {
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
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Image(
                                        painter = painterResource(id = R.drawable.phoenix_launcher_icon_1798561942766),
                                        contentDescription = strings.appTitle,
                                        modifier = Modifier
                                            .size(34.dp)
                                            .clip(RoundedCornerShape(9.dp)),
                                    )
                                    Column {
                                        Text(
                                            text = strings.appTitle,
                                            fontFamily = DisplayFontFamily,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 18.sp,
                                            letterSpacing = 1.6.sp,
                                            color = cs.onBackground,
                                        )
                                        Text(
                                            text = strings.appSubtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                        )
                                    }
                                }
                            },
                            actions = {
                                Box {
                                    Surface(
                                        onClick = { showLangMenu = true },
                                        shape = RoundedCornerShape(50),
                                        color = cs.surfaceContainer,
                                        border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.6f)),
                                        modifier = Modifier
                                            .padding(end = 12.dp)
                                            .testTag("top_language_button"),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Icon(
                                                imageVector = PhoenixIcons.Language,
                                                contentDescription = strings.languageSectionTitle,
                                                tint = cs.primary,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Text(
                                                text = settings.language.shortBadge,
                                                fontFamily = MonoFontFamily,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 12.sp,
                                                color = cs.onSurface,
                                            )
                                        }
                                    }

                                    DropdownMenu(
                                        expanded = showLangMenu,
                                        onDismissRequest = { showLangMenu = false },
                                    ) {
                                        AppLanguage.entries.forEach { lang ->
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
                                                            color = if (settings.language == lang) cs.primary else cs.onSurfaceVariant,
                                                        )
                                                        Text(
                                                            text = lang.nativeName,
                                                            fontWeight = if (settings.language == lang) FontWeight.Bold else FontWeight.Normal,
                                                        )
                                                    }
                                                },
                                                onClick = {
                                                    viewModel.setLanguage(lang)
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
                            NavigationBar(
                                containerColor = cs.surface,
                                tonalElevation = 4.dp,
                            ) {
                                PhoenixNavDestinations.forEach { dest ->
                                    val selected = currentRoute == dest.route
                                    NavigationBarItem(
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
                                    bootstrapStatus = bootstrapStatus,
                                    lanIp = lanIp,
                                    elapsedSeconds = elapsedSeconds,
                                    onToggleConnection = handleToggleConnection,
                                    onReconnect = { viewModel.reconnectVpnService() },
                                    onSelectRegion = { code -> viewModel.setEgressRegion(code) },
                                    onOpenProxyTab = { navigateToTab(ROUTE_PROXY) },
                                    onOpenAppsTab = { navigateToTab(ROUTE_APPS) },
                                    onCopyText = copyToClipboard,
                                )
                            }
                            composable(ROUTE_PROXY) {
                                ProxySettingsScreen(
                                    settings = settings,
                                    bootstrapStatus = bootstrapStatus,
                                    lanIp = lanIp,
                                    upstreamTestState = upstreamTestState,
                                    scanProgress = scanProgress,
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
                                    onStartFrontingScan = { cdn, full, sni, emptySni, meek, cidr ->
                                        viewModel.startFrontingIpScan(cdn, full, sni, emptySni, meek, cidr)
                                    },
                                    onStopFrontingScan = { viewModel.stopFrontingIpScan() },
                                    onSelectScannedIp = { ip, cdn ->
                                        viewModel.selectScannedFrontingIp(ip, cdn)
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
                                    onSaveTunnelTuning = { proto, tls, latency, disableTimeouts ->
                                        viewModel.updateTunnelTuning(proto, tls, latency, disableTimeouts)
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
                                    onSelectLanguage = { lang -> viewModel.setLanguage(lang) },
                                    onToggleDarkTheme = { dark -> viewModel.setUseDarkTheme(dark) },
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
