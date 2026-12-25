package com.clipbridge.x8.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.ContentPasteGo
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import com.clipbridge.x8.service.SyncUiState
import com.clipbridge.x8.service.TransferStatus
import com.clipbridge.x8.service.TransferTask
import com.clipbridge.x8.transport.TransportChannel
import com.clipbridge.x8.ui.flclash.CookieBackdrop
import com.clipbridge.x8.ui.flclash.DashboardBlock
import com.clipbridge.x8.ui.flclash.DashboardCard
import com.clipbridge.x8.ui.flclash.DashboardCardHeader
import com.clipbridge.x8.ui.flclash.DashboardChip
import com.clipbridge.x8.ui.flclash.DashboardChipTone
import com.clipbridge.x8.ui.flclash.DashboardCorner
import com.clipbridge.x8.ui.flclash.DashboardMetaCell
import com.clipbridge.x8.ui.flclash.DashboardSwitchRow
import com.clipbridge.x8.ui.flclash.OutboundStartToggle
import com.clipbridge.x8.ui.theme.LocalDashboardColors

private data class ChannelStatusItem(
    val channel: TransportChannel,
    val label: String,
    val icon: ImageVector,
    val configured: Boolean
)

@Composable
fun DashboardScreen(
    syncState: SyncUiState,
    transferTasks: List<TransferTask>,
    pairingSummary: String,
    backendChannelLabel: String,
    manualIp: String,
    meshIp: String,
    relayEnabled: Boolean,
    btMac: String,
    fluidCloud: Boolean,
    hideRecents: Boolean,
    onToggleService: (Boolean) -> Unit,
    onPushClipboard: () -> Unit,
    onFluidCloudChanged: (Boolean) -> Unit,
    onHideRecentsChanged: (Boolean) -> Unit,
    onChannelClick: (TransportChannel) -> Unit,
    onOpenPairingSheet: () -> Unit,
    onOpenBackendChannelSheet: () -> Unit,
    onOpenTransfersTab: () -> Unit,
    onOpenSaveDir: () -> Unit,
    topContentPadding: Dp = 0.dp,
    modifier: Modifier = Modifier
) {
    val colors = LocalDashboardColors.current
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current

    val heroTitle = when {
        !syncState.running -> "未启动"
        syncState.channel == TransportChannel.USB -> "USB 有线"
        syncState.channel == TransportChannel.LAN -> "Wi-Fi 局域网"
        syncState.channel == TransportChannel.MESH -> "虚拟组网"
        syncState.channel == TransportChannel.CLOUD_RELAY -> "云端加密中转"
        syncState.channel == TransportChannel.BLUETOOTH -> "蓝牙兜底"
        else -> "等待连接"
    }

    val statusTone = when {
        !syncState.running -> DashboardChipTone.IDLE
        syncState.channel == TransportChannel.CLOUD_RELAY -> DashboardChipTone.WARN
        syncState.channel != TransportChannel.NONE -> DashboardChipTone.OK
        else -> DashboardChipTone.PRIMARY
    }

    val statusChipLabel = when {
        !syncState.running -> "已停止"
        syncState.channel != TransportChannel.NONE -> "已连接"
        else -> "运行中"
    }

    val activeChannelLabel = when (syncState.channel) {
        TransportChannel.USB -> "USB"
        TransportChannel.LAN -> "局域网"
        TransportChannel.WIFI_DIRECT -> "Wi-Fi 直连"
        TransportChannel.MESH -> "组网"
        TransportChannel.CLOUD_RELAY -> "云中转"
        TransportChannel.BLUETOOTH -> "蓝牙"
        TransportChannel.NONE -> if (syncState.running) "探测中" else "离线"
    }

    val channels = listOf(
        ChannelStatusItem(TransportChannel.USB, "USB", Icons.Rounded.Usb, configured = true),
        ChannelStatusItem(TransportChannel.LAN, "局域网", Icons.Rounded.Wifi, configured = true),
        ChannelStatusItem(TransportChannel.MESH, "组网", Icons.Rounded.Lan, configured = meshIp.isNotBlank()),
        ChannelStatusItem(TransportChannel.CLOUD_RELAY, "云中转", Icons.Rounded.Cloud, configured = relayEnabled),
        ChannelStatusItem(TransportChannel.BLUETOOTH, "蓝牙", Icons.Rounded.Bluetooth, configured = btMac.isNotBlank())
    )

    val activeCount = transferTasks.count { it.status == TransferStatus.ACTIVE }
    val pausedCount = transferTasks.count { it.status == TransferStatus.PAUSED }
    val transferMeta = when {
        activeCount > 0 && pausedCount > 0 -> "进行 $activeCount · 暂停 $pausedCount"
        activeCount > 0 -> "进行中 $activeCount 项"
        pausedCount > 0 -> "暂停 $pausedCount 项"
        transferTasks.isNotEmpty() -> "${transferTasks.size} 条记录"
        else -> "暂无任务"
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Spacer(Modifier.height(topContentPadding + 4.dp))

        // 1. 核心状态卡片（复刻 FlClash StatusCard + CookieBackdrop + OutboundStartToggle）
        DashboardCard(
            padding = PaddingValues(0.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(DashboardCorner.mobileCard))
            ) {
                // 上半部分：状态文字 + 右侧大按钮 + 精确同心对齐的 CookieBackdrop
                Box(modifier = Modifier.fillMaxWidth()) {
                    Box(modifier = Modifier.matchParentSize()) {
                        CookieBackdrop(
                            running = syncState.running,
                            size = 216.dp,
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .offset(x = 49.dp, y = 0.dp)
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 20.dp, top = 18.dp, end = 16.dp, bottom = 18.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Sensors,
                                    contentDescription = null,
                                    tint = cs.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "同步状态",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = cs.onSurface
                                )
                                DashboardChip(
                                    label = statusChipLabel,
                                    tone = statusTone,
                                    showDot = syncState.running
                                )
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    text = heroTitle,
                                    fontSize = 26.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = (-0.4).sp,
                                    color = cs.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val displayDetail = if (!syncState.running && syncState.detail.contains("下方开关")) {
                                    "点击右侧按钮启动同步"
                                } else {
                                    syncState.detail
                                }
                                val detailIsSuccess = displayDetail.contains("已推送") ||
                                    displayDetail.contains("推送成功") ||
                                    displayDetail.contains("已发送") ||
                                    displayDetail.contains("同步成功")
                                val detailIsError = displayDetail.contains("失败") ||
                                    displayDetail.contains("错误") ||
                                    displayDetail.contains("异常")
                                val detailIsWarn = displayDetail.contains("为空") ||
                                    displayDetail.contains("未连接") ||
                                    displayDetail.contains("相同") ||
                                    displayDetail.contains("无变化")
                                val detailColor by animateColorAsState(
                                    targetValue = when {
                                        detailIsError -> cs.error
                                        detailIsSuccess -> colors.ok
                                        detailIsWarn -> colors.warn
                                        else -> cs.onSurfaceVariant
                                    },
                                    animationSpec = tween(220),
                                    label = "statusDetailColor"
                                )
                                AnimatedContent(
                                    targetState = displayDetail,
                                    transitionSpec = {
                                        (fadeIn(tween(220)) + slideInVertically { it / 3 }) togetherWith
                                            (fadeOut(tween(150)) + slideOutVertically { -it / 3 })
                                    },
                                    label = "statusDetailAnim"
                                ) { text ->
                                    Text(
                                        text = text,
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
                                        fontWeight = if (detailIsSuccess || detailIsError || detailIsWarn) {
                                            FontWeight.SemiBold
                                        } else {
                                            FontWeight.Normal
                                        },
                                        color = detailColor,
                                        minLines = 2,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.width(12.dp))

                        OutboundStartToggle(
                            running = syncState.running,
                            onToggle = { onToggleService(!syncState.running) },
                            size = 86.dp
                        )
                    }
                }

                // 下半部分：跨全宽展示电脑配对 & 后台通道，避免 IP 截断
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    DashboardMetaCell(
                        label = "电脑配对",
                        value = pairingSummary,
                        picks = true,
                        onClick = onOpenPairingSheet,
                        modifier = Modifier.weight(1.25f)
                    )
                    DashboardMetaCell(
                        label = "后台通道",
                        value = backendChannelLabel,
                        picks = true,
                        onClick = onOpenBackendChannelSheet,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // 2. 通道状态与一键推送卡片（参照 FlClash ServiceStatusCard）
        DashboardCard {
            DashboardCardHeader(
                icon = Icons.Rounded.Hub,
                title = "通道与推送",
                trailing = {
                    DashboardChip(
                        label = activeChannelLabel,
                        tone = if (syncState.channel != TransportChannel.NONE) {
                            DashboardChipTone.OK
                        } else {
                            DashboardChipTone.IDLE
                        },
                        showDot = syncState.channel != TransportChannel.NONE
                    )
                }
            )
            Spacer(Modifier.height(12.dp))

            // 一键推送主按钮块（带明确的颜色切换、对勾图标与弹性缩放反馈）
            var pushPulseTick by remember { mutableIntStateOf(0) }
            val pushSuccess = pushPulseTick > 0
            LaunchedEffect(pushPulseTick) {
                if (pushPulseTick > 0) {
                    delay(1800L)
                    pushPulseTick = 0
                }
            }
            val pushScale by animateFloatAsState(
                targetValue = if (pushSuccess) 0.985f else 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMedium
                ),
                label = "pushScale"
            )
            val pushBg by animateColorAsState(
                targetValue = when {
                    pushSuccess -> colors.okFill
                    syncState.running -> cs.primaryContainer
                    else -> colors.tone
                },
                animationSpec = tween(220),
                label = "pushBg"
            )
            val pushIconBg by animateColorAsState(
                targetValue = when {
                    pushSuccess -> colors.ok
                    syncState.running -> cs.primary
                    else -> colors.card
                },
                animationSpec = tween(220),
                label = "pushIconBg"
            )
            val pushContentFg by animateColorAsState(
                targetValue = when {
                    pushSuccess -> colors.onOkFill
                    syncState.running -> cs.onPrimaryContainer
                    else -> cs.onSurface
                },
                animationSpec = tween(220),
                label = "pushContentFg"
            )

            DashboardBlock(
                color = pushBg,
                padding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                onClick = {
                    if (syncState.running) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        pushPulseTick += 1
                    } else {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                    onPushClipboard()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        scaleX = pushScale
                        scaleY = pushScale
                    }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .shadow(
                                elevation = if (syncState.running || pushSuccess) 6.dp else 3.dp,
                                shape = CircleShape,
                                ambientColor = Color.Black.copy(alpha = 0.08f),
                                spotColor = when {
                                    pushSuccess -> colors.ok.copy(alpha = 0.40f)
                                    syncState.running -> cs.primary.copy(alpha = 0.35f)
                                    else -> Color.Black.copy(alpha = 0.12f)
                                }
                            )
                            .clip(CircleShape)
                            .background(pushIconBg),
                        contentAlignment = Alignment.Center
                    ) {
                        AnimatedContent(
                            targetState = pushSuccess,
                            transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
                            label = "pushIconAnim"
                        ) { sent ->
                            Icon(
                                imageVector = if (sent) Icons.Rounded.CheckCircle else Icons.Rounded.ContentPasteGo,
                                contentDescription = null,
                                tint = if (sent || syncState.running) Color.White else cs.onSurfaceVariant,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (pushSuccess) "已触发剪切板推送" else "立即推送当前剪切板",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = pushContentFg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = when {
                                pushSuccess -> syncState.detail.ifBlank { "正在同步至电脑，请稍候" }
                                syncState.running -> "将手机剪切板内容同步至 Win11"
                                else -> "请先点击上方按钮启动同步服务"
                            },
                            fontSize = 12.sp,
                            color = if (pushSuccess || syncState.running) {
                                pushContentFg.copy(alpha = 0.86f)
                            } else {
                                cs.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Icon(
                        imageVector = if (pushSuccess) Icons.Rounded.CheckCircle else Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = if (pushSuccess || syncState.running) pushContentFg else cs.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            // 5 通道状态紧凑网格（2 行：第 1 行 3 列紧凑卡片，第 2 行 2 列宽幅带状态徽标卡片）
            val row1 = channels.take(3)
            val row2 = channels.drop(3)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    row1.forEach { item ->
                        ChannelTile(
                            item = item,
                            active = syncState.running && syncState.channel == item.channel,
                            compact = true,
                            onClick = { onChannelClick(item.channel) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    row2.forEach { item ->
                        ChannelTile(
                            item = item,
                            active = syncState.running && syncState.channel == item.channel,
                            compact = false,
                            onClick = { onChannelClick(item.channel) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // 3. 系统体验开关卡片（复刻 FlClash NetworkTakeoverCard）
        DashboardCard {
            DashboardCardHeader(
                icon = Icons.Rounded.Tune,
                title = "系统体验"
            )
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DashboardSwitchRow(
                    icon = Icons.Rounded.NotificationsActive,
                    title = "流体云胶囊",
                    subtitle = if (fluidCloud) "已开启 · 顶部实时状态" else "已关闭",
                    checked = fluidCloud,
                    onCheckedChange = onFluidCloudChanged
                )
                DashboardSwitchRow(
                    icon = Icons.Rounded.VisibilityOff,
                    title = "隐藏最近任务卡片",
                    subtitle = if (hideRecents) "已开启 · 多任务视图隐身" else "已关闭",
                    checked = hideRecents,
                    onCheckedChange = onHideRecentsChanged
                )
            }
        }

        // 4. 快捷入口双列卡片
        DashboardCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ShortcutTile(
                    icon = Icons.Rounded.SwapVert,
                    title = "传输任务",
                    subtitle = transferMeta,
                    highlight = activeCount > 0 || pausedCount > 0,
                    onClick = onOpenTransfersTab,
                    modifier = Modifier.weight(1f)
                )
                ShortcutTile(
                    icon = Icons.Rounded.FolderOpen,
                    title = "保存位置",
                    subtitle = "Download/ClipBridge",
                    highlight = false,
                    onClick = onOpenSaveDir,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // 为底部悬浮导航栏留出滚动空间
        Spacer(Modifier.height(92.dp))
    }
}

@Composable
private fun ChannelTile(
    item: ChannelStatusItem,
    active: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalDashboardColors.current
    val cs = MaterialTheme.colorScheme
    val bg = when {
        active -> colors.okFill
        else -> colors.tone
    }
    val fg = when {
        active -> colors.onOkFill
        item.configured -> cs.onSurface
        else -> cs.onSurfaceVariant
    }
    val iconBadgeBg = when {
        active -> colors.ok
        else -> colors.card
    }
    val iconTint = when {
        active -> androidx.compose.ui.graphics.Color.White
        item.configured -> cs.onSurface
        else -> cs.onSurfaceVariant
    }
    val dotColor = when {
        active -> colors.ok
        item.configured -> cs.primary.copy(alpha = 0.65f)
        else -> cs.outline
    }
    val stateText = when {
        active -> "活跃"
        item.configured -> "就绪"
        else -> "待配"
    }

    DashboardBlock(
        modifier = modifier,
        radius = 16.dp,
        color = bg,
        padding = PaddingValues(
            horizontal = if (compact) 7.dp else 9.dp,
            vertical = 8.dp
        ),
        onClick = onClick
    ) {
        if (compact) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .shadow(
                            elevation = if (active) 4.dp else 1.dp,
                            shape = RoundedCornerShape(8.dp),
                            ambientColor = Color.Black.copy(alpha = 0.06f),
                            spotColor = if (active) colors.ok.copy(alpha = 0.35f) else Color.Black.copy(alpha = 0.10f)
                        )
                        .clip(RoundedCornerShape(8.dp))
                        .background(iconBadgeBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(14.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.label,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = fg,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        lineHeight = 14.sp
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                        Text(
                            text = stateText,
                            fontSize = 10.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = fg.copy(alpha = if (active) 0.95f else 0.72f),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            lineHeight = 12.sp
                        )
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .shadow(
                            elevation = if (active) 4.dp else 1.dp,
                            shape = RoundedCornerShape(8.dp),
                            ambientColor = Color.Black.copy(alpha = 0.06f),
                            spotColor = if (active) colors.ok.copy(alpha = 0.35f) else Color.Black.copy(alpha = 0.10f)
                        )
                        .clip(RoundedCornerShape(8.dp))
                        .background(iconBadgeBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(15.dp)
                    )
                }
                Text(
                    text = item.label,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = fg,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(
                            if (active) colors.ok.copy(alpha = 0.16f)
                            else colors.card.copy(alpha = 0.85f)
                        )
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                        Text(
                            text = stateText,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (active) colors.onOkFill else cs.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ShortcutTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    highlight: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalDashboardColors.current
    val cs = MaterialTheme.colorScheme

    DashboardBlock(
        modifier = modifier,
        radius = DashboardCorner.block,
        color = if (highlight) cs.primaryContainer else colors.tone,
        padding = PaddingValues(14.dp),
        onClick = onClick
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .shadow(
                        elevation = 3.dp,
                        shape = CircleShape,
                        ambientColor = Color.Black.copy(alpha = 0.06f),
                        spotColor = if (highlight) cs.primary.copy(alpha = 0.32f) else Color.Black.copy(alpha = 0.12f)
                    )
                    .clip(CircleShape)
                    .background(if (highlight) cs.primary else colors.card),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (highlight) cs.onPrimary else cs.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (highlight) cs.onPrimaryContainer else cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    fontSize = 11.sp,
                    color = if (highlight) {
                        cs.onPrimaryContainer.copy(alpha = 0.8f)
                    } else {
                        cs.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
