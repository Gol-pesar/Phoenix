package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import com.example.ui.theme.PhoenixIcons
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import android.util.LruCache
import com.example.i18n.LocalAppStrings
import com.example.model.InstalledAppInfo
import com.example.model.PerAppMode
import com.example.model.PhoenixSettings
import com.example.ui.theme.MonoFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private object AppIconMemoryCache {
    private val cache = LruCache<String, ImageBitmap>(120)
    fun get(pkg: String): ImageBitmap? = synchronized(cache) { cache.get(pkg) }
    fun put(pkg: String, bmp: ImageBitmap) = synchronized(cache) { cache.put(pkg, bmp) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PerAppRoutingScreen(
    settings: PhoenixSettings,
    installedApps: List<InstalledAppInfo>,
    isLoading: Boolean,
    onModeChange: (PerAppMode) -> Unit,
    onTogglePackage: (String) -> Unit,
    onSelectAllVisible: (Collection<String>) -> Unit,
    onClearSelection: () -> Unit,
    onAddManualPackage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme
    var searchQuery by remember { mutableStateOf("") }
    var showAddPackageDialog by remember { mutableStateOf(false) }

    val filteredApps = remember(installedApps, searchQuery, settings.selectedPackages) {
        val q = searchQuery.trim()
        val list = if (q.isBlank()) {
            installedApps
        } else {
            installedApps.filter {
                it.label.contains(q, ignoreCase = true) || it.packageName.contains(q, ignoreCase = true)
            }
        }
        list.sortedWith(
            compareByDescending<InstalledAppInfo> { it.packageName in settings.selectedPackages }
                .thenBy { it.label.lowercase() },
        )
    }

    val isSelectionActive = settings.perAppMode != PerAppMode.ALL_APPS

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxSize()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column {
                Text(
                    text = strings.perAppTitle,
                    style = MaterialTheme.typography.headlineSmall,
                    color = cs.onSurface,
                )
                Text(
                    text = strings.perAppSubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
            }

            // Mode Selector: All | Proxy Selected | Bypass Selected
            val modes = listOf(
                PerAppMode.ALL_APPS to strings.modeAllApps,
                PerAppMode.PROXY_SELECTED to strings.modeProxySelected,
                PerAppMode.BYPASS_SELECTED to strings.modeBypassSelected,
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                modes.forEachIndexed { idx, (mode, label) ->
                    SegmentedButton(
                        selected = settings.perAppMode == mode,
                        onClick = { onModeChange(mode) },
                        shape = SegmentedButtonDefaults.itemShape(index = idx, count = modes.size),
                        modifier = Modifier.testTag("per_app_mode_${mode.name.lowercase()}"),
                    ) {
                        Text(
                            text = label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }

            // Mode Explanation Banner (with quick switch CTA when ALL_APPS is active)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = if (isSelectionActive) cs.primaryContainer.copy(alpha = 0.45f) else cs.surfaceContainer,
                border = BorderStroke(
                    1.dp,
                    if (isSelectionActive) cs.primary.copy(alpha = 0.45f) else cs.outline.copy(alpha = 0.45f),
                ),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = when (settings.perAppMode) {
                            PerAppMode.ALL_APPS -> strings.modeAllDesc
                            PerAppMode.PROXY_SELECTED -> strings.modeProxyDesc
                            PerAppMode.BYPASS_SELECTED -> strings.modeBypassDesc
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurface,
                    )
                    if (!isSelectionActive) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { onModeChange(PerAppMode.BYPASS_SELECTED) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("quick_switch_bypass_button"),
                            ) {
                                Text(strings.modeBypassSelected, style = MaterialTheme.typography.labelMedium)
                            }
                            OutlinedButton(
                                onClick = { onModeChange(PerAppMode.PROXY_SELECTED) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("quick_switch_proxy_button"),
                            ) {
                                Text(strings.modeProxySelected, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }

            // Automatic Self-Bypass Guarantee Indicator
            val selfPackageName = LocalContext.current.packageName
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("self_bypass_banner"),
                shape = MaterialTheme.shapes.medium,
                color = cs.tertiaryContainer.copy(alpha = 0.4f),
                border = BorderStroke(1.dp, cs.tertiary.copy(alpha = 0.45f)),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = cs.tertiary,
                        modifier = Modifier.size(18.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = strings.selfBypassBadge,
                            style = MaterialTheme.typography.labelMedium,
                            color = cs.onSurface,
                        )
                        Text(
                            text = selfPackageName,
                            fontFamily = MonoFontFamily,
                            fontSize = 11.sp,
                            color = cs.tertiary,
                        )
                    }
                }
            }

            // Search Field
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text(strings.searchAppsPlaceholder) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = strings.searchAppsPlaceholder,
                    )
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(imageVector = Icons.Rounded.Close, contentDescription = strings.clear)
                        }
                    }
                },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("per_app_search_input"),
            )

            // Bulk actions & Add Manual Package Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = String.format(strings.selectedCountFormat, settings.selectedPackages.size),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isSelectionActive) cs.primary else cs.onSurfaceVariant,
                )

                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (isSelectionActive) {
                        TextButton(
                            onClick = { onSelectAllVisible(filteredApps.map { it.packageName }) },
                            modifier = Modifier.testTag("select_all_apps_button"),
                        ) {
                            Text(strings.selectAll, style = MaterialTheme.typography.labelMedium)
                        }
                        TextButton(
                            onClick = onClearSelection,
                            modifier = Modifier.testTag("clear_apps_button"),
                        ) {
                            Text(strings.clearSelection, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    OutlinedButton(
                        onClick = { showAddPackageDialog = true },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.testTag("add_manual_package_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = strings.addPackageManual,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(strings.addPackageManual, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            // Apps List
            when {
                isLoading -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator()
                            Text(
                                text = strings.loadingApps,
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurfaceVariant,
                            )
                        }
                    }
                }

                filteredApps.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = PhoenixIcons.Android,
                                contentDescription = null,
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(44.dp),
                            )
                            Text(
                                text = strings.noAppsFound,
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurfaceVariant,
                            )
                        }
                    }
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .alpha(if (isSelectionActive) 1f else 0.62f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 16.dp),
                    ) {
                        items(filteredApps, key = { it.packageName }) { app ->
                            val checked = app.packageName in settings.selectedPackages
                            AppRoutingItemRow(
                                app = app,
                                checked = checked,
                                enabled = isSelectionActive,
                                onToggle = { onTogglePackage(app.packageName) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAddPackageDialog) {
        var pkgDraft by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddPackageDialog = false },
            title = { Text(strings.addPackageDialogTitle) },
            text = {
                OutlinedTextField(
                    value = pkgDraft,
                    onValueChange = { pkgDraft = it },
                    placeholder = { Text(strings.packageNameHint) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("manual_package_input"),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (pkgDraft.isNotBlank()) {
                            onAddManualPackage(pkgDraft.trim())
                            showAddPackageDialog = false
                        }
                    },
                    enabled = pkgDraft.isNotBlank(),
                ) {
                    Text(strings.add)
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddPackageDialog = false }) {
                    Text(strings.cancel)
                }
            },
        )
    }
}

