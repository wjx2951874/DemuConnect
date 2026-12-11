package com.handemu.connect.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowForward
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.List
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Person
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.handemu.connect.R
import com.handemu.connect.privilege.PermissionWizard
import com.handemu.connect.privilege.PrivilegeManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import kotlin.math.PI
import kotlin.math.sin

/**
 * 首次启动引导：欢迎 → 提升权限（Root / Shizuku）→ 登录（可跳过）→ 权限待办清单 → 完成。
 *
 * 欢迎页不铺任何渐变：纯浅色底，应用图标在上、应用名在下，底部一颗圆形继续按钮。
 * 按钮和后面的操作统一用 Miuix 的 Button，跟 HyperIsland 的引导页是同一套手感。
 * 设置页每页顶部一个系统风格的线性图标 + 标题，下面才是卡片内容。
 */
private val Ink = Color(0xFF12131A)
private val Sub = Color(0xFF7C828E)
private val Accent = Color(0xFF3482FF)
private val PageBg = Color(0xFFF7F7FA)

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

    Box(Modifier.fillMaxSize().background(PageBg)) {
        if (step == 0) {
            WelcomePage(onContinue = { step = 1 })
        } else {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .statusBarsPadding()
                    .padding(horizontal = 20.dp)
            ) {
                when (step) {
                    // ------------------------------------------------------ 权限
                    1 -> {
                        StepHeader(
                            icon = Icons.Rounded.Lock,
                            title = "提升控制权限",
                            subtitle = "权限越高，能替你做的事越多。两样都有时优先用 Root。",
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
                            Spacer(Modifier.height(14.dp))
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
                        StepHeader(
                            icon = Icons.Rounded.Person,
                            title = "登录账户",
                            subtitle = "登录后设备列表会自动同步到网页控制台，换设备也不用重新配。",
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
                        StepHeader(
                            icon = Icons.Rounded.List,
                            title = "把权限补齐",
                            subtitle = if (state.anyReady) "有提权通道，下面这些可以直接一键改掉。"
                            else "当前没有提权通道，点每一项会跳到对应系统页面。",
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
                        StepHeader(
                            icon = Icons.Rounded.CheckCircle,
                            title = "准备完成",
                            subtitle = when {
                                state.rootAvailable -> "已就绪：Root 通道，画面、声音、控制全开。"
                                state.shizukuAuthorized -> "已就绪：Shizuku 通道，声音可转发。"
                                else -> "已就绪：普通模式，随时可以在设置里提升权限。"
                            },
                        )
                    }
                }

                Spacer(Modifier.height(180.dp))
            }

            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 20.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 16.dp),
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
                                .background(if (index == step - 1) Accent else Color(0x1F000000))
                        )
                    }
                }
                when (step) {
                    1 -> PrimaryButton("继续") { step = 2 }
                    2 -> {
                        PrimaryButton("去登录") { onFinish(true) }
                        Spacer(Modifier.height(8.dp))
                        TextButton(
                            text = "跳过登录",
                            onClick = { step = 3 },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    3 -> PrimaryButton("继续") { step = 4 }
                    else -> PrimaryButton("开始使用") { onFinish(false) }
                }
            }
        }
    }
}

/**
 * 欢迎页：纯色底，图标在上、应用名在下，底部一颗圆形继续按钮。
 * 入场只做缩放与淡入，不引入任何渐变或流光。
 */
@Composable
private fun WelcomePage(onContinue: () -> Unit) {
    val alpha = remember { Animatable(0f) }
    val scale = remember { Animatable(0.86f) }
    var ready by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        launch {
            alpha.animateTo(1f, tween(320, easing = IntroSinOut))
            ready = true
        }
        scale.animateTo(1f, tween(460, easing = IntroCubicOut))
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Image(
                painter = painterResource(R.mipmap.ic_launcher),
                contentDescription = null,
                modifier = Modifier
                    .size(104.dp)
                    .graphicsLayer {
                        this.alpha = alpha.value
                        scaleX = scale.value
                        scaleY = scale.value
                    }
                    .clip(RoundedCornerShape(26.dp)),
                contentScale = ContentScale.Crop,
            )
            Spacer(Modifier.height(26.dp))
            Text(
                "Demu互联",
                fontSize = 34.sp,
                fontWeight = FontWeight.Bold,
                color = Ink,
                modifier = Modifier.graphicsLayer { this.alpha = alpha.value },
            )
        }

        Button(
            onClick = { if (ready) onContinue() },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 96.dp),
            cornerRadius = 48.dp,
            minWidth = 96.dp,
            minHeight = 96.dp,
            insideMargin = PaddingValues(0.dp),
        ) {
            Image(
                painter = rememberVectorPainter(Icons.Rounded.ArrowForward),
                contentDescription = "继续",
                colorFilter = ColorFilter.tint(Color.White),
                modifier = Modifier.size(30.dp),
            )
        }
    }
}

/** 设置页统一的头部：系统风格的线性图标 + 标题 + 说明。 */
@Composable
private fun StepHeader(icon: ImageVector, title: String, subtitle: String) {
    Column(
        Modifier.fillMaxWidth().padding(top = 40.dp, bottom = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painter = rememberVectorPainter(icon),
            contentDescription = null,
            colorFilter = ColorFilter.tint(Accent),
            modifier = Modifier.size(60.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text(title, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = Ink)
        Spacer(Modifier.height(8.dp))
        Text(
            subtitle,
            fontSize = 13.sp,
            color = Sub,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 主操作按钮：Miuix Button，跟 HyperIsland 引导页的「下一步」同一套组件。 */
@Composable
private fun PrimaryButton(text: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        minHeight = 48.dp,
    ) {
        Text(text, fontSize = 16.sp, color = Color.White)
    }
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

/** 入场曲线：sinOut 淡入 + cubicOut 收尾。 */
private val IntroSinOut = Easing { fraction -> sin(fraction * PI.toFloat() / 2f) }
private val IntroCubicOut = Easing { fraction ->
    val inverse = 1f - fraction
    1f - inverse * inverse * inverse
}
