package com.handemu.connect.ui

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.requiredSize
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Logout
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.draw.clip
import top.yukonga.miuix.kmp.basic.Icon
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
    onSleep: () -> Unit,
    onBack: () -> Unit,
    linkMode: LinkMode? = null,
    latencyMs: Int? = null,
) {
    val currentState by rememberUpdatedState(state)
    // 远控页要吃掉整块屏幕：本机状态栏/导航条一露头就是一圈黑边，还会压住画面顶部。
    // 关键是要拿到真正的 Activity —— Compose 里 LocalView.context 经常被 Miuix 包了
    // 一层 ContextThemeWrapper，直接 `as? Activity` 会拿到 null，于是静默什么也没做
    // （0.1.205 就是这么"改了但看着没改"的）。这里一路拆到 Activity 再取 window。
    val view = androidx.compose.ui.platform.LocalView.current
    val hostActivity = remember(view) {
        var ctx = view.context
        while (ctx is android.content.ContextWrapper && ctx !is android.app.Activity) {
            ctx = ctx.baseContext
        }
        ctx as? android.app.Activity
    }
    androidx.compose.runtime.DisposableEffect(hostActivity) {
        val window = hostActivity?.window
        val controller = window?.let {
            androidx.core.view.WindowCompat.getInsetsController(it, it.decorView)
        }
        val bars = androidx.core.view.WindowInsetsCompat.Type.systemBars()
        if (controller != null && window != null) {
            controller.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(bars)
            // 有些 ROM 在首帧 attach 时会重新摊一次系统栏，补一次。
            window.decorView.post {
                controller.hide(bars)
                window.decorView.requestApplyInsets()
            }
        }
        onDispose {
            controller?.show(bars)
        }
    }
    var showMenu by remember { mutableStateOf(false) }
    var showStatus by remember { mutableStateOf(false) }
    var showUnlock by remember { mutableStateOf(false) }
    var unlockSent by remember { mutableStateOf(false) }
    // false = 完整显示（留黑边，比例绝对正确）；true = 裁切填满整屏。
    var fillFullScreen by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf("") }
    // 圆点拖到哪儿，单位是像素偏移，不做持久化：每次进来从左上角开始更可预期。
    var dotOffset by remember { mutableStateOf(IntOffset.Zero) }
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
        // 不写死任何比例：一切按对端上报的画面宽高算，多台设备互联也不会错。
        val remoteRatio = (state.width.toFloat() / state.height.toFloat().coerceAtLeast(1f))
            .coerceAtLeast(0.1f)
        // 默认「完整显示」：整屏等比缩放进可用区域，比例一定是对的，多出来的地方留黑边。
        // 宁可画面小一圈，也不要为了铺满去裁掉边缘——被裁的往往正好是导航栏和键盘。
        // 想要铺满的人在菜单里切「填满」。
        val fillScreen = fillFullScreen
        val fitWidth: Float
        val fitHeight: Float
        if (fillScreen) {
            // cover：按较高的那一边放大，超出的部分被父容器裁掉。
            fitHeight = maxOf(availableHeight, availableWidth / remoteRatio)
            fitWidth = fitHeight * remoteRatio
        } else {
            // contain：宽、高谁先顶到边界就按谁缩，另一边留黑边。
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
            // requiredSize 而不是 size：size 会被父约束夹回屏幕尺寸，等比就被压成拉伸了（画面看起来发扁）。
            modifier = Modifier.align(Alignment.Center).requiredSize(fitWidth.dp, fitHeight.dp),
        )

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
                                            // 以前这里 onUnlock 完立刻 showUnlock=false，屏幕上就是一闪：
                                            // 用户根本看不清发生了什么，还以为功能坏了。现在留在原地报状态。
                                            if (pin.length >= 4) {
                                                onUnlock(pin)
                                                pin = ""
                                                unlockSent = true
                                            }
                                        }
                                        else -> if (pin.length < 16) pin += key
                                    }
                                },
                            )
                        }
                    }
                }
                if (unlockSent) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "已发送解锁指令，请看画面是否亮起",
                        color = Color(0xFF34C759),
                        fontSize = 11.sp,
                    )
                }
                Spacer(Modifier.height(10.dp))
                TextButton(text = "关闭", onClick = { showUnlock = false; pin = ""; unlockSent = false })
            }
        }

        // 极简悬浮状态条：只有一个很小的胶囊，点它才弹出操作面板。
        // 不再占顶部一条工具栏，也不挡被控机顶部的手势区。
        // 一个小圆点代替原来的文字胶囊：蓝=已连上、黄=还在连。
        // 可以随手拖到任何位置，避免挡住画面里的按钮（这本来就是悬浮物的意义）。
        if (!showMenu) {
            val dotColor = when {
                !state.connected -> Color(0xFF8E8E93)
                linkMode == LinkMode.Turn || linkMode == LinkMode.Relay -> Color(0xFFFFC53D)
                else -> Color(0xFF34C759)
            }
            Box(
                Modifier.align(Alignment.TopStart)
                    .offset { dotOffset }
                    .padding(10.dp)
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.32f))
                    .border(0.5.dp, Color.White.copy(alpha = 0.12f), CircleShape)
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
                Box(Modifier.size(11.dp).background(dotColor, CircleShape))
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
                Modifier.width(256.dp)
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState())
                    .background(Color.Black.copy(alpha = 0.66f), RoundedCornerShape(26.dp))
                    .border(0.5.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(26.dp))
                    .padding(10.dp),
            ) {
                Row(
                    Modifier.padding(start = 6.dp, end = 6.dp, top = 2.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(8.dp).background(
                            if (state.connected) Color(0xFF3B82F6) else Color(0xFFFFC53D),
                            CircleShape,
                        ),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        state.deviceName.ifBlank { if (state.connected) "已连接" else "连接中" },
                        color = Color.White.copy(alpha = 0.62f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (latencyMs != null && state.connected) {
                        Text(
                            "${latencyMs}ms",
                            color = when {
                                latencyMs < 60 -> Color(0xFF34C759)
                                latencyMs < 150 -> Color(0xFFFFC53D)
                                else -> Color(0xFFFF6B6B)
                            },
                            fontSize = 11.sp,
                        )
                    }
                }
                val tiles = listOf(
                    RemoteTile("主页", Icons.Filled.Home) { showMenu = false; onKey(3) },
                    RemoteTile("返回", Icons.AutoMirrored.Filled.ArrowBack) { showMenu = false; onKey(4) },
                    RemoteTile("任务", Icons.Filled.Layers) { showMenu = false; onKey(187) },
                    RemoteTile("唤醒", Icons.Filled.WbSunny) { showMenu = false; onWake() },
                    RemoteTile("息屏", Icons.Filled.Bedtime) { showMenu = false; onSleep() },
                    RemoteTile("解锁", Icons.Filled.LockOpen) {
                        showMenu = false; pin = ""; unlockSent = false; showUnlock = true
                    },
                    RemoteTile(
                        if (state.audioEnabled) "静音" else "声音",
                        if (state.audioEnabled) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                    ) { showMenu = false; onMute(state.audioEnabled) },
                    RemoteTile("重连", Icons.Filled.Refresh) { showMenu = false; onRetry() },
                    RemoteTile(
                        if (fillFullScreen) "完整" else "填满",
                        if (fillFullScreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                    ) { showMenu = false; fillFullScreen = !fillFullScreen },
                )
                tiles.chunked(3).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        row.forEach { tile ->
                            RemoteTileCell(tile, Modifier.weight(1f))
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Box(
                    Modifier.padding(horizontal = 6.dp, vertical = 6.dp).fillMaxWidth()
                        .height(1.dp).background(Color.White.copy(alpha = 0.10f)),
                )
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFFFF453A).copy(alpha = 0.12f))
                        .clickable { showMenu = false; onBack() }
                        .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Filled.Logout,
                        null,
                        tint = Color(0xFFFF6B6B),
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("退出远控", color = Color(0xFFFF6B6B), fontSize = 13.sp)
                }
            }
        }
    }
}

private class RemoteTile(val label: String, val icon: ImageVector, val onClick: () -> Unit)

/** 一格图标按钮：图标在上、小字在下，比一长串文字菜单省地方也更好点。 */
@Composable
private fun RemoteTileCell(tile: RemoteTile, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .clickable { tile.onClick() }
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(tile.icon, null, tint = Color.White.copy(alpha = 0.92f), modifier = Modifier.size(22.dp))
        Spacer(Modifier.height(6.dp))
        Text(tile.label, color = Color.White.copy(alpha = 0.85f), fontSize = 11.sp, maxLines = 1)
    }
}
