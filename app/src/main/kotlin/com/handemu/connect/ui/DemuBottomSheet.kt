package com.handemu.connect.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.roundToInt

/**
 * 统一底部弹窗。
 *
 * 上一版错在把「滚动」和「拖拽」当成两件事：内容区自己在滚，面板位移靠一颗
 * 36dp 小胶囊上的手势，中间没有任何桥，所以内容滚到顶继续下拉永远关不掉。
 *
 * 这里挂一个 [NestedScrollConnection]：内容区滚到顶之后多出来的下拉量
 * （onPostScroll 的 available.y > 0）由面板接住做整体位移，松手时过阈值就关、
 * 否则弹回。系统底部弹窗用的就是这套机制。
 *
 * 高度固定占屏 92%，内容区才拿得到确定高度去滚动，不靠自适应，避免内容多被裁。
 */
@Composable
fun DemuBottomSheet(
    onDismiss: () -> Unit,
    title: String? = null,
    endAction: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val drag = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val currentDismiss by rememberUpdatedState(onDismiss)

    fun settle() {
        scope.launch {
            if (drag.value > DISMISS_THRESHOLD) currentDismiss() else drag.animateTo(0f, spring())
        }
    }

    val connection = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                // 只接管「继续往下拉」的剩余量，往上推和内容还没滚到顶的部分都不碰。
                if (available.y > 0f) {
                    scope.launch { drag.snapTo(drag.value + available.y) }
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPostFling(consumedVelocity: Velocity, available: Velocity): Velocity {
                if (drag.value > DISMISS_THRESHOLD) currentDismiss() else drag.animateTo(0f, spring())
                return Velocity.Zero
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .imePadding()
                .background(Color.Black.copy(alpha = 0.42f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.92f)
                    .offset { IntOffset(0, drag.value.roundToInt()) }
                    .nestedScroll(connection)
                    .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                    .background(DialogDefaults.backgroundColor())
                    // 吞掉面板内部的点击，否则会透到遮罩上把弹窗关掉。
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {}
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                // 拖拽手柄本身就是一条可拖区域：不滚内容，也能直接往下甩。
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp)
                        .pointerInput(Unit) {
                            detectVerticalDragGestures(
                                onDragStart = { scope.launch { drag.stop() } },
                                onDragEnd = { settle() },
                                onDragCancel = { scope.launch { drag.animateTo(0f, spring()) } },
                                onVerticalDrag = { change, dy ->
                                    change.consume()
                                    scope.launch {
                                        drag.snapTo((drag.value + dy).coerceAtLeast(0f))
                                    }
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(width = 36.dp, height = 4.dp)
                            .background(
                                MiuixTheme.colorScheme.onSurface.copy(alpha = 0.2f),
                                CircleShape,
                            ),
                    )
                }

                if (title != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.weight(1f))
                        endAction?.invoke()
                    }
                    Spacer(Modifier.height(10.dp))
                }

                content()
            }
        }
    }
}

private const val DISMISS_THRESHOLD = 160f
