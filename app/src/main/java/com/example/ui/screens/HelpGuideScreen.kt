package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.i18n.LocalAppStrings
import com.example.ui.theme.PhoenixIcons

private data class GuideTopic(
    val id: String,
    val title: String,
    val body: String,
    val icon: ImageVector,
    val accent: Color,
)

@Composable
fun HelpGuideScreen(
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val cs = MaterialTheme.colorScheme

    val topics = remember(strings, cs) {
        listOf(
            GuideTopic(
                id = "quick_start",
                title = strings.guideQuickStartTitle,
                body = strings.guideQuickStartBody,
                icon = PhoenixIcons.Bolt,
                accent = cs.primary,
            ),
            GuideTopic(
                id = "double_hop",
                title = strings.guideDoubleHopTitle,
                body = strings.guideDoubleHopBody,
                icon = PhoenixIcons.Shield,
                accent = cs.secondary,
            ),
            GuideTopic(
                id = "cloudflare",
                title = strings.guideCloudflareTitle,
                body = strings.guideCloudflareBody,
                icon = PhoenixIcons.Public,
                accent = cs.tertiary,
            ),
            GuideTopic(
                id = "anti_dpi",
                title = strings.guideAntiDpiTitle,
                body = strings.guideAntiDpiBody,
                icon = PhoenixIcons.Tune,
                accent = cs.primary,
            ),
            GuideTopic(
                id = "performance",
                title = strings.guidePerformanceTitle,
                body = strings.guidePerformanceBody,
                icon = PhoenixIcons.NetworkCheck,
                accent = cs.secondary,
            ),
            GuideTopic(
                id = "troubleshoot",
                title = strings.guideTroubleshootTitle,
                body = strings.guideTroubleshootBody,
                icon = PhoenixIcons.Help,
                accent = cs.tertiary,
            ),
        )
    }

    // Expand Quick Start & Psiphon-in-Psiphon by default for immediate clarity
    val expandedIds = remember { mutableStateListOf("quick_start", "double_hop") }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 640.dp)
                .testTag("help_guide_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "guide_header") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerHigh),
                    border = BorderStroke(1.dp, cs.primary.copy(alpha = 0.35f)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = cs.primary.copy(alpha = 0.16f),
                        ) {
                            Box(
                                modifier = Modifier.size(48.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = PhoenixIcons.Help,
                                    contentDescription = strings.guideScreenTitle,
                                    tint = cs.primary,
                                    modifier = Modifier.size(26.dp),
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = strings.guideScreenTitle,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = cs.onSurface,
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = strings.guideScreenSubtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                                lineHeight = 19.sp,
                            )
                        }
                    }
                }
            }

            itemsIndexed(topics, key = { _, t -> t.id }) { _, topic ->
                val isExpanded = topic.id in expandedIds
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("guide_card_${topic.id}"),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (isExpanded) cs.surfaceContainerHigh else cs.surfaceContainer,
                    ),
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (isExpanded) topic.accent.copy(alpha = 0.45f) else cs.outline.copy(alpha = 0.32f),
                    ),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (isExpanded) expandedIds.remove(topic.id) else expandedIds.add(topic.id)
                                }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = topic.accent.copy(alpha = 0.14f),
                            ) {
                                Box(
                                    modifier = Modifier.size(38.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = topic.icon,
                                        contentDescription = null,
                                        tint = topic.accent,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                            Text(
                                text = topic.title,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = cs.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = if (isExpanded) Icons.Rounded.KeyboardArrowDown else Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = if (isExpanded) topic.accent else cs.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }

                        AnimatedVisibility(
                            visible = isExpanded,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut(),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                            ) {
                                HorizontalDivider(color = cs.outline.copy(alpha = 0.25f))
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = topic.body,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = cs.onSurface.copy(alpha = 0.90f),
                                    lineHeight = 23.sp,
                                )
                            }
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }
}
