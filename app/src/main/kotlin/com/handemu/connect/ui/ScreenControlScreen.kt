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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.handemu.connect.pairing.LinkMode
import com.handemu.connect.screen.ScreenUiState
import top.yukonga.miuix.kmp.basic.Text
import androidx.compose.ui.platform.LocalContext
import top.yukonga.miuix.kmp.basic.TextButton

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
    // 远控页要占满整块屏幕：本机状态栏和导航条一露出来就是一圈黑边，
    // 而且会吃掉顶部 40dp 左右的画面。进页面隐藏，退出还原。
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(Unit) {
        val window = (view.context as? android.app.Activity)?.window
        val controller = window?.let {
            androidx.core.view.WindowCompat.getInsetsController(it, view)
        }
        controller?.systemBarsBehavior =
            androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller?.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
    }
    var showMenu by remember { mutableStateOf(false) }
    var showStatus by remember { mutableStateOf(false) }
    var showUnlock by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf("") }
    var debugTouch by remember { mutableStateOf(false) }
    // 圆点拖到哪儿，单位是像素偏移，不做持久化：每次进来从左上角开始更可预期。
    var dotOffset by remember { mutableStateOf(IntOffset.Zero) }
    var debugText by remember { mutableStateOf("等待触摸") }
    LaunchedEffect(state.message) {
        showStatus = state.message.isNotBlank()
        if (showStatus) {
            kotlinx.coroutines.delay(2200)
            showStatus = false
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).clipToBounds()) {
        val availableWidth = maxWidth.value
        val availableHeight = maxHeight.value
        // 不写死任何比例：按对端上报的画面比例，和控制端可用区域比。
        // 两者接近（手机对手机）就铺满，宁可裁掉一点边也不留黑；
        // 差得多（平板看手机这种）就退回完整显示，否则会裁掉一大块操作区。
        val remoteRatio = (state.width.toFloat() / state.height.toFloat().coerceAtLeast(1f))
            .coerceAtLeast(0.1f)
        val localRatio = (availableWidth / availableHeight.coerceAtLeast(1f)).coerceAtLeast(0.1f)
        val fillScreen = kotlin.math.abs(remoteRatio - localRatio) < 0.08f
        val fitWidth: Float
        val fitHeight: Float
        if (fillScreen) {
            // cover：按较高的那一边放大，超出的部分被父容器裁掉。
            fitHeight = maxOf(availableHeight, availableWidth / remoteRatio)
            fitWidth = fitHeight * remoteRatio
        } else {
            fitWidth = minOf(availableWidth, availableHeight * remoteRatio)
            fitHeight = fitWidth / remoteRatio
        }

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
                // 两条提权通道都没起来时，光有“重新连接”没用：用户不知道该去开哪个 App。
                val context = LocalContext.current
                val needsShizuku = (state.error + state.message).contains("Shizuku")
                if (needsShizuku) {
                    Spacer(Modifier.height(6.dp))
                    TextButton(
                        text = "打开 Shizuku",
                        onClick = {
                            runCatching {
                                val intent = context.packageManager
                                    .getLaunchIntentForPackage("moe.shizuku.privileged.api")
                                    ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                if (intent != null) context.startActivity(intent)
                            }
                        },
                    )
                }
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

        // 极简悬浮状态条：只有一个很小的胶囊，点它才弹出操作面板。
        // 不再占顶部一条工具栏，也不挡被控机顶部的手势区。
        // 一个小圆点代替原来的文字胶囊：蓝=已连上、黄=还在连。
        // 可以随手拖到任何位置，避免挡住画面里的按钮（这本来就是悬浮物的意义）。
        if (!showMenu) {
            Box(
                Modifier.align(Alignment.TopStart)
                    .offset { dotOffset }
                    .padding(10.dp)
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.40f))
                    .pointerInput(Unit) { detectTapGestures { showMenu = true } }
                    .pointerInput(Unit) {
                        detectDragGestures { change, drag ->
                            change.consume()
                            dotOffset = IntOffset(
                                (dotOffset.x + drag.x).toInt(),
                                (dotOffset.y + drag.y).toInt(),
                            )
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(10.dp).background(
                        if (state.connected) Color(0xFF3B82F6) else Color(0xFFFFC53D),
                        CircleShape,
                    ),
                )
            }
        }

        AnimatedVisibility(
            visible = showMenu,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.30f))
                    .pointerInput(Unit) { detectTapGestures { showMenu = false } },
            )
        }

        AnimatedVisibility(
            visible = showMenu,
            enter = fadeIn() + slideInHorizontally(initialOffsetX = { -it }),
            exit = fadeOut() + slideOutHorizontally(targetOffsetX = { -it }),
            modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(start = 10.dp, top = 6.dp),
        ) {
            Column(
                Modifier.width(228.dp)
                    // 字体放大或小屏时这排菜单会超出屏幕，必须能滚，之前是死的。
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState())
                    .background(Color.Black.copy(alpha = 0.88f), RoundedCornerShape(26.dp))
                    .padding(horizontal = 6.dp, vertical = 8.dp),
            ) {
                Text(
                    state.deviceName.ifBlank { "远程设备" },
                    color = Color.White.copy(alpha = 0.55f),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                )
                SheetItem("远程主页") { showMenu = false; onKey(3) }
                SheetItem("远程返回键") { showMenu = false; onKey(4) }
                SheetItem("最近任务") { showMenu = false; onKey(187) }
                SheetItem("远程解锁") { showMenu = false; pin = ""; showUnlock = true }
                SheetItem(
                    if (state.audioEnabled) "静音（声音还给被控机）" else "开启声音",
                ) { showMenu = false; onMute(state.audioEnabled) }
                SheetItem("重新连接") { showMenu = false; onRetry() }
                SheetItem(if (debugTouch) "隐藏触摸坐标" else "显示触摸坐标") {
                    showMenu = false
                    debugTouch = !debugTouch
                }
                SheetItem("方向自检") { showMenu = false; onSwipeTest() }
                Box(
                    Modifier.padding(horizontal = 14.dp, vertical = 4.dp).fillMaxWidth()
                        .height(1.dp).background(Color.White.copy(alpha = 0.10f)),
                )
                SheetItem("退出远控", danger = true) { showMenu = false; onBack() }
            }
        }
    }
}

/** 侧滑面板里的一行：不做图标，只留文字，避免再出现一排花花绿绿的小按钮。 */
@Composable
private fun SheetItem(title: String, danger: Boolean = false, onClick: () -> Unit) {
    Text(
        title,
        color = if (danger) Color(0xFFFF6B6B) else Color.White,
        fontSize = 15.sp,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 13.dp),
    )
}