@Composable
private fun AppRoutingItemRow(
    app: InstalledAppInfo,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current

    val cachedInitial = remember(app.packageName) { AppIconMemoryCache.get(app.packageName) }
    val iconBitmap: ImageBitmap? by produceState<ImageBitmap?>(initialValue = cachedInitial, key1 = app.packageName) {
        if (value != null) return@produceState
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val drawable = context.packageManager.getApplicationIcon(app.packageName)
                drawable.toBitmap(width = 96, height = 96).asImageBitmap()
            }.getOrNull()
        }
        if (loaded != null) {
            AppIconMemoryCache.put(app.packageName, loaded)
            value = loaded
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable(enabled = enabled, onClick = onToggle),
        shape = MaterialTheme.shapes.medium,
        color = if (checked && enabled) cs.primaryContainer.copy(alpha = 0.42f) else cs.surfaceContainer,
        border = BorderStroke(
            1.dp,
            if (checked && enabled) cs.primary.copy(alpha = 0.55f) else cs.outline.copy(alpha = 0.4f),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (iconBitmap != null) {
                Image(
                    bitmap = iconBitmap!!,
                    contentDescription = app.label,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp)),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(cs.surfaceContainerHigh),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PhoenixIcons.Android,
                        contentDescription = app.label,
                        tint = cs.primary,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = app.label,
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = app.packageName,
                    fontFamily = MonoFontFamily,
                    fontSize = 11.sp,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Checkbox(
                checked = checked,
                onCheckedChange = if (enabled) { _ -> onToggle() } else null,
                enabled = enabled,
            )
        }
    }
}
