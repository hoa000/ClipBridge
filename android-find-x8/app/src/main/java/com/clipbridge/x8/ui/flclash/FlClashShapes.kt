package com.clipbridge.x8.ui.flclash

import android.graphics.Matrix
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.CornerRounding
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.circle
import androidx.graphics.shapes.star
import androidx.graphics.shapes.toPath
import com.clipbridge.x8.ui.theme.LocalDashboardColors

private val ExpressiveBackEasing = CubicBezierEasing(0.34f, 1.35f, 0.5f, 1f)

/**
 * 归一化到 [0, 1] x [0, 1] 的曲奇多边形，对应 FlClash MaterialShapes.cookie*。
 */
fun cookiePolygon(
    numVertices: Int,
    innerRadius: Float,
    rounding: Float
): RoundedPolygon {
    return RoundedPolygon.star(
        numVerticesPerRadius = numVertices,
        radius = 0.5f,
        innerRadius = innerRadius * 0.5f,
        rounding = CornerRounding(radius = rounding * 0.5f),
        innerRounding = CornerRounding(radius = rounding * 0.5f),
        centerX = 0.5f,
        centerY = 0.5f
    )
}

object FlClashPolygons {
    val circle: RoundedPolygon by lazy {
        RoundedPolygon.circle(numVertices = 12, radius = 0.5f, centerX = 0.5f, centerY = 0.5f)
    }
    val cookie6Sided: RoundedPolygon by lazy {
        cookiePolygon(numVertices = 6, innerRadius = 0.78f, rounding = 0.24f)
    }
    val cookie9Sided: RoundedPolygon by lazy {
        cookiePolygon(numVertices = 9, innerRadius = 0.80f, rounding = 0.20f)
    }
    val cookie12Sided: RoundedPolygon by lazy {
        cookiePolygon(numVertices = 12, innerRadius = 0.82f, rounding = 0.16f)
    }
    val circleToCookie6: Morph by lazy { Morph(circle, cookie6Sided) }
    val circleToCookie9: Morph by lazy { Morph(circle, cookie9Sided) }
    val circleToCookie12: Morph by lazy { Morph(circle, cookie12Sided) }
}

private fun Morph.toScaledComposePath(
    progress: Float,
    width: Float,
    height: Float,
    androidPath: android.graphics.Path,
    matrix: Matrix
): Path {
    androidPath.reset()
    toPath(progress = progress.coerceIn(0f, 1f), path = androidPath)
    matrix.reset()
    matrix.setScale(width, height)
    androidPath.transform(matrix)
    return androidPath.asComposePath()
}

/**
 * 对应 FlClash card.dart 的 ShapeBadge，支持圆形 <-> 6 瓣曲奇平滑变形。
 */
@Composable
fun MorphShapeBadge(
    morphed: Boolean,
    color: Color,
    size: Dp,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit = {}
) {
    val progress by animateFloatAsState(
        targetValue = if (morphed) 1f else 0f,
        animationSpec = tween(durationMillis = 360, easing = ExpressiveBackEasing),
        label = "badgeMorph"
    )
    val animatedColor by animateColorAsState(
        targetValue = color,
        animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
        label = "badgeColor"
    )
    val androidPath = remember { android.graphics.Path() }
    val matrix = remember { Matrix() }

    Box(
        modifier = modifier
            .size(size)
            .drawBehind {
                val path = FlClashPolygons.circleToCookie6.toScaledComposePath(
                    progress = progress,
                    width = this.size.width,
                    height = this.size.height,
                    androidPath = androidPath,
                    matrix = matrix
                )
                drawPath(path = path, color = animatedColor)
            },
        contentAlignment = Alignment.Center,
        content = content
    )
}

/**
 * 对应 FlClash status_backdrop.dart 的 CookieBackdrop：
 * 未启动时为正圆形，启动时旋转 30°、弹性展开为 12 瓣曲奇异形并染上主色淡 Tint；
 * 运行期间每隔 1 秒顺时针步进旋转一格（30°），直观指示服务正在运行。
 */
