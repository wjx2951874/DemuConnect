package com.handemu.connect.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.glass.GlassBottomSheet

/**
 * 统一底部抽屉：直接复用官方 GlassBottomSheet 玻璃材质，背景采样取自
 * AppShell 通过 LocalLiquidBackdrop 提供的页面录制层；采样不可用时退化为
 * 不透明填充。外部调用签名保持不变（onDismiss / title / endAction / content）。
 *
 * 注意：组件仍由外层 `if (state) { ... }` 控制组合，关闭时 onDismiss 把状态置空。
 */
@Composable
fun DemuBottomSheet(
    onDismiss: () -> Unit,
    title: String? = null,
    endAction: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    GlassBottomSheet(
        show = true,
        onDismissRequest = onDismiss,
        backdrop = LocalLiquidBackdrop.current,
        title = title,
        endAction = endAction,
    ) { innerPadding ->
        Column(
            Modifier
                .padding(innerPadding)
                .padding(horizontal = 20.dp, vertical = 12.dp)
                .imePadding(),
        ) {
            content()
        }
    }
}
