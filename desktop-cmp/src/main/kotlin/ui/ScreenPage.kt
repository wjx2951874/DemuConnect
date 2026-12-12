package ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 把界面坐标翻译成手机像素坐标：只认实际绘制出来的那块矩形，黑边区域不算。 */
private class FrameGeometry(
    val boxWidth: Float,
    val boxHeight: Float,
    val frameAspect: Float,
) {
    val drawWidth: Float
    val drawHeight: Float
    val offsetX: Float
    val offsetY: Float

    init {
        val aspect = if (frameAspect > 0f) frameAspect else 9f / 16f
        if (boxWidth / boxHeight > aspect) {
            drawHeight = boxHeight
            drawWidth = boxHeight * aspect
        } else {
            drawWidth = boxWidth
            drawHeight = boxWidth / aspect
        }
        offsetX = (boxWidth - drawWidth) / 2f
        offsetY = (boxHeight - drawHeight) / 2f
    }

    /** 返回 null 表示落在黑边上，不该注入。 */
    fun toDevice(px: Float, py: Float, deviceWidth: Int, deviceHeight: Int): Pair<Float, Float>? {
        if (deviceWidth <= 0 || deviceHeight <= 0) return null
        val localX = px - offsetX
        val localY = py - offsetY
        if (localX < 0 || localY < 0 || localX > drawWidth || localY > drawHeight) return null
        return (localX / drawWidth * deviceWidth) to (localY / drawHeight * deviceHeight)
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun ScreenPage(state: AppUiState) {
    val session = state.screen
    if (session == null) {
        Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(18.dp)) {
            Column {
                Text("还没有在控制任何设备", style = MiuixTheme.textStyles.title4)
                Spacer(Modifier.height(6.dp))
                Text(
                    "在设备页点一台手机上的「控制」，画面会显示在这里。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 状态条：连上了、失败原因、帧率异常都在这里说话。
        val statusText = when {
            state.screenError.isNotBlank() -> state.screenError
            state.screenMessage.isNotBlank() -> state.screenMessage
            else -> "正在连接 ${state.screenPeerName}…"
        }
        Text(
            statusText,
            style = MiuixTheme.textStyles.footnote1,
            color = if (state.screenError.isNotBlank()) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xFF101014)),
            contentAlignment = Alignment.Center,
        ) {
            val frame = state.screenFrame
            if (frame == null) {
                Text(
                    "等待画面…",
                    style = MiuixTheme.textStyles.footnote1,
                    color = Color(0xFF8A8A92),
                )
            } else {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val boxW = constraints.maxWidth.toFloat()
                    val boxH = constraints.maxHeight.toFloat()
                    val geometry = FrameGeometry(boxW, boxH, state.screenAspect)
                    val deviceWidth = session.width
                    val deviceHeight = session.height

                    Image(
                        bitmap = frame,
                        contentDescription = "${state.screenPeerName} 的屏幕",
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(session, deviceWidth, deviceHeight, geometry) {
                                detectTapGestures { offset ->
                                    val point = geometry.toDevice(offset.x, offset.y, deviceWidth, deviceHeight)
                                        ?: return@detectTapGestures
                                    session.touch(0, point.first, point.second)
                                    session.touch(1, point.first, point.second)
                                }
                            }
                            .pointerInput(session, deviceWidth, deviceHeight, geometry) {
                                var last = -1f to -1f
                                detectDragGestures(
                                    onDragStart = { offset ->
                                        val point = geometry.toDevice(offset.x, offset.y, deviceWidth, deviceHeight)
                                        if (point != null) {
                                            last = point
                                            session.touch(0, point.first, point.second)
                                        }
                                    },
                                    onDrag = { change, _ ->
                                        val point = geometry.toDevice(
                                            change.position.x,
                                            change.position.y,
                                            deviceWidth,
                                            deviceHeight,
                                        ) ?: return@detectDragGestures
                                        change.consume()
                                        // 距离太近的移动点直接丢掉，省掉大量无意义注入。
                                        if (kotlin.math.abs(point.first - last.first) < 1f &&
                                            kotlin.math.abs(point.second - last.second) < 1f
                                        ) {
                                            return@detectDragGestures
                                        }
                                        last = point
                                        session.touch(2, point.first, point.second)
                                    },
                                    onDragEnd = {
                                        val point = last
                                        if (point.first >= 0) session.touch(1, point.first, point.second)
                                    },
                                    onDragCancel = {
                                        val point = last
                                        if (point.first >= 0) session.touch(1, point.first, point.second)
                                    },
                                )
                            }
                            .onPointerEvent(PointerEventType.Scroll) { event ->
                                val delta = event.changes.firstOrNull()?.scrollDelta ?: return@onPointerEvent
                                val position = event.changes.first().position
                                val point = geometry.toDevice(position.x, position.y, deviceWidth, deviceHeight)
                                    ?: return@onPointerEvent
                                session.scroll(point.first, point.second, -delta.x, -delta.y)
                            },
                        contentScale = ContentScale.Fit,
                    )
                }
            }
        }

        // 底部工具条：导航键 + 断开。
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(text = "返回键", onClick = { session.key(4) })
            TextButton(text = "主页", onClick = { session.key(3) })
            TextButton(text = "最近任务", onClick = { session.key(187) })
            TextButton(
                text = if (session.displayOn) "息屏" else "亮屏",
                onClick = {
                    // 息屏：画面继续传，手机自己的屏关掉，省电且防误触
                    session.setDisplayPower(!session.displayOn)
                },
            )
            TextButton(
                text = if (session.audio?.muted == false) "静音" else "开声音",
                onClick = {
                    val player = session.audio
                    if (player == null) {
                        // 还没有音频流（对方没给录音权限），点了也没用，直接提示
                        session.wakeScreen()
                    } else {
                        player.muted = !player.muted
                    }
                },
            )
            Spacer(Modifier.weight(1f))
            Text(
                if (state.screenCanControl) "可远程控制" else "只能看，不能控",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(Modifier.width(6.dp))
            TextButton(text = "断开", onClick = {
                state.closeScreen()
                state.page = 0
            })
        }

        // 第二行：系统控制。这些全走控制总线发消息，不额外开流。
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(text = "音量 −", onClick = { state.engine.volumeStep(session.peerId, false) })
            TextButton(text = "音量 +", onClick = { state.engine.volumeStep(session.peerId, true) })
            TextButton(text = "亮 −", onClick = { state.engine.brightnessStep(session.peerId, -20) })
            TextButton(text = "亮 +", onClick = { state.engine.brightnessStep(session.peerId, 20) })
            TextButton(text = "截图", onClick = { state.engine.screenshot(session.peerId) })
            TextButton(text = "锁屏", onClick = { state.engine.lockScreen(session.peerId) })
            Spacer(Modifier.weight(1f))
            val sys = state.engine.sysStateOf(session.peerId)
            val hint = state.engine.sysMessage.ifBlank {
                when {
                    sys?.denied == true -> "对方没授权"
                    sys?.volume != null && sys?.volumeMax != null -> "音量 ${sys.volume}/${sys.volumeMax}"
                    sys?.brightness != null -> "亮度 ${sys.brightness}/255"
                    else -> ""
                }
            }
            if (hint.isNotBlank()) {
                Text(
                    hint,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }

    // 会话被对方停掉时自动退回设备页，别让用户对着黑屏发呆。
    LaunchedEffect(session.running) {
        if (!session.running && state.screen !== null) {
            state.page = 0
        }
    }
}