package com.handemu.connect.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.blur
import top.yukonga.miuix.kmp.blur.drawBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme

const val BAR_GLASS = 0
const val BAR_FLOATING = 1
const val BAR_DEFAULT = 2

private fun glassAvailable(): Boolean = Build.VERSION.SDK_INT >= 33

/**
 * 底部导航宿主：
 * - Android 13+ 且选择“柔光玻璃” → 真实背景模糊（miuix-blur）
 * - 其他情况 → 悬浮胶囊 / 默认导航，不加载 blur 类
 *
 * blur 相关的类单独放在 BlurShell 中，低版本只执行 LegacyShell 分支，
 * 避免 Android 8/9 在启动时解析 RuntimeShader 相关类。
 */
@Composable
fun AppShell(
    barMode: Int,
    selected: Int,
    tabs: List<Pair<String, ImageVector>>,
    onSelect: (Int) -> Unit,
    content: @Composable () -> Unit,
) {
    val surface = MiuixTheme.colorScheme.surface
    Box(Modifier.fillMaxSize().background(surface)) {
        if (glassAvailable() && barMode == BAR_GLASS) {
            BlurShell(selected, tabs, onSelect, content)
        } else {
            LegacyShell(barMode, selected, tabs, onSelect, content)
        }
    }
}

@Composable
private fun BlurShell(
    selected: Int,
    tabs: List<Pair<String, ImageVector>>,
    onSelect: (Int) -> Unit,
    content: @Composable () -> Unit,
) {
    val surface = MiuixTheme.colorScheme.surface
    val backdrop = rememberLayerBackdrop {
        drawRect(surface)
        drawContent()
    }
    Box(Modifier.fillMaxSize()) {
        // 页面内容录进 backdrop，底栏在录制子树之外采样，避免自采递归/黑底。
        Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) {
            content()
        }
        BlurBar(
            selected = selected,
            tabs = tabs,
            onSelect = onSelect,
            backdrop = backdrop,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun BlurBar(
    selected: Int,
    tabs: List<Pair<String, ImageVector>>,
    onSelect: (Int) -> Unit,
    backdrop: Backdrop,
    modifier: Modifier = Modifier,
) {
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val container = MiuixTheme.colorScheme.surfaceContainer

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(64.dp + navBottom)
            .drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    blur(24.dp.toPx(), 24.dp.toPx())
                },
                onDrawSurface = {
                    drawRect(container.copy(alpha = 0.78f))
                    drawLine(
                        color = Color.White.copy(alpha = 0.14f),
                        start = androidx.compose.ui.geometry.Offset(0f, 0f),
                        end = androidx.compose.ui.geometry.Offset(size.width, 0f),
                        strokeWidth = 1.dp.toPx(),
                    )
                },
            )
            .padding(bottom = navBottom),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BottomBarItems(selected, tabs, onSelect)
    }
}

@Composable
private fun LegacyShell(
    barMode: Int,
    selected: Int,
    tabs: List<Pair<String, ImageVector>>,
    onSelect: (Int) -> Unit,
    content: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        content()
        when (barMode) {
            BAR_FLOATING -> FloatingBar(selected, tabs, onSelect, Modifier.align(Alignment.BottomCenter))
            else -> DefaultBar(selected, tabs, onSelect, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun DefaultBar(
    selected: Int,
    tabs: List<Pair<String, ImageVector>>,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val surface = MiuixTheme.colorScheme.surface
    Column(
        modifier
            .fillMaxWidth()
            .background(surface)
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(MiuixTheme.colorScheme.dividerLine)
        )
        Row(
            Modifier
                .fillMaxWidth()
                .height(64.dp + navBottom)
                .padding(bottom = navBottom),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BottomBarItems(selected, tabs, onSelect)
        }
    }
}

@Composable
private fun FloatingBar(
    selected: Int,
    tabs: List<Pair<String, ImageVector>>,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val container = MiuixTheme.colorScheme.surfaceContainer
    val shape = RoundedCornerShape(30.dp)
    Box(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .padding(bottom = navBottom + 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .width(300.dp)
                .height(60.dp)
                .shadow(12.dp, shape)
                .background(
                    Brush.verticalGradient(
                        listOf(container.copy(alpha = 0.98f), container.copy(alpha = 0.92f))
                    ),
                    shape,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BottomBarItems(selected, tabs, onSelect)
        }
    }
}

@Composable
private fun RowScope.BottomBarItems(
    selected: Int,
    tabs: List<Pair<String, ImageVector>>,
    onSelect: (Int) -> Unit,
) {
    val primary = MiuixTheme.colorScheme.primary
    val onSurface = MiuixTheme.colorScheme.onSurface

    tabs.forEachIndexed { index, (label, icon) ->
        val active = selected == index
        Column(
            modifier = Modifier
                .weight(1f)
                .clickable { onSelect(index) }
                .padding(vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier.size(width = 56.dp, height = 30.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (active) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(30.dp)
                            .background(primary.copy(alpha = 0.12f), RoundedCornerShape(15.dp))
                    )
                }
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = if (active) primary else onSurface.copy(alpha = 0.55f),
                    modifier = Modifier.size(23.dp),
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = label,
                fontSize = 11.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                color = if (active) primary else onSurface.copy(alpha = 0.55f),
            )
        }
    }
}
