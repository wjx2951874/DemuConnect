package com.handemu.connect.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme

const val BAR_GLASS = 0
const val BAR_FLOATING = 1
const val BAR_DEFAULT = 2

/**
 * 页面内容录制层。HyperFlow 结构：只有页面内容挂 layerBackdrop，
 * Scaffold 的 topBar/popupHost 不进入录制，避免弹窗/下拉被卷进玻璃采样。
 */
val LocalGlassBackdrop = compositionLocalOf<LayerBackdrop?> { null }

private fun glassAvailable(): Boolean = Build.VERSION.SDK_INT >= 33

/**
 * 底栏宿主，结构与 HyperFlow MainActivity 逐行对齐：
 * - 内容页先录进 glassBackdrop（先铺 surface，再 drawContent，避免玻璃黑底）；
 * - 胶囊放在录制容器之外，采样不会卷入自身，递归重录会闪退；
 * - 三态：默认 = Miuix NavigationBar；悬浮 = FloatingBottomBar(mode=None)；
 *   柔光玻璃 = FloatingBottomBar(mode=LiquidGlass)，不再自绘 backdrop 胶囊。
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
    val glass = glassAvailable() && barMode == BAR_GLASS
    val glassBackdrop = rememberLayerBackdrop {
        drawRect(surface)
        drawContent()
    }
    Box(Modifier.fillMaxSize().background(surface)) {
        CompositionLocalProvider(LocalGlassBackdrop provides if (glass) glassBackdrop else null) {
            Box(Modifier.fillMaxSize().background(surface)) {
                content()
            }
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            LiquidNavBar(
                selectedTabIndex = selected,
                onTabSelected = onSelect,
                items = tabs.map { it.second to it.first },
                floatEnabled = barMode != BAR_DEFAULT,
                glassEnabled = glass,
                backdrop = if (glass) glassBackdrop else null,
            )
        }
    }
}
