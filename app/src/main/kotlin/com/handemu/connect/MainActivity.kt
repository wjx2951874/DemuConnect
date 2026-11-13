package com.handemu.connect

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.blur
import top.yukonga.miuix.kmp.blur.drawBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MiuixTheme(controller = remember { ThemeController(ColorSchemeMode.System) }) {
                DemuConnectApp()
            }
        }
    }
}

private data class BottomTab(val title: String, val icon: ImageVector)

private val bottomTabs = listOf(
    BottomTab("首页", Icons.Filled.Home),
    BottomTab("设备", Icons.Filled.Devices),
    BottomTab("设置", Icons.Filled.Settings),
)

@Composable
private fun DemuConnectApp() {
    var tab by remember { mutableIntStateOf(0) }
    val surface = MiuixTheme.colorScheme.surface
    val backdrop = rememberLayerBackdrop {
        drawRect(surface)
        drawContent()
    }

    Box(Modifier.fillMaxSize().background(surface)) {
        // 把页面内容录进 backdrop，底部玻璃条在录制子树之外采样，避免自采递归/黑底。
        Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = bottomTabs[tab].title,
                        largeTitle = bottomTabs[tab].title,
                        color = MiuixTheme.colorScheme.surface,
                        titleColor = MiuixTheme.colorScheme.onSurface,
                        largeTitleColor = MiuixTheme.colorScheme.onSurface,
                    )
                },
            ) { innerPadding ->
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .padding(bottom = 88.dp)
                ) {
                    when (tab) {
                        0 -> HomePage()
                        1 -> DevicesPage()
                        else -> SettingsPage()
                    }
                }
            }
        }

        GlassBottomBar(
            selected = tab,
            onSelect = { tab = it },
            backdrop = backdrop,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun GlassBottomBar(
    selected: Int,
    onSelect: (Int) -> Unit,
    backdrop: Backdrop,
    modifier: Modifier = Modifier,
) {
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val container = MiuixTheme.colorScheme.surfaceContainer
    val primary = MiuixTheme.colorScheme.primary
    val onSurface = MiuixTheme.colorScheme.onSurface

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(64.dp + navBottom)
            .drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    blur(24.dp.toPx(), 24.dp.toPx())
                },
                onDrawSurface = {
                    drawRect(container.copy(alpha = 0.78f))
                    drawLine(
                        color = Color.White.copy(alpha = 0.14f),
                        start = androidx.compose.ui.geometry.Offset(0f, 0f),
                        end = androidx.compose.ui.geometry.Offset(size.width, 0f),
                        strokeWidth = 1.dp.toPx(),
                    )
                },
            )
            .padding(bottom = navBottom),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        bottomTabs.forEachIndexed { index, item ->
            val active = selected == index
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable { onSelect(index) }
                    .padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier.size(width = 56.dp, height = 30.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (active) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(30.dp)
                                .background(primary.copy(alpha = 0.12f), RoundedCornerShape(15.dp))
                        )
                    }
                    Icon(
                        imageVector = item.icon,
                        contentDescription = item.title,
                        tint = if (active) primary else onSurface.copy(alpha = 0.55f),
                        modifier = Modifier.size(23.dp),
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = item.title,
                    fontSize = 11.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (active) primary else onSurface.copy(alpha = 0.55f),
                )
            }
        }
    }
}

@Composable
private fun HomePage() {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spacer(Modifier.height(4.dp))
        StatusCard()
        QuickActions()
        SectionTitle("最近转发")
        RecentForwarding()
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun StatusCard() {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(10.dp).background(Color(0xFF34C759), CircleShape)
                )
                Spacer(Modifier.width(8.dp))
                Text("2 台设备在线", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "当前路径：局域网直连 · 延迟 3 ms",
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
            )
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PathChip("局域网")
                PathChip("IPv6")
                PathChip("中继备用")
            }
        }
    }
}

@Composable
private fun PathChip(text: String) {
    Box(
        Modifier
            .background(
                MiuixTheme.colorScheme.primary.copy(alpha = 0.10f),
                RoundedCornerShape(8.dp)
            )
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(text, fontSize = 12.sp, color = MiuixTheme.colorScheme.primary)
    }
}

@Composable
private fun QuickActions() {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        QuickAction("添加设备", "扫码配对", Icons.Filled.Add, Modifier.weight(1f))
        QuickAction("短信转发", "2 条规则", Icons.Filled.Smartphone, Modifier.weight(1f))
        QuickAction("文件传输", "暂未连接", Icons.Filled.Devices, Modifier.weight(1f))
    }
}

