package com.handemu.connect.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.handemu.connect.R
import com.handemu.connect.privilege.PermissionWizard
import com.handemu.connect.privilege.PrivilegeManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 首次启动引导：欢迎 → 提升权限（Root / Shizuku）→ 登录（可跳过）→ 权限待办清单 → 完成。
 *
 * 欢迎页照 Nexio 课程表那版的结构改：图标压在屏幕 27% 高度、字标 41%、玻璃圆箭头距底 21%，
 * 入场走「0.5 → 0.95 → 1」缩放 + 延迟淡入，箭头 1340ms 后才出现。字标是 Canvas 量完尺寸
 * 再画渐变文字，流光只在绘制阶段读相位，不逐帧重组。
 */
private val Ink = Color(0xFF12131A)
private val Sub = Color(0xFF7C828E)
private val Accent = Color(0xFF3482FF)
private const val WORDMARK_TEXT = "DemuConnect"

@Composable
fun OnboardingScreen(
    privilege: PrivilegeManager,
    onFinish: (openLogin: Boolean) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val state by privilege.state.collectAsState()
    val scope = rememberCoroutineScope()
    val items = remember { PermissionWizard.items(context) }
    val granted = remember { mutableStateMapOf<String, Boolean>() }
    var step by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var lastMsg by remember { mutableStateOf("") }

    Box(Modifier.fillMaxSize().background(Color(0xFFF8F7FD))) {
        SoftBackdrop()

        if (step == 0) {
            WelcomePage(onContinue = { step = 1 })
        } else {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .statusBarsPadding()
                    .padding(horizontal = 22.dp)
            ) {
                when (step) {
                    // ------------------------------------------------------ 权限
                    1 -> {
                        Spacer(Modifier.height(48.dp))
                        SectionTitle("提升控制权限")
                        Text(
                            "权限越高，能替你做的事越多。两样都有时优先用 Root。",
                            fontSize = 13.sp, color = Sub,
                            modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 16.dp),
                        )

                        PrivCard(
                            name = "Root 权限",
                            tag = "推荐",
                            desc = if (state.rootAvailable) "已授权，最高权限通道" else "画面、声音、控制都可以直接接管",
                            enabled = state.rootAvailable,
                            actionLabel = if (state.rootAvailable) "已授权" else "去授权",
                            onAction = {
                                busy = true
                                lastMsg = ""
                                scope.launch {
                                    val r = privilege.exec("id", preferRoot = true)
                                    busy = false
                                    lastMsg = if (r.ok) "已获得 Root 权限" else "授权未完成：${r.output.take(60)}"
                                }
                            },
                        )

                        Spacer(Modifier.height(12.dp))

                        PrivCard(
                            name = "Shizuku",
                            tag = "次选",
                            desc = when {
                                state.shizukuAuthorized -> "已授权，可抓取系统播放声音"
                                state.shizukuAvailable -> "已运行，等待授权"
                                state.shizukuInstalled -> "已安装，未运行"
                                else -> "没有安装也能用，后续可再开启"
                            },
                            enabled = state.shizukuAuthorized,
                            actionLabel = if (state.shizukuAuthorized) "已授权" else "去授权",
                            onAction = {
                                lastMsg = runCatching {
                                    val r = privilege.requestShizuku()
                                    if (r.toString().contains("Granted", true)) "Shizuku 已授权" else "Shizuku：${r}"
                                }.getOrElse { "Shizuku 调用失败：${it.message}" }
                            },
                        )

                        if (!state.rootAvailable && !state.shizukuAvailable) {
                            Spacer(Modifier.height(16.dp))
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp)) {
                                    Text("也可以先以普通模式继续", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Ink)
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        "普通模式下画面需要每次授权同屏，声音无法转发，触控受限。之后拿到权限再回来开即可。",
                                        fontSize = 12.sp, color = Sub,
                                    )
                                }
                            }
                        }

                        if (lastMsg.isNotBlank()) {
                            Spacer(Modifier.height(12.dp))
                            Text(lastMsg, fontSize = 12.sp, color = if (state.anyReady) Accent else Sub)
                        }
                    }

                    // ------------------------------------------------------ 登录
                    2 -> {
                        Spacer(Modifier.height(48.dp))
                        SectionTitle("登录账户")
                        Text(
                            "登录后设备列表会自动同步到网页控制台，换设备也不用重新配。",
                            fontSize = 13.sp, color = Sub,
                            modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 16.dp),
                        )
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp)) {
                                Text("登录后自动同步", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Ink)
                                Spacer(Modifier.height(6.dp))
                                Text("网页端、另一台手机都能看到同一份设备列表。", fontSize = 12.sp, color = Sub)
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Text("不登录也能用，本地配对照常工作，只是不同步到云端。", fontSize = 12.sp, color = Sub)
                    }

                    // ------------------------------------------------------ 清单
                    3 -> {
                        Spacer(Modifier.height(48.dp))
                        SectionTitle("把权限补齐")
                        Text(
                            if (state.anyReady) "有提权通道，下面这些可以直接一键改掉。"
                            else "当前没有提权通道，点每一项会跳到对应系统页面。",
                            fontSize = 13.sp, color = Sub,
                            modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 16.dp),
                        )

                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                                items.forEachIndexed { index, item ->
                                    Row(
                                        Modifier.fillMaxWidth().padding(vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(item.title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Ink)
                                            Spacer(Modifier.height(3.dp))
                                            Text(item.desc, fontSize = 12.sp, color = Sub)
                                        }
                                        val ok = granted[item.id] == true
                                        Text(
                                            if (ok) "已开启" else "待开启",
                                            fontSize = 12.sp,
                                            color = if (ok) Accent else Sub,
                                        )
                                    }
                                    if (index != items.lastIndex) {
                                        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0x0F000000)))
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(14.dp))
                        if (state.anyReady) {
                            TextButton(
                                text = if (busy) "正在开启…" else "一键全部开启",
                                onClick = {
                                    if (busy) return@TextButton
                                    busy = true
                                    scope.launch {
                                        var okCount = 0
                                        items.forEach { item ->
                                            val r = PermissionWizard.apply(privilege, item)
                                            granted[item.id] = r.ok
                                            if (r.ok) okCount++
                                        }
                                        busy = false
                                        lastMsg = "已自动开启 $okCount / ${items.size} 项"
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (lastMsg.isNotBlank()) {
                                Spacer(Modifier.height(10.dp))
                                Text(lastMsg, fontSize = 12.sp, color = Sub)
                            }
                        } else {
                            Text(
                                "需要 Root 或 Shizuku 才能代你修改；否则请在弹出的系统页面里手动打开。",
                                fontSize = 12.sp, color = Sub,
                            )
                        }
                    }

                    // ------------------------------------------------------ 完成
                    else -> {
                        Spacer(Modifier.height(56.dp))
                        ReadyArt()
                        Spacer(Modifier.height(28.dp))
                        Text("准备完成", fontSize = 30.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                        Spacer(Modifier.height(12.dp))
                        Text(
                            when {
                                state.rootAvailable -> "已就绪：Root 通道，画面、声音、控制全开。"
                                state.shizukuAuthorized -> "已就绪：Shizuku 通道，声音可转发。"
                                else -> "已就绪：普通模式，随时可以在设置里提升权限。"
                            },
                            fontSize = 14.sp, color = Sub,
                        )
                    }
                }

                Spacer(Modifier.height(210.dp))
            }

            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 22.dp, vertical = 22.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 18.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    repeat(4) { index ->
                        Box(
                            Modifier
                                .padding(horizontal = 3.dp)
                                .height(6.dp)
                                .width(if (index == step - 1) 20.dp else 6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(if (index == step - 1) Color(0xFF7C77C8) else Color(0x1F000000))
                        )
                    }
                }
                when (step) {
                    1 -> TextButton(
                        text = "继续",
                        onClick = { step = 2 },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    2 -> {
                        TextButton(
                            text = "去登录",
                            onClick = { onFinish(true) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        TextButton(
                            text = "跳过登录",
                            onClick = { step = 3 },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    3 -> TextButton(
                        text = "继续",
                        onClick = { step = 4 },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    else -> TextButton(
                        text = "开始使用",
                        onClick = { onFinish(false) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

/**
 * 欢迎页：图标 + 字标 + 玻璃圆箭头，排版比例照 Nexio 的 WelcomeLayout。
 * 入场时间轴：图标/字标 60ms 后 440ms sinOut 淡入，缩放 440ms 到 0.95 再 700ms 到 1；
 * 箭头 1340ms 才出现，450ms cubicOut 放大淡入，播完才允许点击。
 */
@Composable
private fun WelcomePage(onContinue: () -> Unit) {
    val emblemAlpha = remember { Animatable(0f) }
    val emblemScale = remember { Animatable(0.5f) }
    val buttonEnter = remember { Animatable(0f) }
    var introFinished by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        launch {
            delay(60)
            emblemAlpha.animateTo(1f, tween(440, easing = IntroSinOut))
        }
        launch {
            emblemScale.animateTo(0.95f, tween(440, easing = IntroSinOut))
            emblemScale.animateTo(1f, tween(700, easing = IntroCubicOut))
        }
        launch {
            delay(1340)
            buttonEnter.animateTo(1f, tween(450, easing = IntroCubicOut))
            introFinished = true
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // 矮屏（分屏/折叠展开）下 21% 可能小于按钮半径，负 padding 会直接崩，先夹住
        val arrowBottom = (maxHeight * 0.21f - 47.dp).coerceAtLeast(0.dp)

        // 图标落在 27% 高度
        Image(
            painter = painterResource(R.mipmap.ic_launcher),
            contentDescription = null,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = maxHeight * 0.27f)
                .size(88.dp)
                .graphicsLayer {
                    alpha = emblemAlpha.value
                    scaleX = emblemScale.value
                    scaleY = emblemScale.value
                }
                .clip(RoundedCornerShape(22.dp)),
            contentScale = ContentScale.Crop,
        )

        // 字标在 41% 高度，和图标同一条缩放曲线
        WelcomeWordmark(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = maxHeight * 0.41f + 13.dp),
            alpha = { emblemAlpha.value },
            scale = { emblemScale.value },
        )

        // 圆箭头：中心距底 21%，直径 94dp
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = arrowBottom)
                .size(94.dp)
                .graphicsLayer {
                    val progress = buttonEnter.value
                    alpha = progress
                    val scale = 0.9f + 0.1f * progress
                    scaleX = scale
                    scaleY = scale
                    transformOrigin = TransformOrigin(0.5f, 0.5f)
                }
                .shadow(20.dp, CircleShape)
                .clip(CircleShape)
                .background(Color(0xE0FFFFFF))
                .clickable(enabled = introFinished, onClick = onContinue),
            contentAlignment = Alignment.Center,
        ) {
            ArrowRight()
        }
    }
}

/**
 * 字标：先量好尺寸再画，渐变随相位横向流动。
 * 相位只在绘制阶段读取，避免整块文字逐帧重组。
 */
@Composable
private fun WelcomeWordmark(
    modifier: Modifier = Modifier,
    alpha: () -> Float,
    scale: () -> Float,
) {
    val measurer = rememberTextMeasurer()
    val style = remember {
        TextStyle(
            fontSize = 38.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-1).sp,
        )
    }
    val layout = remember(measurer, style) {
        measurer.measure(AnnotatedString(WORDMARK_TEXT), style)
    }
    val density = LocalDensity.current
    val width = with(density) { layout.size.width.toDp() }
    val height = with(density) { layout.size.height.toDp() }

    val transition = rememberInfiniteTransition(label = "wordmark")
    val phase: State<Float> = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(8000, easing = LinearEasing)),
        label = "phase",
    )

    Canvas(
        modifier = modifier
            .size(width, height)
            .graphicsLayer {
                this.alpha = alpha()
                val s = scale()
                scaleX = s
                scaleY = s
            },
    ) {
        val shift = phase.value * 1600f - 800f
        drawText(
            textLayoutResult = layout,
            brush = Brush.linearGradient(
                colors = WordmarkColors,
                start = Offset(shift, 0f),
                end = Offset(shift + 1600f, 0f),
            ),
        )
    }
}

/** 四段渐变，首尾同色，横向移动时能无缝衔接。 */
private val WordmarkColors = listOf(
    Color(0xFF3E5A96),
    Color(0xFF1F3560),
    Color(0xFF5A78B0),
    Color(0xFF3E5A96),
)

/** 整屏柔光：淡紫主光斑缓慢绕圈，右下一团淡蓝，左下提亮。纯绘制，不依赖 shader。 */
@Composable
private fun SoftBackdrop() {
    val transition = rememberInfiniteTransition(label = "backdrop")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(24000, easing = LinearEasing)),
        label = "phase",
    )

    Box(
        Modifier.fillMaxSize().drawBehind {
            val w = size.width
            val h = size.height
            drawRect(
                Brush.radialGradient(
                    colors = listOf(Color(0xFFC2B8F6), Color(0x00C2B8F6)),
                    center = Offset(w * (0.50f + 0.05f * sin(phase)), h * (0.15f + 0.03f * cos(phase))),
                    radius = w * 1.18f,
                )
            )
            drawRect(
                Brush.radialGradient(
                    colors = listOf(Color(0xFFB0CAF6), Color(0x00B0CAF6)),
                    center = Offset(w * (0.97f + 0.03f * cos(phase * 0.8f)), h * (0.72f + 0.04f * sin(phase * 0.7f))),
                    radius = w * 0.95f,
                )
            )
            drawRect(
                Brush.radialGradient(
                    colors = listOf(Color(0xFFFFFFFF), Color(0x00FFFFFF)),
                    center = Offset(w * (0.04f + 0.03f * sin(phase * 0.6f)), h * 0.95f),
                    radius = w * 0.90f,
                )
            )
        }
    )
}

private fun ArrowRight() {
    Canvas(Modifier.size(30.dp)) {
        val stroke = 2.4.dp.toPx()
        val color = Color(0xFF4B4A54)
        val midY = size.height / 2f
        drawLine(color, Offset(size.width * 0.10f, midY), Offset(size.width * 0.90f, midY), stroke, StrokeCap.Round)
        drawLine(
            color,
            Offset(size.width * 0.56f, size.height * 0.18f),
            Offset(size.width * 0.90f, midY),
            stroke,
            StrokeCap.Round,
        )
        drawLine(
            color,
            Offset(size.width * 0.56f, size.height * 0.82f),
            Offset(size.width * 0.90f, midY),
            stroke,
            StrokeCap.Round,
        )
    }
}

/** 完成页的收尾图形：一个圆底 + 勾。 */
@Composable
private fun ReadyArt() {
    Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(112.dp).background(
                Brush.radialGradient(listOf(Color(0x2234C759), Color(0x0034C759))),
                CircleShape,
            ),
        )
        Box(
            Modifier.size(64.dp).clip(CircleShape).background(Color(0xFF34C759)),
            contentAlignment = Alignment.Center,
        ) {
            Text("✓", fontSize = 30.sp, color = Color.White, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = Ink)
}

@Composable
private fun PrivCard(
    name: String,
    tag: String,
    desc: String,
    enabled: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = Ink)
                Spacer(Modifier.size(8.dp))
                Box(
                    Modifier.clip(RoundedCornerShape(6.dp)).background(Color(0x143482FF))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(tag, fontSize = 10.sp, color = Accent)
                }
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier.size(8.dp).clip(CircleShape)
                        .background(if (enabled) Color(0xFF2ECC71) else Color(0xFFC9CDD4))
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(desc, fontSize = 12.sp, color = Sub)
            Spacer(Modifier.height(10.dp))
            TextButton(
                text = actionLabel,
                onClick = onAction,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 入场用的 sinOut / cubicOut，和 Nexio 的曲线一致。 */
private val IntroSinOut = Easing { fraction -> sin(fraction * PI.toFloat() / 2f) }
private val IntroCubicOut = Easing { fraction ->
    val inverse = 1f - fraction
    1f - inverse * inverse * inverse
}
