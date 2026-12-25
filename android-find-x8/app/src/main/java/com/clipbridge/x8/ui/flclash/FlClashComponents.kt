package com.clipbridge.x8.ui.flclash

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clipbridge.x8.ui.theme.LocalDashboardColors
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect

/** 对齐 FlClash DashboardCorner */
object DashboardCorner {
    val mobileCard = 32.dp
    val block = 20.dp
    val tab = 16.dp
    val badge = 14.dp
}

/** 对齐 FlClash DashboardCard */
@Composable
fun DashboardCard(
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = LocalDashboardColors.current
    val shape = RoundedCornerShape(DashboardCorner.mobileCard)
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (onClick != null && isPressed) 0.985f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "cardPressScale"
    )

    val cardBorderBrush = Brush.verticalGradient(
        colors = if (colors.isDark) {
            listOf(
                Color.White.copy(alpha = 0.14f),
                Color.White.copy(alpha = 0.05f),
                Color.White.copy(alpha = 0.02f)
            )
        } else {
            listOf(
                Color.White.copy(alpha = 0.95f),
                Color.White.copy(alpha = 0.40f),
                Color.Black.copy(alpha = 0.07f)
            )
        }
    )

    val cardModifier = modifier
        .fillMaxWidth()
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .shadow(
            elevation = if (colors.isDark) 10.dp else 14.dp,
            shape = shape,
            ambientColor = Color.Black.copy(alpha = if (colors.isDark) 0.50f else 0.06f),
            spotColor = Color.Black.copy(alpha = if (colors.isDark) 0.56f else 0.11f)
        )

    Surface(
        modifier = cardModifier,
        shape = shape,
        color = colors.card,
        border = BorderStroke(0.9.dp, cardBorderBrush),
        onClick = onClick ?: {},
        enabled = onClick != null,
        interactionSource = interactionSource
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(padding),
            content = content
        )
    }
}

/** 对齐 FlClash DashboardCardHeader */
@Composable
fun DashboardCardHeader(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    leadingChip: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    showChevron: Boolean = false
) {
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(28.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = title,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (leadingChip != null) {
            Spacer(Modifier.width(8.dp))
            leadingChip()
        }
        Spacer(Modifier.weight(1f))
        if (trailing != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                content = trailing
            )
        }
        if (showChevron) {
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

enum class DashboardChipTone { IDLE, OK, WARN, ERROR, PRIMARY }

/** 对齐 FlClash DashboardChip */
@Composable
fun DashboardChip(
    label: String,
    tone: DashboardChipTone = DashboardChipTone.IDLE,
    showDot: Boolean = false,
    large: Boolean = false,
    modifier: Modifier = Modifier
) {
    val colors = LocalDashboardColors.current
    val cs = MaterialTheme.colorScheme
    val (bg, fg) = when (tone) {
        DashboardChipTone.IDLE -> colors.tone to cs.onSurfaceVariant
        DashboardChipTone.OK -> colors.okFill to colors.onOkFill
        DashboardChipTone.WARN -> colors.warnFill to colors.onWarnFill
        DashboardChipTone.ERROR -> colors.errorFill to colors.onErrorFill
        DashboardChipTone.PRIMARY -> cs.primaryContainer to cs.onPrimaryContainer
    }
    val animBg by animateColorAsState(bg, tween(200), label = "chipBg")
    val animFg by animateColorAsState(fg, tween(200), label = "chipFg")

    Box(
        modifier = modifier
            .height(if (large) 28.dp else 24.dp)
            .clip(CircleShape)
            .background(animBg)
            .padding(horizontal = if (large) 12.dp else 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (showDot) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(animFg)
                )
            }
            Text(
                text = label,
                fontSize = if (large) 12.sp else 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = animFg,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")
            )
        }
    }
}