@Composable
private fun QuickAction(
    title: String,
    subtitle: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
) {
    Card(modifier) {
        Column(Modifier.padding(14.dp)) {
            Icon(icon, title, tint = MiuixTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
            Spacer(Modifier.height(10.dp))
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun RecentForwarding() {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 4.dp)) {
            RecentRow("10086", "流量提醒：本月已使用 12.3GB", "小米 15", "已送达")
            RecentRow("95588", "尾号 1234 账户入账 200.00 元", "红米 Note 12 Turbo", "已送达")
            RecentRow("1069****", "验证码 483921", "小米 15", "排队中")
        }
    }
}

@Composable
private fun RecentRow(from: String, content: String, target: String, status: String) {
    Row(
        Modifier.fillMaxWidth().clickable { }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(from, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(8.dp))
                Text(
                    content,
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(3.dp))
            Text(
                "→ $target",
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            )
        }
        Text(
            status,
            fontSize = 11.sp,
            color = if (status == "已送达") Color(0xFF34C759) else Color(0xFFFF9F0A),
        )
    }
}

@Composable
private fun DevicesPage() {
    var selectedDevice by remember { mutableStateOf<MockDevice?>(null) }
    val current = selectedDevice
    if (current == null) {
        DeviceList(onSelect = { selectedDevice = it })
    } else {
        DeviceDetail(device = current, onBack = { selectedDevice = null })
    }
}

private data class MockDevice(
    val name: String,
    val model: String,
    val online: Boolean,
    val battery: Int,
    val path: String,
)

private val mockDevices = listOf(
    MockDevice("小米 15", "Xiaomi 15 · HyperOS 4", true, 76, "局域网"),
    MockDevice("红米 Note 12 Turbo", "Redmi Note 12 Turbo · Root", true, 54, "IPv6"),
    MockDevice("Windows 主机", "Windows 11 · DemuConnect", false, 0, "离线"),
)