@Composable
fun CookieBackdrop(
    running: Boolean,
    size: Dp = 230.dp,
    modifier: Modifier = Modifier
) {
    val colors = LocalDashboardColors.current
    val primary = MaterialTheme.colorScheme.primary
    val progress by animateFloatAsState(
        targetValue = if (running) 1f else 0f,
        animationSpec = tween(durationMillis = 520, easing = ExpressiveBackEasing),
        label = "cookieBackdrop"
    )
    var stepTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(running) {
        if (running) {
            stepTick = 1
            while (isActive) {
                delay(1000L)
                stepTick += 1
            }
        } else {
            stepTick = 0
        }
    }
    val stepRotation by animateFloatAsState(
        targetValue = if (running) 30f * stepTick else 0f,
        animationSpec = tween(
            durationMillis = 550,
            easing = CubicBezierEasing(0.30f, 1.16f, 0.45f, 1f)
        ),
        label = "cookieStepRotation"
    )
    val clampedProgress = progress.coerceIn(0f, 1f)
    val tintColor = remember(colors.tone, colors.card, primary, clampedProgress) {
        val activeColor = lerp(colors.card, primary, if (colors.isDark) 0.16f else 0.11f)
        lerp(colors.tone, activeColor, clampedProgress)
    }
    val androidPath = remember { android.graphics.Path() }
    val matrix = remember { Matrix() }

    Canvas(
        modifier = modifier
            .requiredSize(size)
            .graphicsLayer {
                rotationZ = stepRotation
                val s = 0.68f + 0.44f * progress
                scaleX = s
                scaleY = s
            }
    ) {
        androidPath.reset()
        FlClashPolygons.circleToCookie12.toPath(progress = clampedProgress, path = androidPath)
        val dim = minOf(this.size.width, this.size.height)
        matrix.reset()
        matrix.setScale(dim, dim)
        matrix.postTranslate((this.size.width - dim) / 2f, (this.size.height - dim) / 2f)
        androidPath.transform(matrix)
        drawPath(path = androidPath.asComposePath(), color = tintColor)
    }
}

/**
 * 对应 FlClash current_outbound_toggle.dart 的 OutboundStartToggle：
 * 停止态为圆形 + 播放图标；运行态变形为 9 瓣曲奇 + 停止图标，带按压弹性缩放。
 */
@Composable
fun OutboundStartToggle(
    running: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 84.dp
) {
    val haptic = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val morphProgress by animateFloatAsState(
        targetValue = if (running) 1f else 0f,
        animationSpec = tween(durationMillis = 450, easing = ExpressiveBackEasing),
        label = "startMorph"
    )
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) 0.91f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "startPressScale"
    )

    val fillColor = MaterialTheme.colorScheme.primary
    val topHighlight = lerp(fillColor, Color.White, 0.24f).copy(alpha = 0.84f)
    val midGlass = fillColor.copy(alpha = 0.78f)
    val bottomShade = lerp(fillColor, Color.Black, 0.12f).copy(alpha = 0.88f)
    val iconColor = MaterialTheme.colorScheme.onPrimary
    val shadowColor = fillColor.copy(alpha = 0.30f)
    val rimBrush = Brush.verticalGradient(
        colors = listOf(
            Color.White.copy(alpha = 0.58f),
            Color.White.copy(alpha = 0.14f),
            Color.Black.copy(alpha = 0.10f)
        )
    )
    val androidPath = remember { android.graphics.Path() }
    val matrix = remember { Matrix() }
    val shadowPaint = remember(shadowColor) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(
                (shadowColor.alpha * 255).toInt(),
                (shadowColor.red * 255).toInt(),
                (shadowColor.green * 255).toInt(),
                (shadowColor.blue * 255).toInt()
            )
            maskFilter = android.graphics.BlurMaskFilter(20f, android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
    }

    val desc = if (running) "停止同步" else "启动同步"

    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .semantics {
                contentDescription = desc
            }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onToggle()
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(
            modifier = Modifier
                .size(size)
                .graphicsLayer {
                    rotationZ = 40f * morphProgress
                }
        ) {
            FlClashPolygons.circleToCookie9.toScaledComposePath(
                progress = morphProgress,
                width = this.size.width,
                height = this.size.height,
                androidPath = androidPath,
                matrix = matrix
            )
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.save()
                canvas.nativeCanvas.translate(0f, 7.dp.toPx())
                canvas.nativeCanvas.drawPath(androidPath, shadowPaint)
                canvas.nativeCanvas.restore()
            }
            val composePath = androidPath.asComposePath()
            drawPath(
                path = composePath,
                brush = Brush.verticalGradient(
                    colors = listOf(topHighlight, midGlass, bottomShade)
                )
            )
            drawPath(
                path = composePath,
                brush = rimBrush,
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.4.dp.toPx())
            )
        }

        val iconScale by animateFloatAsState(
            targetValue = if (running) 0.92f else 1f,
            animationSpec = tween(durationMillis = 220),
            label = "iconScale"
        )
        Icon(
            imageVector = if (running) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
            contentDescription = null,
            tint = iconColor,
            modifier = Modifier
                .size(size * 0.40f)
                .graphicsLayer {
                    scaleX = iconScale
                    scaleY = iconScale
                }
        )
    }
}