/** 对齐 FlClash DashboardBlock */
@Composable
fun DashboardBlock(
    modifier: Modifier = Modifier,
    radius: Dp = DashboardCorner.block,
    color: Color? = null,
    padding: PaddingValues = PaddingValues(12.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val colors = LocalDashboardColors.current
    val shape = RoundedCornerShape(radius)
    val fill = color ?: colors.tone
    val blockBorder = Brush.verticalGradient(
        colors = if (colors.isDark) {
            listOf(
                Color.White.copy(alpha = 0.10f),
                Color.White.copy(alpha = 0.02f)
            )
        } else {
            listOf(
                Color.White.copy(alpha = 0.85f),
                Color.Black.copy(alpha = 0.045f)
            )
        }
    )
    Surface(
        modifier = modifier,
        shape = shape,
        color = fill,
        border = BorderStroke(0.75.dp, blockBorder),
        onClick = onClick ?: {},
        enabled = onClick != null
    ) {
        Box(
            modifier = Modifier.padding(padding),
            content = content
        )
    }
}

/** 对齐 FlClash network_takeover.dart 的 DashboardSwitchRow */
@Composable
fun DashboardSwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val colors = LocalDashboardColors.current
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(DashboardCorner.block)

    val badgeBg = if (checked) cs.primaryContainer else colors.card
    val badgeFg by animateColorAsState(
        targetValue = if (checked) cs.onPrimaryContainer else cs.onSurfaceVariant,
        animationSpec = tween(220),
        label = "switchIconTint"
    )

    val rowBorder = Brush.verticalGradient(
        colors = if (colors.isDark) {
            listOf(
                Color.White.copy(alpha = 0.10f),
                Color.White.copy(alpha = 0.02f)
            )
        } else {
            listOf(
                Color.White.copy(alpha = 0.85f),
                Color.Black.copy(alpha = 0.045f)
            )
        }
    )

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = colors.tone,
        border = BorderStroke(0.75.dp, rowBorder),
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onCheckedChange(!checked)
        }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, top = 10.dp, end = 12.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MorphShapeBadge(
                morphed = checked,
                color = badgeBg,
                size = 38.dp
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = badgeFg,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Text(
                    text = title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        fontSize = 12.sp,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Switch(
                checked = checked,
                onCheckedChange = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onCheckedChange(it)
                }
            )
        }
    }
}

