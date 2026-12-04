package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.CandlestickChart
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.ConnectionStatus
import com.example.model.TradeStats
import com.example.model.formatPnlPercent
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.TabularMonoStyle
import com.example.ui.theme.TerminalTheme
import java.util.Locale

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TerminalHeaderAndStats(
    connectionStatus: ConnectionStatus,
    isSoundMuted: Boolean,
    backgroundAlertsEnabled: Boolean,
    isAdminUnlocked: Boolean,
    isLightMode: Boolean = false,
    stats: TradeStats,
    onOpenConnectionModal: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleBackgroundAlerts: () -> Unit,
    onToggleLightMode: () -> Unit = {},
    onTriggerOwnerUnlock: () -> Unit = {}
) {
    val colors = TerminalTheme.colors
    var logoTapCount by remember { mutableIntStateOf(0) }
    var lastLogoTapMs by remember { mutableLongStateOf(0L) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    colors = listOf(colors.surface, colors.background)
                )
            )
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        // Compact Top Header Bar (Title + Status Pill + Action Icons)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(colors.emeraldContainer)
                        .border(1.dp, colors.emeraldBuy.copy(alpha = 0.45f), RoundedCornerShape(9.dp))
                        .clickable {
                            val now = System.currentTimeMillis()
                            if (now - lastLogoTapMs > 2_000L) {
                                logoTapCount = 1
                            } else {
                                logoTapCount += 1
                            }
                            lastLogoTapMs = now
                            if (logoTapCount >= 5) {
                                logoTapCount = 0
                                onTriggerOwnerUnlock()
                            }
                        }
                        .testTag("header_logo_box"),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CandlestickChart,
                        contentDescription = "Digital Vertex logo",
                        tint = colors.emeraldBuy,
                        modifier = Modifier.size(19.dp)
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .combinedClickable(
                            onClick = {},
                            onLongClick = onTriggerOwnerUnlock
                        )
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text(
                            text = "Digital Vertex",
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.Bold,
                                fontSize = 16.sp
                            ),
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("header_title_text")
                        )
                        if (isAdminUnlocked) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = colors.goldContainer,
                                border = BorderStroke(1.dp, colors.goldAccent.copy(alpha = 0.5f))
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.AdminPanelSettings,
                                        contentDescription = "Admin mode active",
                                        tint = colors.goldAccent,
                                        modifier = Modifier.size(9.dp)
                                    )
                                    Spacer(modifier = Modifier.width(2.dp))
                                    Text(
                                        text = "ADMIN",
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontSize = 8.sp,
                                            fontWeight = FontWeight.Bold
                                        ),
                                        color = colors.goldAccent
                                    )
                                }
                            }
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        StatusBadgePill(
                            status = connectionStatus,
                            onClick = onOpenConnectionModal
                        )
                        Text(
                            text = "· By Muhammad Zain",
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium
                            ),
                            color = colors.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(0.dp)
            ) {
                IconButton(
                    onClick = onToggleLightMode,
                    modifier = Modifier
                        .size(40.dp)
                        .minimumInteractiveComponentSize()
                        .testTag("light_dark_toggle_button")
                ) {
                    Icon(
                        imageVector = if (isLightMode) Icons.Rounded.DarkMode else Icons.Rounded.LightMode,
                        contentDescription = if (isLightMode) "Switch to Dark Mode" else "Switch to Light Mode",
                        tint = colors.goldAccent,
                        modifier = Modifier.size(20.dp)
                    )
                }

                IconButton(
                    onClick = onToggleBackgroundAlerts,
                    modifier = Modifier
                        .size(40.dp)
                        .minimumInteractiveComponentSize()
                        .testTag("background_alerts_toggle_button")
                ) {
                    Icon(
                        imageVector = if (backgroundAlertsEnabled) {
                            Icons.Rounded.NotificationsActive
                        } else {
                            Icons.Rounded.NotificationsOff
                        },
                        contentDescription = if (backgroundAlertsEnabled) {
                            "Disable background push alerts"
                        } else {
                            "Enable background push alerts"
                        },
                        tint = if (backgroundAlertsEnabled) colors.goldAccent else colors.textMuted,
                        modifier = Modifier.size(20.dp)
                    )
                }

                IconButton(
                    onClick = onToggleMute,
                    modifier = Modifier
                        .size(40.dp)
                        .minimumInteractiveComponentSize()
                        .testTag("mute_toggle_button")
                ) {
                    Icon(
                        imageVector = if (isSoundMuted) {
                            Icons.AutoMirrored.Rounded.VolumeOff
                        } else {
                            Icons.AutoMirrored.Rounded.VolumeUp
                        },
                        contentDescription = if (isSoundMuted) "Unmute signal alerts" else "Mute signal alerts",
                        tint = if (isSoundMuted) colors.textMuted else colors.emeraldBuy,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        // Compact Single-Row Performance Strip (Profit %, Win Ratio %, Active)
        PerformanceMetricsBar(stats = stats)
    }
}

@Composable
fun StatusBadgePill(
    status: ConnectionStatus,
    onClick: () -> Unit
) {
    val colors = TerminalTheme.colors
    val shouldPulse = status == ConnectionStatus.FIREBASE_LIVE || status == ConnectionStatus.CONNECTING
    val infiniteTransition = rememberInfiniteTransition(label = "live_pulse")
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_alpha"
    )

    val (dotColor, containerColor, textColor) = when (status) {
        ConnectionStatus.FIREBASE_LIVE -> Triple(colors.emeraldBuy, colors.emeraldContainer, colors.emeraldBuy)
        ConnectionStatus.DEMO_MODE -> Triple(colors.goldAccent, colors.goldContainer, colors.goldAccent)
        ConnectionStatus.CONNECTING -> Triple(colors.cyanInfo, colors.surfaceElevated, colors.cyanInfo)
        ConnectionStatus.DISCONNECTED -> Triple(colors.crimsonSell, colors.crimsonContainer, colors.crimsonSell)
    }

    val animatedBg by animateColorAsState(targetValue = containerColor, label = "status_bg")

    Surface(
        shape = RoundedCornerShape(50),
        color = animatedBg,
        border = BorderStroke(1.dp, dotColor.copy(alpha = 0.35f)),
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .testTag("top_status_badge")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .graphicsLayer { alpha = if (shouldPulse) pulseAlpha else 1f }
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = status.label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 8.5.sp
                ),
                color = textColor
            )
            if (status == ConnectionStatus.FIREBASE_LIVE) {
                Spacer(modifier = Modifier.width(3.dp))
                Icon(
                    imageVector = Icons.Rounded.CloudDone,
                    contentDescription = null,
                    tint = textColor,
                    modifier = Modifier.size(9.dp)
                )
            }
        }
    }
}

