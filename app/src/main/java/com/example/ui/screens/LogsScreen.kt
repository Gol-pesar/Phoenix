package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.i18n.LocalAppStrings
import com.example.model.LogEntry
import com.example.model.LogLevel
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.PhoenixIcons
import kotlinx.coroutines.launch

private enum class LogFilter {
    ALL,
    TUNNEL,
    WARN_ERROR,
}

@Composable
fun LogsScreen(
    logs: List<LogEntry>,
    onCopyLogs: (String) -> Unit,
    onClearLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme
    var selectedFilter by remember { mutableStateOf(LogFilter.ALL) }
    var searchQuery by remember { mutableStateOf("") }
    var autoScrollEnabled by remember { mutableStateOf(true) }
    val coroutineScope = rememberCoroutineScope()

    val filteredLogs = remember(logs, selectedFilter, searchQuery) {
        val q = searchQuery.trim()
        logs.filter { entry ->
            val matchesLevel = when (selectedFilter) {
                LogFilter.ALL -> true
                LogFilter.TUNNEL -> entry.level == LogLevel.TUNNEL
                LogFilter.WARN_ERROR -> entry.level == LogLevel.WARN || entry.level == LogLevel.ERROR
            }
            val matchesQuery = q.isEmpty() ||
                entry.message.contains(q, ignoreCase = true) ||
                entry.level.name.contains(q, ignoreCase = true) ||
                entry.timestamp.contains(q, ignoreCase = true)
            matchesLevel && matchesQuery
        }
    }

    val listState = rememberLazyListState()
    val isAtBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            if (total == 0) return@derivedStateOf true
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= total - 3
        }
    }

    // Smart auto-scroll: only scroll to bottom if auto-scroll is ON and the user hasn't scrolled up to read earlier logs
    LaunchedEffect(filteredLogs.size, autoScrollEnabled) {
        if (filteredLogs.isNotEmpty() && autoScrollEnabled && isAtBottom) {
            listState.scrollToItem(filteredLogs.lastIndex)
        }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxSize()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = strings.logsTitle,
                    style = MaterialTheme.typography.headlineSmall,
                    color = cs.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Row {
                    IconButton(
                        onClick = {
                            val text = filteredLogs.joinToString("\n") {
                                "[${it.timestamp}] [${it.level.name}] ${it.message}"
                            }
                            if (text.isNotBlank()) onCopyLogs(text)
                        },
                        modifier = Modifier.testTag("copy_logs_button"),
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.ContentCopy,
                            contentDescription = strings.copyLogs,
                            tint = cs.onSurfaceVariant,
                        )
                    }
                    IconButton(
                        onClick = onClearLogs,
                        modifier = Modifier.testTag("clear_logs_button"),
                    ) {
                        Icon(
                            imageVector = PhoenixIcons.DeleteOutline,
                            contentDescription = strings.clearLogs,
                            tint = cs.onSurfaceVariant,
                        )
                    }
                }
            }

            // Log Search Bar
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Search logs (IP, error, region)…", style = MaterialTheme.typography.bodySmall) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = "Search logs",
                        modifier = Modifier.size(19.dp),
                    )
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = strings.clear,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("logs_search_input"),
            )

            // Filter & Auto-Scroll Chips
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = selectedFilter == LogFilter.ALL,
                    onClick = { selectedFilter = LogFilter.ALL },
                    label = { Text(strings.filterAll) },
                )
                FilterChip(
                    selected = selectedFilter == LogFilter.TUNNEL,
                    onClick = { selectedFilter = LogFilter.TUNNEL },
                    label = { Text(strings.filterTunnel) },
                )
                FilterChip(
                    selected = selectedFilter == LogFilter.WARN_ERROR,
                    onClick = { selectedFilter = LogFilter.WARN_ERROR },
                    label = { Text(strings.filterWarnError) },
                )
                Spacer(Modifier.weight(1f))
                FilterChip(
                    selected = autoScrollEnabled,
                    onClick = {
                        autoScrollEnabled = !autoScrollEnabled
                        if (autoScrollEnabled && filteredLogs.isNotEmpty()) {
                            coroutineScope.launch {
                                listState.animateScrollToItem(filteredLogs.lastIndex)
                            }
                        }
                    },
                    label = { Text("Auto", fontFamily = MonoFontFamily, fontSize = 11.sp) },
                    modifier = Modifier.testTag("logs_autoscroll_chip"),
                )
            }

            // Terminal Console Container
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                shape = MaterialTheme.shapes.large,
                color = cs.surfaceContainer,
                border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.5f)),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    if (filteredLogs.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    imageVector = PhoenixIcons.Terminal,
                                    contentDescription = null,
                                    tint = cs.primary.copy(alpha = 0.7f),
                                    modifier = Modifier.size(44.dp),
                                )
                                Text(
                                    text = strings.logsEmptyTitle,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = cs.onSurface,
                                )
                                Text(
                                    text = strings.logsEmptySubtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant,
                                )
                            }
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(filteredLogs, key = { it.id }) { entry ->
                                val badgeColor = when (entry.level) {
                                    LogLevel.INFO -> cs.onSurfaceVariant
                                    LogLevel.TUNNEL -> cs.tertiary
                                    LogLevel.WARN -> cs.secondary
                                    LogLevel.ERROR -> cs.error
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Text(
                                        text = entry.timestamp,
                                        fontFamily = MonoFontFamily,
                                        fontSize = 11.sp,
                                        color = cs.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Surface(
                                        shape = RoundedCornerShape(4.dp),
                                        color = badgeColor.copy(alpha = 0.16f),
                                    ) {
                                        Text(
                                            text = entry.level.name,
                                            fontFamily = MonoFontFamily,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = badgeColor,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = entry.message,
                                        fontFamily = MonoFontFamily,
                                        fontSize = 11.5.sp,
                                        lineHeight = 16.sp,
                                        color = cs.onSurface,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }

                        // Jump-to-bottom button when user scrolled up to read earlier logs
                        if (!isAtBottom) {
                            SmallFloatingActionButton(
                                onClick = {
                                    autoScrollEnabled = true
                                    coroutineScope.launch {
                                        listState.animateScrollToItem(filteredLogs.lastIndex)
                                    }
                                },
                                containerColor = cs.primaryContainer,
                                contentColor = cs.onPrimaryContainer,
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(12.dp)
                                    .testTag("logs_jump_bottom_button"),
                            ) {
                                Icon(
                                    imageVector = PhoenixIcons.ArrowDownward,
                                    contentDescription = "Jump to latest log",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