/** 对齐 FlClash run_status.dart 的 _Cell */
@Composable
fun DashboardMetaCell(
    label: String,
    value: String,
    picks: Boolean = false,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    val base = if (onClick != null) {
        modifier
            .clip(shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    } else {
        modifier.padding(horizontal = 8.dp, vertical = 4.dp)
    }

    Column(
        modifier = base,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            color = cs.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = value,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = cs.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (picks) {
                Icon(
                    imageVector = Icons.Rounded.UnfoldMore,
                    contentDescription = null,
                    tint = cs.onSurfaceVariant,
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    }
}

data class DockDestination(
    val label: String,
    val icon: ImageVector,
    val selectedIcon: ImageVector = icon,
    val showBadgeDot: Boolean = false
)

/**
 * 复刻 FlClash home.dart 的液态玻璃悬浮底部胶囊导航栏 (NavigationDock)：
 * - 半透明通透玻璃底色 + 双层高光渐变折射描边 + 顶部镜面光泽；
 * - 独立高亮胶囊通过弹簧动画在等宽 Tab 槽位间平滑滑动；
 * - 选中图标/文字弹性缩放，按压微缩回弹。
 */
@Composable
fun FloatingNavigationDock(
    destinations: List<DockDestination>,
    selectedIndex: Int,
    onSelected: (Int) -> Unit,
    hazeState: HazeState,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val colors = LocalDashboardColors.current
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current

    val count = destinations.size.coerceAtLeast(1)
    val dockPaddingH = 6.dp
    val dockPaddingV = 6.dp
    val pillHeight = 50.dp

    val glassBorderBrush = Brush.verticalGradient(
        colors = if (colors.isDark) {
            listOf(
                Color.White.copy(alpha = 0.40f),
                Color.White.copy(alpha = 0.20f),
                Color.White.copy(alpha = 0.14f)
            )
        } else {
            listOf(
                Color.White.copy(alpha = 0.90f),
                Color.Black.copy(alpha = 0.14f),
                Color.Black.copy(alpha = 0.22f)
            )
        }
    )
    val pillBgColor = if (colors.isDark) {
        cs.primary.copy(alpha = 0.36f)
    } else {
        cs.primary.copy(alpha = 0.26f)
    }
    val pillBorderBrush = Brush.verticalGradient(
        colors = if (colors.isDark) {
            listOf(
                Color.White.copy(alpha = 0.24f),
                cs.primary.copy(alpha = 0.18f)
            )
        } else {
            listOf(
                Color.White.copy(alpha = 0.72f),
                cs.primary.copy(alpha = 0.18f)
            )
        }
    )

    val hazeStyle = HazeStyle(
        backgroundColor = if (colors.isDark) Color(0xFF141720) else Color(0xFFF5F7FB),
        tint = HazeTint(
            if (colors.isDark) Color(0xFF141720).copy(alpha = 0.14f)
            else Color.White.copy(alpha = 0.08f)
        ),
        blurRadius = 3.dp,
        noiseFactor = 0f
    )

    val outerShadowPaint = remember(colors.isDark) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(if (colors.isDark) 110 else 36, 0, 0, 0)
            maskFilter = android.graphics.BlurMaskFilter(28f, android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
    }

    var isDragging by remember { mutableStateOf(false) }
    var dragIndexFloat by remember { mutableFloatStateOf(selectedIndex.toFloat()) }
    var lastHapticIndex by remember { mutableIntStateOf(selectedIndex) }
    val currentSelectedIndex by rememberUpdatedState(selectedIndex)
    val currentOnSelected by rememberUpdatedState(onSelected)

    val activeIndexFloat by animateFloatAsState(
        targetValue = if (isDragging) dragIndexFloat else selectedIndex.toFloat(),
        animationSpec = spring(
            dampingRatio = if (isDragging) 0.9f else 0.72f,
            stiffness = if (isDragging) 1200f else 380f
        ),
        label = "dockIndicatorSlide"
    )
    val highlightedIndex = if (isDragging) {
        kotlin.math.round(dragIndexFloat).toInt().coerceIn(0, count - 1)
    } else {
        selectedIndex
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(bottom = 14.dp, start = 20.dp, end = 20.dp),
        contentAlignment = Alignment.Center
    ) {
        val innerMaxWidth = (maxWidth - dockPaddingH * 2).coerceAtLeast(240.dp)
        val slotWidth = (innerMaxWidth / count).coerceIn(96.dp, 124.dp)
        val slotWidthPx = with(density) { slotWidth.toPx() }
        val indicatorOffsetX = slotWidth * activeIndexFloat

        Box(
            modifier = Modifier
                .drawBehind {
                    val radius = size.height / 2f
                    val innerPath = Path().apply {
                        addRoundRect(
                            RoundRect(
                                left = 0f,
                                top = 0f,
                                right = size.width,
                                bottom = size.height,
                                cornerRadius = CornerRadius(radius, radius)
                            )
                        )
                    }
                    // 仅在胶囊外部绘制柔和投影，避免阴影从半透明液态玻璃内部透上来
                    clipPath(innerPath, clipOp = ClipOp.Difference) {
                        drawIntoCanvas { canvas ->
                            canvas.nativeCanvas.drawRoundRect(
                                0f,
                                8.dp.toPx(),
                                size.width,
                                size.height + 8.dp.toPx(),
                                radius,
                                radius,
                                outerShadowPaint
                            )
                        }
                    }
                }
                .clip(CircleShape)
                .hazeEffect(state = hazeState, style = hazeStyle)
                .border(width = 1.25.dp, brush = glassBorderBrush, shape = CircleShape)
                .pointerInput(count, slotWidthPx) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            isDragging = true
                            val paddingPx = dockPaddingH.toPx()
                            val idx = ((offset.x - paddingPx) / slotWidthPx - 0.5f)
                                .coerceIn(0f, (count - 1).toFloat())
                            dragIndexFloat = idx
                            lastHapticIndex = kotlin.math.round(idx).toInt().coerceIn(0, count - 1)
                        },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            val paddingPx = dockPaddingH.toPx()
                            val idx = ((change.position.x - paddingPx) / slotWidthPx - 0.5f)
                                .coerceIn(0f, (count - 1).toFloat())
                            dragIndexFloat = idx
                            val snapped = kotlin.math.round(idx).toInt().coerceIn(0, count - 1)
                            if (snapped != lastHapticIndex) {
                                lastHapticIndex = snapped
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        },
                        onDragEnd = {
                            val target = kotlin.math.round(dragIndexFloat).toInt().coerceIn(0, count - 1)
                            isDragging = false
                            if (target != currentSelectedIndex) {
                                currentOnSelected(target)
                            }
                        },
                        onDragCancel = {
                            isDragging = false
                        }
                    )
                }
                .padding(horizontal = dockPaddingH, vertical = dockPaddingV)
        ) {
            // 底层弹性滑动玻璃胶囊指示器
            Box(
                modifier = Modifier
                    .offset(x = indicatorOffsetX)
                    .width(slotWidth)
                    .height(pillHeight)
                    .clip(CircleShape)
                    .background(pillBgColor)
                    .border(width = 0.8.dp, brush = pillBorderBrush, shape = CircleShape)
            )

            // 顶层固定等宽 Tab 槽位
            Row(verticalAlignment = Alignment.CenterVertically) {
                destinations.forEachIndexed { index, dest ->
                    val selected = index == highlightedIndex
                    val interactionSource = remember { MutableInteractionSource() }
                    val isPressed by interactionSource.collectIsPressedAsState()

                    val contentColor by animateColorAsState(
                        targetValue = if (selected) {
                            if (colors.isDark) lerp(cs.primary, Color.White, 0.12f)
                            else lerp(cs.primary, Color.Black, 0.18f)
                        } else {
                            cs.onSurface.copy(alpha = if (colors.isDark) 0.70f else 0.62f)
                        },
                        animationSpec = tween(220),
                        label = "dockContentColor"
                    )
                    val itemScale by animateFloatAsState(
                        targetValue = when {
                            isPressed -> 0.90f
                            selected -> 1.04f
                            else -> 0.96f
                        },
                        animationSpec = spring(
                            dampingRatio = 0.65f,
                            stiffness = 450f
                        ),
                        label = "dockItemScale"
                    )

                    Box(
                        modifier = Modifier
                            .width(slotWidth)
                            .height(pillHeight)
                            .clip(CircleShape)
                            .graphicsLayer {
                                scaleX = itemScale
                                scaleY = itemScale
                            }
                            .clickable(
                                interactionSource = interactionSource,
                                indication = null,
                                onClick = {
                                    if (!selected) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSelected(index)
                                    }
                                }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Box {
                                Icon(
                                    imageVector = if (selected) dest.selectedIcon else dest.icon,
                                    contentDescription = dest.label,
                                    tint = contentColor,
                                    modifier = Modifier.size(20.dp)
                                )
                                if (dest.showBadgeDot) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .align(Alignment.TopEnd)
                                            .offset(x = 3.dp, y = (-2).dp)
                                            .clip(CircleShape)
                                            .background(cs.primary)
                                    )
                                }
                            }
                            Text(
                                text = dest.label,
                                fontSize = 10.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = contentColor,
                                maxLines = 1,
                                softWrap = false,
                                lineHeight = 12.sp
                            )
                        }
                    }
                }
            }
        }
    }
}
