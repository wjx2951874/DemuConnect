package com.handemu.connect.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.handemu.connect.privilege.PermissionWizard
import com.handemu.connect.privilege.PrivilegeChannel
import com.handemu.connect.privilege.PrivilegeManager
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

/**
 * 首次启动引导：欢迎 → 提升权限（Root / Shizuku）→ 登录（可跳过）→ 权限待办清单 → 完成。
 * 视觉走 Miuix 组件 + 浅色渐变底，跟主界面同一套语言。
 */
private val Ink = Color(0xFF12131A)
private val Sub = Color(0xFF7C828E)
private val Accent = Color(0xFF3482FF)
private val PageTop = Color(0xFFF6F7FB)
private val PageBottom = Color(0xFFEDF1F9)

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

    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(PageTop, PageBottom)))
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
        ) {
            Spacer(Modifier.height(if (step == 0) 150.dp else 72.dp))

            when (step) {
                // ---------------------------------------------------------- 欢迎
                0 -> {
                    Text("DemuConnect", fontSize = 34.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                    Spacer(Modifier.height(14.dp))
                    Text(
                        "手机控制手机，画面、声音、触控一次到位。",
                        fontSize = 15.sp, color = Sub,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "接下来用一分钟把权限准备好，之后就不用再管了。",
                        fontSize = 13.sp, color = Sub,
                    )
                }

                // ---------------------------------------------------------- 权限
                1 -> {
                    SectionTitle("提升控制权限")
                    Text(
                        "权限越高，能替你做的事越多。两样都有时优先用 Root。",
                        fontSize = 13.sp, color = Sub, modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 16.dp),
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

                // ---------------------------------------------------------- 登录
                2 -> {
                    SectionTitle("登录账户")
                    Text(
                        "登录后设备列表会自动同步到网页控制台，换设备也不用重新配。",
                        fontSize = 13.sp, color = Sub, modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 16.dp),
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

                // ---------------------------------------------------------- 清单
                3 -> {
                    SectionTitle("把权限补齐")
                    Text(
                        if (state.anyReady) "有提权通道，下面这些可以直接一键改掉。" else "当前没有提权通道，点每一项会跳到对应系统页面。",
                        fontSize = 13.sp, color = Sub, modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 16.dp),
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
                        Text("需要 Root 或 Shizuku 才能代你修改；否则请在弹出的系统页面里手动打开。", fontSize = 12.sp, color = Sub)
                    }
                }

                // ---------------------------------------------------------- 完成
                else -> {
                    Spacer(Modifier.height(40.dp))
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

            Spacer(Modifier.height(36.dp))
        }

        // 底部主按钮
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 28.dp)
        ) {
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
                    text = if (step == 0) "开始" else "开始使用",
                    onClick = { if (step == 0) step = 1 else onFinish(false) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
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