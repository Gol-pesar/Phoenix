package com.example.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.i18n.AppStringsProvider
import com.example.i18n.LocalAppStrings
import com.example.model.AppLanguage
import com.example.model.LanguagePreference
import com.example.model.PhoenixColorPalette
import com.example.model.ThemeMode
import com.example.model.TunnelStatus
import com.example.ui.components.WavingFlagBackground
import com.example.ui.screens.HelpGuideScreen
import com.example.ui.screens.LogsScreen
import com.example.ui.screens.PerAppRoutingScreen
import com.example.ui.screens.ProxySettingsScreen
import com.example.ui.screens.TunnelDashboardScreen
import com.example.ui.theme.BrandFontFamily
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.PhoenixIcons
import com.example.ui.theme.PhoenixTheme
import com.example.viewmodel.ConnectTimingBanner
import com.example.viewmodel.PhoenixViewModel
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

private const val PAGE_TUNNEL = 0
private const val PAGE_SETTINGS = 1
private const val PAGE_APPS = 2
private const val PAGE_LOGS = 3
private const val PAGE_GUIDE = 4

private data class NavDestination(
    val pageIndex: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val labelSelector: (com.example.i18n.PhoenixStrings) -> String,
    val testTag: String,
)

private val PhoenixNavDestinations = listOf(
    NavDestination(PAGE_TUNNEL, PhoenixIcons.Shield, PhoenixIcons.ShieldOutlined, { it.navTunnel }, "nav_tunnel"),
    NavDestination(PAGE_SETTINGS, PhoenixIcons.Settings, PhoenixIcons.SettingsOutlined, { it.navSettings }, "nav_settings"),
    NavDestination(PAGE_APPS, PhoenixIcons.Apps, PhoenixIcons.AppsOutlined, { it.navApps }, "nav_apps"),
    NavDestination(PAGE_LOGS, PhoenixIcons.Terminal, PhoenixIcons.TerminalOutlined, { it.navLogs }, "nav_logs"),
    NavDestination(PAGE_GUIDE, PhoenixIcons.Help, PhoenixIcons.HelpOutlined, { it.navGuide }, "nav_guide"),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoenixApp(
    viewModel: PhoenixViewModel = viewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
    val connectTimingBanner by viewModel.connectTimingBanner.collectAsStateWithLifecycle()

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
    val pagerState = rememberPagerState(initialPage = PAGE_TUNNEL, pageCount = { PhoenixNavDestinations.size })

    // Back gesture from any secondary page returns smoothly to the Tunnel Dashboard
    BackHandler(enabled = pagerState.currentPage != PAGE_TUNNEL) {
        coroutineScope.launch {
            pagerState.animateScrollToPage(PAGE_TUNNEL)
        }
    }

    var pendingGhostResume by remember { mutableStateOf(false) }
    var pendingDnsBridgeSettings by remember { mutableStateOf<com.example.model.PhoenixSettings?>(null) }
    var openDnsHunterSignal by remember { mutableIntStateOf(0) }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val resumeGhost = pendingGhostResume
        val dnsOverride = pendingDnsBridgeSettings
        pendingGhostResume = false
        pendingDnsBridgeSettings = null
        if (result.resultCode == Activity.RESULT_OK) {
            if (dnsOverride != null) {
                viewModel.startVpnService(
                    bypassAutoCache = true,
                    overrideSettings = dnsOverride,
                    isExplicitDnsBridgeConnect = true,
                )
            } else if (resumeGhost) {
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
            pendingDnsBridgeSettings = null
            vpnPermissionLauncher.launch(prepareIntent)
        } else if (resumeGhost) {
            viewModel.resumeFromGhostMode()
        } else {
            viewModel.startVpnService()
        }
    }

    val startVpnWithDnsBridge: (com.example.model.PhoenixSettings) -> Unit = { dnsOverride ->
        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null) {
            pendingGhostResume = false
            pendingDnsBridgeSettings = dnsOverride
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            viewModel.startVpnService(
                bypassAutoCache = true,
                overrideSettings = dnsOverride,
                isExplicitDnsBridgeConnect = true,
            )
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ ->
        startVpnWithPermissionCheck(false)
    }

    val navigateToPage: (Int) -> Unit = { pageIndex ->
        coroutineScope.launch {
            pagerState.animateScrollToPage(pageIndex)
        }
    }

    val handleToggleConnection: () -> Unit = {
        when (telemetry.status) {
            TunnelStatus.GHOST_STANDBY -> {
                startVpnWithPermissionCheck(true)
            }
            TunnelStatus.CONNECTED -> {
                viewModel.stopVpnService()
            }
            TunnelStatus.CONNECTING, TunnelStatus.WAITING_FOR_NETWORK -> {
                viewModel.killVpnServer()
            }
            else -> {
                if (settings.psiphonCloudflareEnabled && settings.cfWorkerUrl.isBlank()) {
                    coroutineScope.launch {
                        snackbarHostState.showSnackbar(strings.cfWorkerMissingError)
                        pagerState.animateScrollToPage(PAGE_SETTINGS)
                    }
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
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

    CompositionLocalProvider(
        LocalAppStrings provides strings,
        LocalLayoutDirection provides layoutDirection,
    ) {
        PhoenixTheme(
            darkTheme = isDarkTheme,
            palette = settings.colorPalette,
        ) {
            val cs = MaterialTheme.colorScheme
            val view = LocalView.current
            if (!view.isInEditMode) {
                SideEffect {
                    val window = (view.context as? Activity)?.window
                    if (window != null) {
                        val insetsController = WindowCompat.getInsetsController(window, view)
                        insetsController.isAppearanceLightStatusBars = !isDarkTheme
                        insetsController.isAppearanceLightNavigationBars = !isDarkTheme
                    }
                }
            }

            var showLangMenu by remember { mutableStateOf(false) }
            var showThemeModeMenu by remember { mutableStateOf(false) }
            var showPaletteMenu by remember { mutableStateOf(false) }
            val isCoreAlive = telemetry.status == TunnelStatus.CONNECTED || telemetry.status == TunnelStatus.GHOST_STANDBY
            val showRootFlag = pagerState.currentPage == PAGE_TUNNEL &&
                settings.wavingFlagBackgroundEnabled &&
                isCoreAlive &&
                telemetry.connectedRegion.isNotBlank()

            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .background(cs.background),
            ) {
                val useNavigationRail = maxWidth >= 600.dp

                // Full-bleed matte waving flag extends seamlessly behind the status bar & transparent header
                WavingFlagBackground(
                    regionCode = telemetry.connectedRegion,
                    visible = showRootFlag,
                    modifier = Modifier.fillMaxSize(),
                )

                Scaffold(
                    contentWindowInsets = WindowInsets.safeDrawing,
                    containerColor = Color.Transparent,
                    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                    topBar = {
                        TopAppBar(
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = Color.Transparent,
                                scrolledContainerColor = Color.Transparent,
                                titleContentColor = cs.onBackground,
                            ),
                            title = {
                                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                    Text(
                                        text = "PHOENIX",
                                        style = TextStyle(
                                            fontFamily = BrandFontFamily,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 20.sp,
                                            letterSpacing = 2.8.sp,
                                            color = cs.onBackground,
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.testTag("brand_wordmark"),
                                    )
                                    Text(
                                        text = "Silver Memories Edition",
                                        style = TextStyle(
                                            fontFamily = BrandFontFamily,
                                            fontWeight = FontWeight.Medium,
                                            fontSize = 9.5.sp,
                                            letterSpacing = 1.0.sp,
                                            color = cs.onSurfaceVariant,
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.testTag("brand_edition_subtitle"),
                                    )
                                }
                            },
                            actions = {
                                // Color Theme Palette Selector right next to Dark/Light mode
                                Box {
                                    IconButton(
                                        onClick = { showPaletteMenu = true },
                                        modifier = Modifier.testTag("top_palette_button"),
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = cs.surfaceContainer.copy(alpha = 0.82f),
                                            border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.40f)),
                                        ) {
                                            Box(
                                                modifier = Modifier.size(36.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    imageVector = PhoenixIcons.Palette,
                                                    contentDescription = strings.colorPaletteLabel,
                                                    tint = cs.primary,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                        }
                                    }

                                    DropdownMenu(
                                        expanded = showPaletteMenu,
                                        onDismissRequest = { showPaletteMenu = false },
                                    ) {
                                        PhoenixColorPalette.entries.forEach { palette ->
                                            val selected = settings.colorPalette == palette
                                            val pColor = Color(palette.swatchPrimaryHex)
                                            val sColor = Color(palette.swatchSecondaryHex)
                                            DropdownMenuItem(
                                                text = {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                    ) {
                                                        Box(
                                                            modifier = Modifier
                                                                .size(20.dp)
                                                                .clip(CircleShape)
                                                                .background(Brush.linearGradient(listOf(pColor, sColor)))
                                                                .border(
                                                                    width = if (selected) 2.dp else 0.5.dp,
                                                                    color = if (selected) cs.onSurface else cs.outline.copy(alpha = 0.4f),
                                                                    shape = CircleShape,
                                                                ),
                                                        )
                                                        Text(
                                                            text = strings.paletteName(palette),
                                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                                            color = if (selected) cs.primary else cs.onSurface,
                                                        )
                                                    }
                                                },
                                                onClick = {
                                                    viewModel.setColorPalette(palette)
                                                    showPaletteMenu = false
                                                },
                                                modifier = Modifier.testTag("header_palette_${palette.key}"),
                                            )
                                        }
                                    }
                                }

                                // System / Dark / Light Theme Mode Selector (follows phone settings by default like Language)
                                Box {
                                    val themeModeIcon = when (settings.themeMode) {
                                        ThemeMode.SYSTEM -> PhoenixIcons.BrightnessAuto
                                        ThemeMode.DARK -> PhoenixIcons.DarkMode
                                        ThemeMode.LIGHT -> PhoenixIcons.LightMode
                                    }
                                    val themeModeDesc = when (settings.themeMode) {
                                        ThemeMode.SYSTEM -> strings.themeModeAuto
                                        ThemeMode.DARK -> strings.themeModeDark
                                        ThemeMode.LIGHT -> strings.themeModeLight
                                    }
                                    IconButton(
                                        onClick = { showThemeModeMenu = true },
                                        modifier = Modifier.testTag("top_theme_toggle_button"),
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = cs.surfaceContainer.copy(alpha = 0.82f),
                                            border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.40f)),
                                        ) {
                                            Box(
                                                modifier = Modifier.size(36.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    imageVector = themeModeIcon,
                                                    contentDescription = themeModeDesc,
                                                    tint = cs.onSurface,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                        }
                                    }

                                    DropdownMenu(
                                        expanded = showThemeModeMenu,
                                        onDismissRequest = { showThemeModeMenu = false },
                                    ) {
                                        val themeModes = listOf(
                                            Triple(ThemeMode.SYSTEM, strings.themeModeAuto, PhoenixIcons.BrightnessAuto),
                                            Triple(ThemeMode.DARK, strings.themeModeDark, PhoenixIcons.DarkMode),
                                            Triple(ThemeMode.LIGHT, strings.themeModeLight, PhoenixIcons.LightMode),
                                        )
                                        themeModes.forEachIndexed { index, (mode, label, icon) ->
                                            val selected = settings.themeMode == mode
                                            DropdownMenuItem(
                                                text = {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                    ) {
                                                        Icon(
                                                            imageVector = icon,
                                                            contentDescription = label,
                                                            tint = if (selected) cs.primary else cs.onSurfaceVariant,
                                                            modifier = Modifier.size(18.dp),
                                                        )
                                                        Text(
                                                            text = label,
                                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                                            color = if (selected) cs.primary else cs.onSurface,
                                                        )
                                                    }
                                                },
                                                onClick = {
                                                    viewModel.setThemeMode(mode)
                                                    showThemeModeMenu = false
                                                },
                                                modifier = Modifier.testTag("header_theme_mode_${mode.key}"),
                                            )
                                            if (index == 0) {
                                                HorizontalDivider(color = cs.outline.copy(alpha = 0.3f))
                                            }
                                        }
                                    }
                                }

                                // Language Selector Pill (Auto System + FA/EN/ZH/RU)
                                Box(modifier = Modifier.padding(end = 10.dp)) {
                                    Surface(
                                        onClick = { showLangMenu = true },
                                        shape = RoundedCornerShape(12.dp),
                                        color = cs.surfaceContainer.copy(alpha = 0.82f),
                                        border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.40f)),
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("top_language_button"),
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
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Text(
                                                text = resolvedLanguage.shortBadge,
                                                fontFamily = MonoFontFamily,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 11.5.sp,
                                                color = cs.onSurface,
                                                maxLines = 1,
                                                softWrap = false,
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
                                        val selected = pagerState.currentPage == dest.pageIndex
                                        NavigationBarItem(
                                            selected = selected,
                                            onClick = { navigateToPage(dest.pageIndex) },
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
                                                    style = MaterialTheme.typography.labelSmall,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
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
                                    val selected = pagerState.currentPage == dest.pageIndex
                                    NavigationRailItem(
                                        selected = selected,
                                        onClick = { navigateToPage(dest.pageIndex) },
                                        icon = {
                                            Icon(
                                                imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                                contentDescription = dest.labelSelector(strings),
                                            )
                                        },
                                        label = {
                                            Text(
                                                text = dest.labelSelector(strings),
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        },
                                        modifier = Modifier.testTag(dest.testTag),
                                    )
                                }
                            }
                        }

                        HorizontalPager(
                            state = pagerState,
                            beyondViewportPageCount = 0,
                            userScrollEnabled = pagerState.currentPage != PAGE_SETTINGS,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .testTag("main_screen_pager"),
                        ) { page ->
                            when (page) {
                                PAGE_TUNNEL -> {
                                    val elapsedSeconds by viewModel.elapsedSeconds.collectAsStateWithLifecycle()
                                    val connectionStage by viewModel.connectionStage.collectAsStateWithLifecycle()
                                    val realDelayState by viewModel.realDelayState.collectAsStateWithLifecycle()
                                    val countryRaceState by viewModel.countryRaceState.collectAsStateWithLifecycle()
                                    val bootstrapStatus by viewModel.bootstrapStatus.collectAsStateWithLifecycle()
                                    val lanIp by viewModel.lanIp.collectAsStateWithLifecycle()
                                    TunnelDashboardScreen(
                                        settings = settings,
                                        telemetry = telemetry,
                                        connectionStage = connectionStage,
                                        realDelayState = realDelayState,
                                        countryRaceState = countryRaceState,
                                        bootstrapStatus = bootstrapStatus,
                                        lanIp = lanIp,
                                        elapsedSeconds = elapsedSeconds,
                                        onToggleConnection = handleToggleConnection,
                                        onReconnect = { viewModel.reconnectVpnService() },
                                        onKillServer = { viewModel.killVpnServer() },
                                        onTestRealDelay = { viewModel.testRealDelay() },
                                        onTestAllCountries = { viewModel.testAllCountriesNow() },
                                        onTestCountryServers = { code -> viewModel.testCountryServersNow(code) },
                                        onToggleAutoMode = { enabled -> viewModel.setAutoModeEnabled(enabled) },
                                        onToggleDnsHunter = { enabled -> viewModel.setDnsHunterAutoResolve(enabled) },
                                        onOpenDnsHunterSettings = {
                                            openDnsHunterSignal++
                                            navigateToPage(PAGE_SETTINGS)
                                        },
                                        onTogglePsiphonInPsiphon = { enabled -> viewModel.setPsiphonInPsiphonEnabled(enabled) },
                                        onTogglePsiphonCloudflare = { enabled -> viewModel.setPsiphonCloudflareEnabled(enabled) },
                                        onToggleMux = { enabled -> viewModel.updateMuxSettings(enabled, settings.muxConcurrency) },
                                        onSelectRegion = { code -> viewModel.setEgressRegion(code) },
                                        onSelectCfCountry = { country, singleIp ->
                                            viewModel.setCfSelectedCountry(country, singleIp)
                                        },
                                        onOpenSettingsTab = { navigateToPage(PAGE_SETTINGS) },
                                        onOpenAppsTab = { navigateToPage(PAGE_APPS) },
                                        onCopyText = copyToClipboard,
                                    )
                                }
                                PAGE_SETTINGS -> {
                                    val bootstrapStatus by viewModel.bootstrapStatus.collectAsStateWithLifecycle()
                                    val lanIp by viewModel.lanIp.collectAsStateWithLifecycle()
                                    val upstreamTestState by viewModel.upstreamTestState.collectAsStateWithLifecycle()
                                    val scanProgress by viewModel.scanProgress.collectAsStateWithLifecycle()
                                    val cfProxyScanState by viewModel.cfProxyScanState.collectAsStateWithLifecycle()
                                    val dnsHunterProgress by viewModel.dnsHunterProgress.collectAsStateWithLifecycle()
                                    ProxySettingsScreen(
                                        settings = settings,
                                        bootstrapStatus = bootstrapStatus,
                                        lanIp = lanIp,
                                        upstreamTestState = upstreamTestState,
                                        scanProgress = scanProgress,
                                        cfProxyScanState = cfProxyScanState,
                                        dnsHunterProgress = dnsHunterProgress,
                                        openDnsHunterSignal = openDnsHunterSignal,
                                        onToggleGhostMode = { enabled -> viewModel.setGhostModeEnabled(enabled) },
                                        onTogglePsiphonCloudflare = { enabled -> viewModel.setPsiphonCloudflareEnabled(enabled) },
                                        onSaveCloudflareWorker = { url, secret, cleanIp, domain, nat64 ->
                                            viewModel.updateCloudflareWorkerSettings(url, secret, cleanIp, domain, nat64)
                                        },
                                        onScanCfProxyIps = { domain ->
                                            viewModel.scanCloudflareProxyIps(domain)
                                        },
                                        onPingCfCountryIps = { regionCode ->
                                            viewModel.pingCfCountryIps(regionCode)
                                        },
                                        onSelectCfCountry = { country, singleIp ->
                                            viewModel.setCfSelectedCountry(country, singleIp)
                                        },
                                        onSaveRealDelayHost = { host -> viewModel.updateRealDelayHost(host) },
                                        onToggleWavingFlagBg = { enabled -> viewModel.setWavingFlagBackgroundEnabled(enabled) },
                                        onToggleNotificationFlagIcon = { enabled -> viewModel.setNotificationFlagIconEnabled(enabled) },
                                        onRefreshLanIp = { viewModel.refreshLanIp() },
                                        onSaveLanProxy = { enabled, socks, http ->
                                            viewModel.updateLanProxy(enabled, socks, http)
                                        },
                                        onSaveUpstreamProxy = { enabled, proto, host, port, user, pass, secret ->
                                            viewModel.updateUpstreamProxy(enabled, proto, host, port, user, pass, secret)
                                        },
                                        onImportMtprotoLink = { rawLink ->
                                            viewModel.importMtprotoProxyLink(rawLink)
                                        },
                                        onSelectMtprotoRoutingMode = { mode ->
                                            viewModel.updateMtprotoRoutingMode(mode)
                                        },
                                        onTestUpstreamProxy = { proto, host, port, secret ->
                                            viewModel.testUpstreamProxy(proto, host, port, secret)
                                        },
                                        onSetDnsHunterAutoResolve = { enabled ->
                                            viewModel.setDnsHunterAutoResolve(enabled)
                                        },
                                        onUpdateCustomDns = { enabled, servers ->
                                            viewModel.updateCustomDns(enabled, servers)
                                        },
                                        onToggleCustomDnsResolver = { ip ->
                                            viewModel.toggleCustomDnsResolver(ip)
                                        },
                                        onStartDnsHunter = { domains, customResolvers ->
                                            viewModel.startDnsHunterScan(domains, customResolvers)
                                        },
                                        onStopDnsHunter = { viewModel.stopDnsHunterScan() },
                                        onApplyDnsHunterAkamaiIps = {
                                            val count = viewModel.applyDnsHunterAkamaiIps()
                                            if (count > 0) {
                                                coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(
                                                        String.format(strings.dnsHunterAppliedToast, count),
                                                    )
                                                }
                                            }
                                        },
                                        onConnectViaDnsResolver = { resolver ->
                                            val ready = viewModel.buildSettingsForDnsHunterResolver(resolver)
                                            if (ready != null) {
                                                startVpnWithDnsBridge(ready)
                                                navigateToPage(PAGE_TUNNEL)
                                                coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(
                                                        String.format(strings.dnsHunterConnectedViaDnsToast, resolver.ip),
                                                    )
                                                }
                                            }
                                        },
                                        onConnectBestDnsBridge = {
                                            val pair = viewModel.buildSettingsForBestDnsHunterBridge()
                                            if (pair != null) {
                                                val (ready, _) = pair
                                                val firstDns = ready.parsedCustomDnsServers().firstOrNull().orEmpty()
                                                startVpnWithDnsBridge(ready)
                                                navigateToPage(PAGE_TUNNEL)
                                                coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(
                                                        String.format(strings.dnsHunterConnectedViaDnsToast, firstDns),
                                                    )
                                                }
                                            }
                                        },
                                        onSaveFronting = { dom, ip, cdn, sni, emptySni, meek, cleanIp, cidr ->
                                            viewModel.updateFrontingSettings(dom, ip, cdn, sni, emptySni, meek, cleanIp, cidr)
                                        },
                                        onSaveMultiConnection = { enabled, count ->
                                            viewModel.updateMultiConnection(enabled, count)
                                        },
                                        onStartFrontingScan = { cdn, full, sni, emptySni, meek, cidr, ipv6Only ->
                                            viewModel.startFrontingIpScan(cdn, full, sni, emptySni, meek, cidr, ipv6Only)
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
                                        onSaveIpScanTimeoutMs = { timeoutMs ->
                                            viewModel.setIpScanTimeoutMs(timeoutMs)
                                        },
                                        onResetIpScanDefaults = {
                                            viewModel.resetIpScanDefaults()
                                        },
                                        onSetUseIpv6 = { enabled ->
                                            viewModel.updateUseIpv6(enabled)
                                        },
                                        onSetPrioritizeIpv6 = { enabled ->
                                            viewModel.updatePrioritizeIpv6(enabled)
                                        },
                                        onSaveTunnelTuning = { proto, tls, latency, disableTimeouts ->
                                            viewModel.updateTunnelTuning(proto, tls, latency, disableTimeouts)
                                        },
                                        onSaveDpiEvasion = { mode, fragSize, jitterMs, autoTls ->
                                            viewModel.updateDpiEvasionSettings(mode, fragSize, jitterMs, autoTls)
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
                                        onResetAllSettings = {
                                            viewModel.resetAllSettings {
                                                coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(strings.resetSettingsToast)
                                                }
                                            }
                                        },
                                        onSelectLanguagePreference = { pref -> viewModel.setLanguagePreference(pref) },
                                        onCopyText = copyToClipboard,
                                    )
                                }
                                PAGE_APPS -> {
                                    val installedApps by viewModel.installedApps.collectAsStateWithLifecycle()
                                    val isLoadingApps by viewModel.isLoadingApps.collectAsStateWithLifecycle()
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
                                PAGE_LOGS -> {
                                    val logs by viewModel.logs.collectAsStateWithLifecycle()
                                    LogsScreen(
                                        logs = logs,
                                        onCopyLogs = copyToClipboard,
                                        onClearLogs = { viewModel.clearLogs() },
                                    )
                                }
                                PAGE_GUIDE -> {
                                    HelpGuideScreen()
                                }
                            }
                        }
                    }
                }

                // Ephemeral floating graphical connection-speed celebration & comparison toast
                ConnectTimingToastOverlay(
                    banner = connectTimingBanner,
                    language = resolvedLanguage,
                    onDismiss = { viewModel.dismissConnectTimingBanner() },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 62.dp, start = 16.dp, end = 16.dp),
                )
            }
        }
    }
}

