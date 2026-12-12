package com.demu.account.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator as MiuixInfiniteProgressIndicator

/**
 * 无限加载指示器：直接使用 Miuix 官方通用样式（圆环 + 绕轨旋转点），
 * 与系统设置 / 云备份等界面的加载圈一致。
 *
 * 环宽、轨道点大小取官方默认；仅对外暴露常用的尺寸与颜色。
 */
@Composable
fun InfiniteProgressIndicator(
    modifier: Modifier = Modifier,
    color: Color = Color.Gray,
    size: Dp = 20.dp,
) {
    MiuixInfiniteProgressIndicator(
        modifier = modifier,
        color = color,
        size = size,
    )
}
