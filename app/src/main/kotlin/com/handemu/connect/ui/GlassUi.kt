package com.handemu.connect.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.FloatingNavigationBar
import top.yukonga.miuix.kmp.basic.FloatingNavigationBarItem
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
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
 * - 其他情况 → 悬浮 / 默认，均使用 Miuix 原生 NavigationBar
 *
 * blur 相关类只出现在 BlurShell 中，低版本不会进入该分支。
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
    val shape = RoundedCornerShape(28.dp)
    val container = MiuixTheme.colorScheme.surfaceContainer

    // 与 HyperFlow 的液态胶囊一致：胶囊本身 64dp，图标和文字直接画在胶囊里。
    // 不再把 Miuix FloatingNavigationBar 塞进固定高度，因为它内部还会加
    // “16dp + 导航栏 inset” 的下边距，固定 64dp 会把图标整行裁掉（空胶囊）。
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 36.dp)
            .padding(bottom = navBottom + 12.dp)
            .height(64.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .matchParentSize()
                .drawBackdrop(
                    backdrop = backdrop,
                    shape = { shape },
                    effects = {
                        blur(24.dp.toPx(), 24.dp.toPx())
                    },
                    onDrawSurface = {
                        drawRect(container.copy(alpha = 0.72f))
                        drawLine(
                            color = Color.White.copy(alpha = 0.16f),
                            start = androidx.compose.ui.geometry.Offset(0f, 0f),
                            end = androidx.compose.ui.geometry.Offset(size.width, 0f),
                            strokeWidth = 1.dp.toPx(),
                        )
                    },
                )
        )
        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 6.dp),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEachIndexed { index, (label, icon) ->
                FloatingTabItem(
                    selected = selected == index,
                    icon = icon,
                    label = label,
                    onClick = { onSelect(index) },
                )
            }
        }
    }
}

@Composable
private fun RowScope.FloatingTabItem(
    selected: Boolean,
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    val tint = if (selected) {
        MiuixTheme.colorScheme.primary
    } else {
        MiuixTheme.colorScheme.onSurface.copy(alpha = 0.58f)
    }
    Column(
        modifier = Modifier
            .weight(1f)
            .selectable(
                selected = selected,
                onClick = onClick,
                role = Role.Tab,
            )
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, label, tint = tint, modifier = Modifier.size(24.dp))
        androidx.compose.foundation.layout.Spacer(Modifier.height(3.dp))
        Text(
            text = label,
            color = tint,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
        if (barMode == BAR_FLOATING) {
            FloatingBar(selected, tabs, onSelect, Modifier.align(Alignment.BottomCenter))
        } else {
            DefaultBar(selected, tabs, onSelect, Modifier.align(Alignment.BottomCenter))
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
    NavigationBar(
        modifier = modifier.fillMaxWidth(),
        color = MiuixTheme.colorScheme.surface,
        showDivider = true,
        defaultWindowInsetsPadding = true,
    ) {
        tabs.forEachIndexed { index, (label, icon) ->
            NavigationBarItem(
                selected = selected == index,
                onClick = { onSelect(index) },
                icon = icon,
                label = label,
                badge = null,
            )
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
    FloatingNavigationBar(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = navBottom + 12.dp),
        color = MiuixTheme.colorScheme.surfaceContainer,
        cornerRadius = 28.dp,
        horizontalAlignment = Alignment.CenterHorizontally,
        horizontalOutSidePadding = 24.dp,
        shadowElevation = 12.dp,
        showDivider = false,
        defaultWindowInsetsPadding = false,
    ) {
        tabs.forEachIndexed { index, (label, icon) ->
            FloatingNavigationBarItem(
                selected = selected == index,
                onClick = { onSelect(index) },
                icon = icon,
                label = label,
                badge = null,
            )
        }
    }
}
