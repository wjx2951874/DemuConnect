package com.handemu.connect.ui

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.handemu.connect.pairing.LinkMode
import com.handemu.connect.screen.ScreenUiState
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.overlay.OverlayListPopup

/** 近全屏远程画面。显示与触摸共用同一区域，操作收入 Miuix 原生弹出菜单。 */
@Composable
fun ScreenControlScreen(
    state: ScreenUiState,
    onSurface: (Surface?) -> Unit,
    onTouch: (Int, Float, Float, Long) -> Unit,
    onKey: (Int) -> Unit,
    onMute: (Boolean) -> Unit,
    onRetry: () -> Unit,
    onStop: () -> Unit,
    onUnlock: (String) -> Unit,
    onWake: () -> Unit,
    onSwipeTest: () -> Unit,
    onBack: () -> Unit,
    linkMode: LinkMode? = null,
) {
    val currentState by rememberUpdatedState(state)
    var showMenu by remember { mutableStateOf(false) }
    var showStatus by remember { mutableStateOf(false) }
    var showUnlock by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf("") }
    var debugTouch by remember { mutableStateOf(false) }
    var debugText by remember { mutableStateOf("等待触摸") }
    LaunchedEffect(state.message) {
        showStatus = state.message.isNotBlank()
        if (showStatus) {
            kotlinx.coroutines.delay(2200)
            showStatus = false
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).navigationBarsPadding()) {
        val availableWidth = maxWidth.value
        val availableHeight = maxHeight.value
        val ratio = state.width.toFloat() / state.height.toFloat().coerceAtLeast(1f)
        val fitWidth = minOf(availableWidth, availableHeight * ratio)
        val fitHeight = fitWidth / ratio

        AndroidView(
            factory = { context ->
                TextureView(context).apply {
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        private var output: Surface? = null
                        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                            output = Surface(texture).also(onSurface)
                        }
                        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                            if (output == null) output = Surface(texture).also(onSurface)
                        }
                        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean = false
                        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                    }
                    fun sendMapped(event: android.view.MotionEvent, action: Int, index: Int) {
                        val latest = currentState
                        val mx = event.getX(index) * latest.width / width.coerceAtLeast(1)
                        val my = event.getY(index) * latest.height / height.coerceAtLeast(1)
                        if (debugTouch) {
                            debugText = "手势动作$action 原始(${event.getX(index).toInt()},${event.getY(index).toInt()})" +
                                " 换算(${mx.toInt()},${my.toInt()}) 控件(${width}x$height)" +
                                " 画面(${latest.width}x${latest.height}) 指针${event.pointerCount}"
                        }
                        onTouch(
                            action,
                            mx,
                            my,
                            event.getPointerId(index).toLong(),
                        )
                    }
                    var lastUpAt = 0L
                    var lastUpX = 0f
                    var lastUpY = 0f
                    setOnTouchListener { _, event ->
                        // 对端没允许控制时，手势一个都不发：发了也只会被对方关掉通道。
                        if (!currentState.canControl) return@setOnTouchListener true
                        // 连续两下轻点（350ms 内、位置相距不到一指宽）当作「点亮锁屏」，
                        // 不用去菜单里找按钮——息屏后第一件事总是要先看见画面。
                        if (event.actionMasked == android.view.MotionEvent.ACTION_UP && event.pointerCount == 1) {
                            val now = System.currentTimeMillis()
                            val dx = event.x - lastUpX
                            val dy = event.y - lastUpY
                            if (now - lastUpAt < 350 && dx * dx + dy * dy < 90f * 90f) {
                                lastUpAt = 0L
                                onWake()
                            } else {
                                lastUpAt = now
                                lastUpX = event.x
                                lastUpY = event.y
                            }
                        }
                        when (event.actionMasked) {
                            android.view.MotionEvent.ACTION_MOVE -> {
                                for (index in 0 until event.pointerCount) sendMapped(event, 2, index)
                            }
                            android.view.MotionEvent.ACTION_DOWN,
                            android.view.MotionEvent.ACTION_POINTER_DOWN,
                            android.view.MotionEvent.ACTION_UP,
                            android.view.MotionEvent.ACTION_POINTER_UP -> {
                                val action = if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN ||
                                    event.actionMasked == android.view.MotionEvent.ACTION_POINTER_DOWN
                                ) 0 else 1
                                sendMapped(event, action, event.actionIndex)
                            }
                            android.view.MotionEvent.ACTION_CANCEL -> {
                                for (index in 0 until event.pointerCount) sendMapped(event, 1, index)
                            }
                        }
                        true
                    }
                }
            },
            update = { view ->
                runCatching { view.surfaceTexture?.setDefaultBufferSize(state.width, state.height) }
            },
            modifier = Modifier.align(Alignment.Center).size(fitWidth.dp, fitHeight.dp),
        )

        if (state.connected && linkMode != null) {
            val tint = if (linkMode == LinkMode.Relay || linkMode == LinkMode.Turn) Color(0xFFFF9F0A) else Color(0xFF34C759)
            Text(
                linkMode.label,
                modifier = Modifier.align(Alignment.TopStart).padding(start = 12.dp, top = 64.dp)
                    .background(tint.copy(alpha = 0.18f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                color = tint,
                fontSize = 10.sp,
            )
        }

        if (state.connected && !state.canControl) {
            Text(
                "仅观看 · 对方未允许控制",
                modifier = Modifier.align(Alignment.TopEnd).padding(end = 12.dp, top = 64.dp)
                    .background(Color(0xFFFF9F0A).copy(alpha = 0.18f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 7.dp, vertical = 3.dp),
                color = Color(0xFFFF9F0A),
                fontSize = 10.sp,
            )
        }

        if (debugTouch) {
            Text(
                debugText,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 64.dp)
                    .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                color = Color.White,
                fontSize = 10.sp,
            )
        }

        if (!state.connected || state.error.isNotBlank()) {
            Column(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.86f)).padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    state.error.ifBlank { state.message.ifBlank { "正在连接…" } },
                    color = Color.White,
                    fontSize = 15.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                TextButton(text = "重新连接", onClick = onRetry)
            }
        } else if (showStatus && state.message.isNotBlank()) {
            Text(
                state.message,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
                    .background(Color.Black.copy(alpha = 0.56f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                color = Color.White.copy(alpha = 0.86f),
                fontSize = 11.sp,
            )
        }

        if (showUnlock) {
            // 锁屏密码页由系统判定为安全窗口，画面一定全黑，所以这里只能盲输。
            Column(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.9f)).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    "锁屏密码页受系统保护，画面无法显示，只能直接输入",
                    color = Color.White.copy(alpha = 0.72f),
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    if (pin.isEmpty()) "未输入" else "•".repeat(pin.length),
                    color = Color.White,
                    fontSize = 22.sp,
                )
                Spacer(Modifier.height(16.dp))
                listOf(
                    listOf("1", "2", "3"),
                    listOf("4", "5", "6"),
                    listOf("7", "8", "9"),
                    listOf("清空", "0", "解锁"),
                ).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { key ->
                            TextButton(
                                text = key,
                                onClick = {
                                    when (key) {
                                        "清空" -> pin = ""
                                        "解锁" -> {
                                            if (pin.length >= 4) {
                                                onUnlock(pin)
                                                showUnlock = false
                                                pin = ""
                                            }
                                        }
                                        else -> if (pin.length < 16) pin += key
                                    }
                                },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                TextButton(text = "关闭", onClick = { showUnlock = false; pin = "" })
            }
        }

        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(40.dp).background(Color.Black.copy(alpha = 0.36f), CircleShape)) {
                IconButton(onClick = onBack, modifier = Modifier.align(Alignment.Center)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回设备", tint = Color.White)
                }
            }
            Box {
                Box(Modifier.size(40.dp).background(Color.Black.copy(alpha = 0.36f), CircleShape)) {
                    IconButton(onClick = { showMenu = true }, modifier = Modifier.align(Alignment.Center)) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "更多操作", tint = Color.White)
                    }
                }
                OverlayListPopup(
                    show = showMenu,
                    alignment = PopupPositionProvider.Align.End,
                    onDismissRequest = { showMenu = false },
                    minWidth = 196.dp,
                ) {
                    ListPopupColumn {
                        BasicComponent(title = "远程返回", onClick = { showMenu = false; onKey(4) })
                        BasicComponent(title = "远程主页", onClick = { showMenu = false; onKey(3) })
                        BasicComponent(title = "最近任务", onClick = { showMenu = false; onKey(187) })
                        BasicComponent(
                            title = "远程解锁",
                            onClick = { showMenu = false; pin = ""; showUnlock = true },
                        )
                        BasicComponent(
                            title = if (state.audioEnabled) "静音" else "开启声音",
                            onClick = { showMenu = false; onMute(state.audioEnabled) },
                        )
                        BasicComponent(title = "重新连接", onClick = { showMenu = false; onRetry() })
                        BasicComponent(
                            title = if (debugTouch) "隐藏触摸坐标" else "显示触摸坐标",
                            onClick = { showMenu = false; debugTouch = !debugTouch },
                        )
                        BasicComponent(title = "方向自检", onClick = { showMenu = false; onSwipeTest() })
                        BasicComponent(title = "结束屏幕控制", onClick = { showMenu = false; onStop() })
                    }
                }
            }
        }
    }
}
