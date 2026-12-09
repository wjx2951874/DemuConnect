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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.handemu.connect.screen.ScreenUiState
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 远程屏幕页：Surface 负责硬解，原生触摸事件转成 scrcpy 控制消息。 */
@Composable
fun ScreenControlScreen(
    state: ScreenUiState,
    onSurface: (android.view.Surface?) -> Unit,
    onTouch: (Int, Float, Float, Long) -> Unit,
    onKey: (Int) -> Unit,
    onMute: (Boolean) -> Unit,
    onRetry: () -> Unit,
    onStop: () -> Unit,
) {
    val currentState by rememberUpdatedState(state)
    DisposableEffect(Unit) { onDispose { onSurface(null) } }
    Column(Modifier.fillMaxSize().padding(horizontal = 10.dp)) {
        BoxWithConstraints(
            Modifier.fillMaxWidth().weight(1f).background(Color.Black, androidx.compose.foundation.shape.RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center,
        ) {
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
                                output?.release()
                                output = Surface(texture).also(onSurface)
                            }
                            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                                if (output == null) output = Surface(texture).also(onSurface)
                            }
                            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                                // Home/切后台不等于结束控制。保留 SurfaceTexture 与解码 Surface，
                                // 由系统停止实际显示，网络、音频和注入通道继续运行。
                                return false
                            }
                            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                        }
                        fun sendMapped(event: android.view.MotionEvent, action: Int, index: Int) {
                            val state = currentState
                            onTouch(
                                action,
                                event.getX(index) * state.width / width.coerceAtLeast(1),
                                event.getY(index) * state.height / height.coerceAtLeast(1),
                                event.getPointerId(index).toLong(),
                            )
                        }
                        setOnTouchListener { _, event ->
                            val action = when (event.actionMasked) {
                                android.view.MotionEvent.ACTION_DOWN,
                                android.view.MotionEvent.ACTION_POINTER_DOWN -> 0
                                android.view.MotionEvent.ACTION_UP,
                                android.view.MotionEvent.ACTION_POINTER_UP -> 1
                                android.view.MotionEvent.ACTION_MOVE -> 2
                                else -> -1
                            }
                            if (action == 2) {
                                for (index in 0 until event.pointerCount) sendMapped(event, 2, index)
                            } else if (action >= 0) {
                                sendMapped(event, action, event.actionIndex.coerceIn(0, event.pointerCount - 1))
                            } else if (event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                                for (index in 0 until event.pointerCount) sendMapped(event, 1, index)
                            }
                            true
                        }
                    }
                },
                update = { view ->
                    runCatching { view.surfaceTexture?.setDefaultBufferSize(state.width, state.height) }
                },
                modifier = Modifier.size(fitWidth.dp, fitHeight.dp),
            )
            if (!state.connected || state.error.isNotBlank()) {
                Column(
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.84f)).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        state.error.ifBlank { state.message.ifBlank { "正在连接…" } },
                        color = Color.White,
                        fontSize = 15.sp,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(14.dp))
                    if (state.error.isNotBlank()) {
                        TextButton(text = "重新连接", onClick = onRetry)
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (state.connected) "● 实时连接" else "正在连接",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (state.connected) Color(0xFF34C759) else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "${state.width} × ${state.height} · ${if (state.audioEnabled) "声音开启" else "已静音"}",
                        fontSize = 11.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceAround) {
                    IconButton(onClick = { onKey(4) }) {
                        Icon(Icons.Filled.KeyboardArrowLeft, contentDescription = "返回", modifier = Modifier.size(25.dp))
                    }
                    IconButton(onClick = { onKey(3) }) {
                        Icon(Icons.Filled.Home, contentDescription = "主页", modifier = Modifier.size(22.dp))
                    }
                    IconButton(onClick = { onKey(187) }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "最近任务", modifier = Modifier.size(22.dp))
                    }
                    IconButton(onClick = { onMute(state.audioEnabled) }) {
                        Icon(
                            if (state.audioEnabled) Icons.Filled.VolumeUp else Icons.Filled.VolumeOff,
                            contentDescription = "声音",
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                Button(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text("结束屏幕控制") }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}
