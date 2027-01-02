package com.handemu.connect.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme

// 底栏形态四值（对齐 HyperFlow 1.2.0）：
const val BAR_STANDARD = "standard"       // 默认：Miuix NavigationBar 贴底
const val BAR_FLOATING = "floating"       // 悬浮：FloatingBottomBar 仅模糊
const val BAR_LIQUID = "liquid"           // 液态玻璃（iOS）：折射色散全开
const val BAR_MIUIXGLASS = "miuixglass"  // 柔光玻璃：官方 GlassNavigationBar 采样页面

private fun glassAvailable(): Boolean = Build.VERSION.SDK_INT >= 33

/**
 * 底栏宿主，结构与 HyperFlow MainActivity 对齐：
 * - 内容页先录进 glassBackdrop（先铺 surface，再 drawContent，避免玻璃黑底）；
 * - 胶囊放在录制容器之外，采样不会卷入自身，递归重录会闪退；
 * - 四态在 LiquidNavBar 内部分流：standard 贴底导航栏，其余三种浮动态。
 */
@Composable
fun AppShell(
    barMode: String,
    selected: Int,
    tabs: List<Pair<String, ImageVector>>,
    onSelect: (Int) -> Unit,
    showBar: Boolean = true,
    content: @Composable () -> Unit,
) {
    val surface = MiuixTheme.colorScheme.surface
<<<<<<< HEAD
    val glassOk = glassAvailable()
    val isStandard = barMode == BAR_STANDARD
    val miuixGlass = glassOk && barMode == BAR_MIUIXGLASS
    val iosLiquid = glassOk && barMode == BAR_LIQUID
    val floatEnabled = !isStandard && glassOk
    // 悬浮/液态/柔光都吃真实 backdrop（悬浮=模糊，液态=折射，柔光=官方材质）。
    val glassEnabled = !isStandard && glassOk
    val glassBackdrop = rememberLayerBackdrop {
        drawRect(surface)
        drawContent()
    }
=======
    val glass = glassAvailable() && barMode == BAR_GLASS
    val glassBackdrop = rememberLayerBackdrop(backgroundColor = surface)
>>>>>>> 9dbfb85 (build(miuix): 升到 0.9.5-rc08（图标迁 symbol 体系）)
    Box(Modifier.fillMaxSize().background(surface)) {
        // 同一个 backdrop 既给底栏胶囊采样，也通过 LocalLiquidBackdrop 透传给页内
        // 玻璃抽屉/对话框/下拉。浮层挂在 Scaffold 的 popupHost 槽，不在录制层内，
        // 所以不会被自己录进背景。
        CompositionLocalProvider(LocalLiquidBackdrop provides glassBackdrop) {
            // 页面内容层：只录页面，胶囊在它外面；两者是同一内容 Box 的兄弟节点。
            Box(
                Modifier
                    .fillMaxSize()
                    .background(surface)
                    // 玻璃/悬浮/默认切换时不再反复摘挂 layerBackdrop：从启动起就保持录制，
                    // 避免部分机型在重新 attach 时直接闪退。
                    .then(if (glassAvailable()) Modifier.layerBackdrop(glassBackdrop) else Modifier),
            ) {
                content()
            }
            if (showBar) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    LiquidNavBar(
                        selectedTabIndex = selected,
                        onTabSelected = onSelect,
                        items = tabs.map { it.second to it.first },
                        floatEnabled = floatEnabled,
                        glassEnabled = glassEnabled,
                        backdrop = if (glassEnabled) glassBackdrop else null,
                        miuixGlass = miuixGlass,
                        iosLiquid = iosLiquid,
                    )
                }
            }
        }
    }
}