@Composable
private fun ConnectTimingToastOverlay(
    banner: ConnectTimingBanner?,
    language: AppLanguage,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    var lastVisibleBanner by remember { mutableStateOf<ConnectTimingBanner?>(null) }
    if (banner != null) {
        lastVisibleBanner = banner
    }
    val display = lastVisibleBanner

    AnimatedVisibility(
        visible = banner != null && display != null,
        enter = fadeIn(tween(260)) +
            slideInVertically(tween(300)) { -it / 2 } +
            scaleIn(tween(280), initialScale = 0.92f),
        exit = fadeOut(tween(340)) +
            slideOutVertically(tween(340)) { -it / 3 } +
            scaleOut(tween(320), targetScale = 0.94f),
        modifier = modifier,
    ) {
        if (display != null) {
            val progress = remember(display.id) { Animatable(1f) }
            LaunchedEffect(display.id) {
                progress.snapTo(1f)
                progress.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 4_800, easing = LinearEasing),
                )
            }

            val prevMs = display.previousDurationMs
            val deltaMs = if (prevMs != null) display.durationMs - prevMs else null
            val isFaster = deltaMs != null && deltaMs < -150L
            val isSlower = deltaMs != null && deltaMs > 150L
            val accentColor = when {
                isFaster -> cs.tertiary
                isSlower -> cs.secondary
                else -> cs.primary
            }

            val formattedNow = formatConnectDuration(display.durationMs, language)
            val headline = when (language) {
                AppLanguage.FA -> "اتصال در $formattedNow برقرار شد"
                AppLanguage.ZH -> "连接成功 • 耗时 $formattedNow"
                AppLanguage.RU -> "Подключено за $formattedNow"
                AppLanguage.EN -> "Connected in $formattedNow"
            }

            val comparisonText = if (prevMs != null && deltaMs != null) {
                val formattedPrev = formatConnectDuration(prevMs, language)
                val formattedDiff = formatConnectDuration(abs(deltaMs), language)
                when {
                    isFaster -> when (language) {
                        AppLanguage.FA -> "⚡ $formattedDiff سریع‌تر از دفعه قبل ($formattedPrev)"
                        AppLanguage.ZH -> "⚡ 比上次快 $formattedDiff（上次 $formattedPrev）"
                        AppLanguage.RU -> "⚡ На $formattedDiff быстрее прошлого ($formattedPrev)"
                        AppLanguage.EN -> "⚡ $formattedDiff faster than last time ($formattedPrev)"
                    }
                    isSlower -> when (language) {
                        AppLanguage.FA -> "⏱ $formattedDiff کندتر از دفعه قبل ($formattedPrev)"
                        AppLanguage.ZH -> "⏱ 比上次慢 $formattedDiff（上次 $formattedPrev）"
                        AppLanguage.RU -> "⏱ На $formattedDiff медленнее прошлого ($formattedPrev)"
                        AppLanguage.EN -> "⏱ $formattedDiff slower than last time ($formattedPrev)"
                    }
                    else -> when (language) {
                        AppLanguage.FA -> "≈ هم‌سرعت با دفعه قبل ($formattedPrev)"
                        AppLanguage.ZH -> "≈ 与上次速度相同（$formattedPrev）"
                        AppLanguage.RU -> "≈ Как в прошлый раз ($formattedPrev)"
                        AppLanguage.EN -> "≈ Same speed as last time ($formattedPrev)"
                    }
                }
            } else {
                null
            }

            Surface(
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .clickable(onClick = onDismiss)
                    .testTag("connect_timing_toast"),
                shape = RoundedCornerShape(20.dp),
                color = cs.surfaceContainerHigh.copy(alpha = 0.96f),
                border = BorderStroke(
                    width = 1.25.dp,
                    brush = Brush.horizontalGradient(
                        listOf(
                            accentColor.copy(alpha = 0.85f),
                            cs.primary.copy(alpha = 0.45f),
                            accentColor.copy(alpha = 0.85f),
                        ),
                    ),
                ),
                shadowElevation = 10.dp,
                tonalElevation = 6.dp,
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(accentColor.copy(alpha = 0.18f))
                                .border(1.dp, accentColor.copy(alpha = 0.45f), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (isSlower) PhoenixIcons.Timer else PhoenixIcons.Bolt,
                                contentDescription = headline,
                                tint = accentColor,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(
                                text = headline,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (comparisonText != null) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = accentColor.copy(alpha = 0.14f),
                                ) {
                                    Text(
                                        text = comparisonText,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = accentColor,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }
                    }
                    // Smooth shrinking countdown bar showing automatic vanish
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .background(cs.outline.copy(alpha = 0.14f)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progress.value.coerceIn(0f, 1f))
                                .fillMaxHeight()
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(accentColor, cs.primary),
                                    ),
                                ),
                        )
                    }
                }
            }
        }
    }
}

private fun formatConnectDuration(durationMs: Long, language: AppLanguage): String {
    val safeMs = durationMs.coerceAtLeast(100L)
    val seconds = safeMs / 1000.0
    val secStr = if (seconds >= 10.0) {
        String.format(Locale.US, "%.1f", seconds)
    } else {
        String.format(Locale.US, "%.2f", seconds)
    }
    return when (language) {
        AppLanguage.FA -> "$secStr ثانیه"
        AppLanguage.ZH -> "${secStr}秒"
        AppLanguage.RU -> "$secStr с"
        AppLanguage.EN -> "${secStr}s"
    }
}
