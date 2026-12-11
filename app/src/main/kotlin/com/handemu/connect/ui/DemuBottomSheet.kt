package com.handemu.connect.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet

/**
 * 统一底部弹窗。
 *
 * 之前是自己拼 Dialog + graphicsLayer 位移，拖拽手势只挂在那颗 36dp 的小胶囊上，
 * 内容滚到顶继续往下拉也不会关——因为没有任何东西把滚动和拖拽串起来。
 * 现在直接用 Miuix 的 [OverlayBottomSheet]：它自带拖拽手柄和 nestedScroll 协作，
 * 内容滚到边界后由它接管去关闭，这才是它设计好的用法。
 *
 * 关闭走两段：拖动/点外部先让 show 变 false 播完收起动画，动画结束再真正移除，
 * 避免条件渲染直接消失、弹窗硬生生被掐断。
 */
@Composable
fun DemuBottomSheet(
    onDismiss: () -> Unit,
    title: String? = null,
    endAction: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    var visible by remember { mutableStateOf(true) }
    OverlayBottomSheet(
        show = visible,
        title = title,
        endAction = endAction,
        allowDismiss = true,
        enableNestedScroll = true,
        onDismissRequest = { visible = false },
        onDismissFinished = onDismiss,
    ) {
        Column(Modifier.fillMaxWidth()) { content() }
    }
}
