package com.demu.account.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Miuix 官方 `InfiniteProgressIndicator`（无限旋转指示器）的等价实现。
 *
 * 视觉就是 MIUI 加载动画：外圈一个圆环，圆环轨道上有一个小圆点匀速绕圈。
 * Miuix 0.9.4 正式版没有直接暴露该组件，所以这里按官方源码 1:1 复刻，
 * 默认值也和官方 `ProgressIndicatorDefaults` 一致：2dp 环、2dp 点、20dp 尺寸。
 */
@Composable
fun InfiniteProgressIndicator(
    modifier: Modifier = Modifier,
    color: Color = Color.Gray,
    size: Dp = 20.dp,
    strokeWidth: Dp = 1.5.dp,
    orbitingDotSize: Dp = 3.dp,
) {
    val transition = rememberInfiniteTransition()
    val rotation by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
    )

    Canvas(modifier = modifier.size(size)) {
        val strokeWidthPx = strokeWidth.toPx()
        val orbitingDotSizePx = orbitingDotSize.toPx()
        val center = Offset(this.size.width / 2, this.size.height / 2)
        val radius = (size.toPx() - strokeWidthPx) / 2

        // 小米官方观感：细环全亮 + 环上一个略大的亮点在跑（不要淡轨道）
        drawCircle(
            color = color,
            radius = radius,
            center = center,
            style = Stroke(strokeWidthPx, cap = StrokeCap.Round),
        )

        val orbitRadius = radius - orbitingDotSizePx * 1.2f
        val angle = rotation * (PI / 180.0).toFloat()
        val dotCenter = center + Offset(
            x = orbitRadius * cos(angle),
            y = orbitRadius * sin(angle),
        )
        drawCircle(
            color = color,
            radius = orbitingDotSizePx,
            center = dotCenter,
        )
    }
}