@Composable
fun PerformanceMetricsBar(stats: TradeStats) {
    val colors = TerminalTheme.colors
    val todayPnlColor = if (stats.todayNetPnl >= 0.0) colors.emeraldBuy else colors.crimsonSell
    val yesterdayPnlColor = if (stats.yesterdayNetPnl >= 0.0) colors.emeraldBuy else colors.crimsonSell
    val totalDecided = stats.todayWins + stats.todayLosses + stats.yesterdayWins + stats.yesterdayLosses
    val winRateColor = when {
        stats.winRate >= 60.0 -> colors.emeraldBuy
        stats.winRate >= 45.0 -> colors.goldAccent
        totalDecided == 0L -> colors.textSecondary
        else -> colors.crimsonSell
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.surfaceElevated,
        border = BorderStroke(1.dp, colors.border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .padding(vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CompactMetricCell(
                title = "TODAY",
                value = formatPnlPercent(stats.todayNetPnl),
                valueColor = todayPnlColor,
                subtitle = "${stats.todayWins}W/${stats.todayLosses}L",
                modifier = Modifier.weight(1.1f)
            )
            VerticalDivider(
                thickness = 1.dp,
                color = colors.borderSubtle,
                modifier = Modifier.fillMaxHeight().padding(vertical = 3.dp)
            )
            CompactMetricCell(
                title = "WIN %",
                value = String.format(Locale.US, "%.0f%%", stats.winRate),
                valueColor = winRateColor,
                subtitle = "${stats.todayWins + stats.yesterdayWins} wins",
                modifier = Modifier.weight(0.95f)
            )
            VerticalDivider(
                thickness = 1.dp,
                color = colors.borderSubtle,
                modifier = Modifier.fillMaxHeight().padding(vertical = 3.dp)
            )
            CompactMetricCell(
                title = "YEST",
                value = formatPnlPercent(stats.yesterdayNetPnl),
                valueColor = yesterdayPnlColor,
                subtitle = "${stats.yesterdayWins}W/${stats.yesterdayLosses}L",
                modifier = Modifier.weight(1.05f)
            )
            VerticalDivider(
                thickness = 1.dp,
                color = colors.borderSubtle,
                modifier = Modifier.fillMaxHeight().padding(vertical = 3.dp)
            )
            CompactMetricCell(
                title = "LIVE",
                value = stats.activeCount.toString(),
                valueColor = colors.goldAccent,
                subtitle = "Running",
                modifier = Modifier.weight(0.75f)
            )
        }
    }
}

@Composable
private fun CompactMetricCell(
    title: String,
    value: String,
    valueColor: Color,
    subtitle: String,
    modifier: Modifier = Modifier
) {
    val colors = TerminalTheme.colors
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.padding(horizontal = 4.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 8.5.sp,
                fontWeight = FontWeight.Bold
            ),
            color = colors.textMuted,
            maxLines = 1,
            softWrap = false
        )
        Text(
            text = value,
            style = TabularMonoStyle.copy(
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold
            ),
            color = valueColor,
            maxLines = 1,
            softWrap = false
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.5.sp),
            color = colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