@Composable
private fun DeviceList(onSelect: (MockDevice) -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Spacer(Modifier.height(4.dp))
        Button(onClick = {}, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Filled.Add, null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("添加设备")
        }
        Spacer(Modifier.height(2.dp))
        mockDevices.forEach { device ->
            Card(Modifier.fillMaxWidth().clickable { onSelect(device) }) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(42.dp).background(
                            MiuixTheme.colorScheme.primary.copy(alpha = 0.10f),
                            RoundedCornerShape(12.dp)
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Filled.Smartphone, device.name, tint = MiuixTheme.colorScheme.primary)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(device.name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.width(8.dp))
                            Box(
                                Modifier.size(7.dp).background(
                                    if (device.online) Color(0xFF34C759) else Color(0xFF9E9E9E),
                                    CircleShape
                                )
                            )
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            "${device.model} · ${if (device.online) "${device.battery}%" else "离线"}",
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.58f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    PathChip(device.path)
                    Icon(
                        Icons.Filled.KeyboardArrowRight,
                        null,
                        tint = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun DeviceDetail(device: MockDevice, onBack: () -> Unit) {
    var showSms by remember { mutableStateOf(false) }
    if (showSms) {
        SmsForwardingPage(device = device, onBack = { showSms = false })
        return
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spacer(Modifier.height(4.dp))
        TextButton(text = "‹ 返回设备列表", onClick = onBack)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp)) {
                Text(device.name, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(
                    "${device.model} · ${device.path} · ${if (device.online) "在线" else "离线"}",
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.58f),
                )
                Spacer(Modifier.height(12.dp))
                PathChip(if (device.online) "端到端加密" else "等待上线")
            }
        }
        SectionTitle("能力与授权")
        Card(Modifier.fillMaxWidth()) {
            Column {
                CapabilityRow("屏幕观看", "已授权", true)
                CapabilityRow("屏幕控制", "本次会话", true)
                CapabilityRow("文件传输", "已授权", true)
                CapabilityRow("剪贴板", "已授权", true)
                CapabilityRow("短信转发", "2 条规则", true, onClick = { showSms = true })
                CapabilityRow("媒体互用", "未授权", false)
            }
        }
        SectionTitle("更多")
        Card(Modifier.fillMaxWidth()) {
            Column {
                EntryRow("转发日志", "查看短信转发结果")
                EntryRow("传输记录", "文件与剪贴板历史")
                EntryRow("诊断日志", "连接与权限排查")
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun CapabilityRow(
    title: String,
    summary: String,
    enabled: Boolean,
    onClick: (() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = onClick != null) { onClick?.invoke() }
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp)
            Spacer(Modifier.height(2.dp))
            Text(
                summary,
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
            )
        }
        Text(
            if (enabled) "已开启" else "未开启",
            fontSize = 12.sp,
            color = if (enabled) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.35f),
        )
        if (onClick != null) {
            Icon(
                Icons.Filled.KeyboardArrowRight,
                null,
                tint = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun EntryRow(title: String, summary: String) {
    Row(
        Modifier.fillMaxWidth().clickable { }.padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp)
            Spacer(Modifier.height(2.dp))
            Text(summary, fontSize = 11.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f))
        }
        Icon(
            Icons.Filled.KeyboardArrowRight,
            null,
            tint = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f),
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun SmsForwardingPage(device: MockDevice, onBack: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spacer(Modifier.height(4.dp))
        TextButton(text = "‹ 返回 ${device.name}", onClick = onBack)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("短信转发", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(3.dp))
                        Text(
                            "目标设备：${device.name}",
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                        )
                    }
                    Text("已开启", fontSize = 12.sp, color = MiuixTheme.colorScheme.primary)
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    "需要短信接收权限；离线设备会自动排队，上线后补发。",
                    fontSize = 11.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionTitle("转发规则", Modifier.weight(1f), spacer = false)
            TextButton(text = "新增规则", onClick = {})
        }
        Card(Modifier.fillMaxWidth()) {
            Column {
                RuleRow("全部短信", "所有来源 → ${device.name}", true)
                RuleRow("银行通知", "来源包含 95588 → ${device.name}", true)
                RuleRow("验证码", "内容包含 验证码 → ${device.name}", false)
            }
        }
        SectionTitle("高级设置")
        Card(Modifier.fillMaxWidth()) {
            Column {
                EntryRow("默认模板", "[from]：\\n[content]\\n[time]")
                EntryRow("免打扰", "23:00 - 07:00")
                EntryRow("失败重试", "3 次，间隔 30 秒")
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun RuleRow(title: String, summary: String, enabled: Boolean) {
    Row(
        Modifier.fillMaxWidth().clickable { }.padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(2.dp))
            Text(
                summary,
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            if (enabled) "启用" else "停用",
            fontSize = 11.sp,
            color = if (enabled) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.35f),
        )
    }
}

@Composable
private fun SettingsPage() {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spacer(Modifier.height(4.dp))
        AccountCard()
        SectionTitle("设备与授权")
        Card(Modifier.fillMaxWidth()) {
            Column {
                EntryRow("已配对设备", "2 台在线 · 1 台离线")
                EntryRow("授权管理", "本次会话 / 长期授权")
                EntryRow("审计记录", "配对、授权、敏感操作")
            }
        }
        SectionTitle("短信转发")
        Card(Modifier.fillMaxWidth()) {
            Column {
                EntryRow("默认模板", "[from]：\\n[content]\\n[time]")
                EntryRow("去重时间窗", "30 秒")
                EntryRow("默认免打扰", "23:00 - 07:00")
            }
        }
        SectionTitle("权限")
        Card(Modifier.fillMaxWidth()) {
            Column {
                EntryRow("短信权限", "未授权 · 点击去授权")
                EntryRow("通知权限", "已授权")
                EntryRow("电池优化", "建议加入白名单")
            }
        }
        SectionTitle("外观")
        Card(Modifier.fillMaxWidth()) {
            Column {
                EntryRow("深色模式", "跟随系统")
                EntryRow("底部柔光玻璃", "已开启 · 可切纯色")
            }
        }
        SectionTitle("关于")
        Card(Modifier.fillMaxWidth()) {
            Column {
                EntryRow("版本", "0.1.0-ui")
                EntryRow("开源许可", "Miuix / Compose")
                EntryRow("诊断日志", "导出连接与权限日志")
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun AccountCard() {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(52.dp).background(
                    MiuixTheme.colorScheme.primary.copy(alpha = 0.14f),
                    CircleShape
                ),
                contentAlignment = Alignment.Center,
            ) {
                Text("翰", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = MiuixTheme.colorScheme.primary)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text("翰德姆", fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(3.dp))
                Text(
                    "Demu ID：wjx2951874 · 已登录",
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                )
            }
            Icon(
                Icons.Filled.KeyboardArrowRight,
                null,
                tint = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun SectionTitle(
    text: String,
    modifier: Modifier = Modifier,
    spacer: Boolean = true,
) {
    if (spacer) Spacer(Modifier.height(2.dp))
    Text(
        text,
        modifier = modifier.padding(horizontal = 2.dp),
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
    )
}
