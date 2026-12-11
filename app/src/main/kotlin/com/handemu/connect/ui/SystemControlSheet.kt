package com.handemu.connect.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.handemu.connect.system.SystemControlManager
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import top.yukonga.miuix.kmp.theme.MiuixTheme

private enum class PanelTab(val label: String) {
    Network("网络"),
    Display("显示"),
    Action("操作"),
}

/**
 * 控制面板：远程改对方设备的系统状态。
 *
 * 原则：显示的每一项都来自对方回报；读不到就写「读不到」而不是编一个值。
 * 面板开着时对方每 1.5 秒回一次状态，操作后也会立刻补读，不需要手动刷新。
 */
@Composable
fun SystemControlSheet(
    state: SystemControlManager.UiState,
    allowed: Boolean,
    onClose: () -> Unit,
    onDnd: (Boolean) -> Unit,
    onAutoRotate: (Boolean) -> Unit,
    onBrightness: (Int) -> Unit,
    onBrightnessAuto: (Boolean) -> Unit,
    onScreenTimeout: (Int) -> Unit,
    onVolumeDown: () -> Unit,
    onVolumeUp: () -> Unit,
    onMute: () -> Unit,
    onWifi: (Boolean) -> Unit,
    onMobileData: (Boolean) -> Unit,
    onBluetooth: (Boolean) -> Unit,
    onAirplane: (Boolean) -> Unit,
    onLocation: (Boolean) -> Unit,
    onDarkMode: (Boolean) -> Unit,
    onPowerSave: (Boolean) -> Unit,
    onStayAwake: (Boolean) -> Unit,
    onNavBack: () -> Unit,
    onNavHome: () -> Unit,
    onNavRecents: () -> Unit,
    onLock: () -> Unit,
    onWake: () -> Unit,
    onScreenshot: () -> Unit,
    onKillBackground: () -> Unit,
    onReboot: () -> Unit,
    onShutdown: () -> Unit,
    onConnectWifi: (SystemControlManager.WifiNet, String) -> Unit,
    onForgetWifi: (SystemControlManager.WifiNet) -> Unit,
    onRefresh: () -> Unit,
    onRoaming: (Boolean) -> Unit = {},
    onRescan: () -> Unit = {},
    onRefreshRate: (Int) -> Unit = {},
    onRecord: () -> Unit = {},
    onKillForeground: () -> Unit = {},
    onRebootRecovery: () -> Unit = {},
) {
    var tab by remember { mutableStateOf(PanelTab.Network) }
    val surface = MiuixTheme.colorScheme.onSurface

    // 固定占屏 92%：内部滚动区用 weight(1f) 拿到真实剩余高度，不再靠屏幕高度做减法。
    // 只要有权限就撑满，读状态期间也能滑动，不至于卡在半屏被裁掉。
    var dragOffset by remember { mutableFloatStateOf(0f) }
    DemuBottomSheet(
        onDismiss = onClose,
        heightFraction = if (allowed) 0.92f else 0f,
        dragOffset = dragOffset,
    ) {
        // 顶部拖拽条：往下一甩就关，符合系统底部弹窗的手感。
        Box(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp)
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragStart = { dragOffset = 0f },
                        onDragEnd = {
                            if (dragOffset > 120f) onClose() else dragOffset = 0f
                        },
                        onDragCancel = { dragOffset = 0f },
                        onVerticalDrag = { _, dy ->
                            dragOffset = (dragOffset + dy).coerceAtLeast(0f)
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(width = 36.dp, height = 4.dp)
                    .background(surface.copy(alpha = 0.18f), CircleShape),
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("控制面板", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(3.dp))
                Text(
                    listOfNotNull(
                        state.peerName.ifBlank { "对方的设备" },
                        state.state?.foreground?.substringBefore("/")?.let { "前台 $it" },
                        if (state.updatedAt > 0L) {
                            "更新于 " + SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                                .format(Date(state.updatedAt))
                        } else {
                            null
                        },
                    ).joinToString(" · "),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = surface.copy(alpha = 0.5f),
                )
            }
            Text(
                if (state.busy) "同步中" else "刷新",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.primary,
                modifier = Modifier
                    .clickable(onClick = onRefresh)
                    .padding(vertical = 6.dp, horizontal = 8.dp),
            )
        }

        Spacer(Modifier.height(12.dp))

        if (!allowed) {
            Hint(
                "对方尚未允许「控制面板」。请让对方在设备详情里打开这项权限。",
                "默认关闭：它能改网络、系统设置，甚至重启对方设备。",
            )
            return@DemuBottomSheet
        }

        val current = state.state
        if (current == null) {
            Hint(state.message.ifBlank { "正在读取对方状态…" }, null)
            return@DemuBottomSheet
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PanelTab.values().forEach { item ->
                TabPill(item.label, tab == item) { tab = item }
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val channel = current.channel.ifBlank { "未知通道" }
            Tag(channel)
            if (!current.rootReady) {
                Text(
                    "shell 权限 · 标「需 Root」的项不可用",
                    fontSize = 10.sp,
                    color = surface.copy(alpha = 0.4f),
                )
            } else {
                Text("全部项可执行", fontSize = 10.sp, color = surface.copy(alpha = 0.4f))
            }
        }
        Spacer(Modifier.height(10.dp))

        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            when (tab) {
                PanelTab.Network -> NetworkTab(
                    current = current,
                    message = state.message,
                    onWifi = onWifi,
                    onMobileData = onMobileData,
                    onBluetooth = onBluetooth,
                    onAirplane = onAirplane,
                    onLocation = onLocation,
                    onConnectWifi = onConnectWifi,
                    onForgetWifi = onForgetWifi,
                    scanning = state.scanning,
                    onRoaming = onRoaming,
                    onRescan = onRescan,
                )

                PanelTab.Display -> DisplayTab(
                    current = current,
                    onBrightness = onBrightness,
                    onBrightnessAuto = onBrightnessAuto,
                    onAutoRotate = onAutoRotate,
                    onScreenTimeout = onScreenTimeout,
                    onDarkMode = onDarkMode,
                    onStayAwake = onStayAwake,
                    onDnd = onDnd,
                    onPowerSave = onPowerSave,
                    onVolumeDown = onVolumeDown,
                    onVolumeUp = onVolumeUp,
                    onMute = onMute,
                    refreshRate = current.refreshRate,
                    onRefreshRate = onRefreshRate,
                )

                PanelTab.Action -> ActionTab(
                    rootReady = current.rootReady,
                    onNavBack = onNavBack,
                    onNavHome = onNavHome,
                    onNavRecents = onNavRecents,
                    onLock = onLock,
                    onWake = onWake,
                    onScreenshot = onScreenshot,
                    onKillBackground = onKillBackground,
                    onReboot = onReboot,
                    onShutdown = onShutdown,
                    onRecord = onRecord,
                    onKillForeground = onKillForeground,
                    onRebootRecovery = onRebootRecovery,
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                state.message.ifBlank { "命令在对方设备上执行，需要对方开启 Shizuku 或 Root。" },
                fontSize = 11.sp,
                color = surface.copy(alpha = 0.38f),
            )
            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun NetworkTab(
    current: SystemControlManager.SysState,
    message: String,
    onWifi: (Boolean) -> Unit,
    onMobileData: (Boolean) -> Unit,
    onBluetooth: (Boolean) -> Unit,
    onAirplane: (Boolean) -> Unit,
    onLocation: (Boolean) -> Unit,
    onConnectWifi: (SystemControlManager.WifiNet, String) -> Unit,
    onForgetWifi: (SystemControlManager.WifiNet) -> Unit,
    scanning: Boolean = false,
    onRoaming: (Boolean) -> Unit = {},
    onRescan: () -> Unit = {},
) {
    GroupCard {
        SwitchRow("Wi-Fi", current.wifi?.let { if (it) "已开启" else "已关闭" } ?: "读不到", current.wifi == true, onWifi)
        Divider()
        SwitchRow(
            "移动数据",
            when {
                current.dataActive == true -> "已连接蜂窝网络"
                current.mobileData == true -> "开关已开，当前未连接"
                current.mobileData == false -> "已关闭"
                else -> "读不到"
            },
            current.mobileData == true,
            onMobileData,
            enabled = current.rootReady,
            tag = if (current.rootReady) null else "需 Root",
        )
        if (current.dataDebug.isNotBlank()) {
            Text(
                "读数：${current.dataDebug}",
                fontSize = 10.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
            )
        }
        Divider()
        SwitchRow(
            "数据漫游",
            current.roaming?.let { if (it) "已开启" else "已关闭" } ?: "读不到",
            current.roaming == true,
            onRoaming,
        )
        Divider()
        SwitchRow("蓝牙", current.bluetooth?.let { if (it) "已开启" else "已关闭" } ?: "读不到", current.bluetooth == true, onBluetooth)
        Divider()
        SwitchRow("飞行模式", current.airplane?.let { if (it) "已开启" else "已关闭" } ?: "读不到", current.airplane == true, onAirplane)
        Divider()
        SwitchRow("定位", current.location?.let { if (it) "已开启" else "已关闭" } ?: "读不到", current.location == true, onLocation)
    }

    Spacer(Modifier.height(12.dp))

    GroupCard(title = "当前网络") {
        InfoRow("Wi-Fi", current.ssid ?: "未连接")
        Divider()
        InfoRow("IP 地址", current.ip ?: "读不到")
    }

    Spacer(Modifier.height(12.dp))

    GroupCard(title = "附近的 Wi-Fi") {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 12.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (scanning) "正在扫描…" else "共 ${current.wifiList.size} 个网络",
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            )
            Spacer(Modifier.weight(1f))
            Text(
                "重新扫描",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.primary.copy(alpha = if (scanning) 0.4f else 1f),
                modifier = Modifier
                    .clickable(enabled = !scanning, onClick = onRescan)
                    .padding(vertical = 6.dp, horizontal = 6.dp),
            )
        }
        Divider()
        var passwordFor by remember { mutableStateOf<SystemControlManager.WifiNet?>(null) }
        var password by remember { mutableStateOf("") }

        if (current.wifiList.isEmpty()) {
            Text(
                "没扫到网络。可能是对方 Wi-Fi 关了、没给「附近的设备」权限，或系统不提供扫描接口。",
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            )
        }
        current.wifiList.forEachIndexed { index, net ->
            if (index > 0) Divider()
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (net.secured) {
                            passwordFor = net
                            password = ""
                        } else {
                            onConnectWifi(net, "")
                        }
                    }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        net.ssid,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        when {
                            net.saved && net.secured -> "已保存 · 需要密码"
                            net.saved -> "已保存"
                            net.secured -> "需要密码"
                            else -> "开放网络"
                        },
                        fontSize = 11.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                    )
                }
                Text(
                    "连接",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.primary,
                )
            }

            if (passwordFor?.ssid == net.ssid) {
                Divider()
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(
                                MiuixTheme.colorScheme.onSurface.copy(alpha = 0.05f),
                                RoundedCornerShape(10.dp),
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicTextField(
                            value = password,
                            onValueChange = { password = it },
                            singleLine = true,
                            textStyle = TextStyle(
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MiuixTheme.colorScheme.primary),
                            visualTransformation = PasswordVisualTransformation(),
                            decorationBox = { inner ->
                                if (password.isEmpty()) {
                                    Text(
                                        "输入「${net.ssid}」的密码",
                                        fontSize = 13.sp,
                                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.35f),
                                    )
                                }
                                inner()
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PanelButton("取消") { passwordFor = null }
                        PanelButton("连接") {
                            onConnectWifi(net, password)
                            passwordFor = null
                        }
                    }
                }
            }
        }

        if (current.wifiList.isNotEmpty()) {
            Divider()
            Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(
                    "长按可移除已保存的网络",
                    fontSize = 11.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.35f),
                )
            }
            current.wifiList.filter { it.saved }.forEach { net ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onForgetWifi(net) }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        "移除「${net.ssid}」",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.error.copy(alpha = 0.85f),
                    )
                }
            }
        }
        if (message.isNotBlank()) {
            Divider()
            Text(
                message,
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
    }
}

@Composable
private fun DisplayTab(
    current: SystemControlManager.SysState,
    onBrightness: (Int) -> Unit,
    onBrightnessAuto: (Boolean) -> Unit,
    onAutoRotate: (Boolean) -> Unit,
    onScreenTimeout: (Int) -> Unit,
    onDarkMode: (Boolean) -> Unit,
    onStayAwake: (Boolean) -> Unit,
    onDnd: (Boolean) -> Unit,
    onPowerSave: (Boolean) -> Unit,
    onVolumeDown: () -> Unit,
    onVolumeUp: () -> Unit,
    onMute: () -> Unit,
    refreshRate: Float? = null,
    onRefreshRate: (Int) -> Unit = {},
) {
    GroupCard(title = "亮度") {
        Row(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("暗" to 40, "中" to 110, "亮" to 180, "最亮" to 255).forEach { (label, value) ->
                val active = !current.brightnessAuto && kotlin.math.abs(current.brightness - value) <= 25
                Chip(label, active) { onBrightness(value) }
            }
        }
        Divider()
        SwitchRow("自动亮度", "由对方的光线传感器决定", current.brightnessAuto, onBrightnessAuto)
    }

    Spacer(Modifier.height(12.dp))

    GroupCard(title = "刷新率") {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(60, 90, 120).forEach { hz ->
                val active = refreshRate != null && kotlin.math.abs(refreshRate - hz) < 5f
                Chip("${hz}Hz", active) { onRefreshRate(hz) }
            }
        }
        Text(
            if (refreshRate != null) "当前峰值约 ${refreshRate.toInt()}Hz" else "读不到刷新率，部分 ROM 不写这个键",
            fontSize = 11.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.4f),
            modifier = Modifier.padding(start = 16.dp, bottom = 8.dp),
        )
    }

    Spacer(Modifier.height(12.dp))

    GroupCard(title = "屏幕") {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("15 秒" to 15_000, "30 秒" to 30_000, "1 分钟" to 60_000, "5 分钟" to 300_000)
                .forEach { (label, value) ->
                    Chip(label, kotlin.math.abs(current.screenTimeout - value) < 1_000) { onScreenTimeout(value) }
                }
        }
        Text(
            "屏幕超时",
            fontSize = 11.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.4f),
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
        )
        Divider()
        SwitchRow("自动旋转", "关闭后锁定当前方向", current.autoRotate, onAutoRotate)
        Divider()
        SwitchRow("深色模式", "整机主题切换", current.darkMode ?: false, onDarkMode)
        Divider()
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PanelButton("屏幕常亮 开") { onStayAwake(true) }
            PanelButton("屏幕常亮 关") { onStayAwake(false) }
        }
    }

    Spacer(Modifier.height(12.dp))

    GroupCard(title = "声音与功耗") {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PanelButton("音量 −") { onVolumeDown() }
            PanelButton("静音") { onMute() }
            PanelButton("音量 +") { onVolumeUp() }
        }
        Divider()
        InfoRow(
            "媒体音量",
            if (current.volume != null && current.volumeMax != null) {
                "${current.volume} / ${current.volumeMax}"
            } else {
                "读不到"
            },
        )
        Divider()
        SwitchRow("勿扰模式", "来电与通知静音", current.dnd, onDnd)
        Divider()
        SwitchRow("省电模式", "限制后台与性能", current.powerSave ?: false, onPowerSave)
    }
}

@Composable
private fun ActionTab(
    rootReady: Boolean,
    onNavBack: () -> Unit,
    onNavHome: () -> Unit,
    onNavRecents: () -> Unit,
    onLock: () -> Unit,
    onWake: () -> Unit,
    onScreenshot: () -> Unit,
    onKillBackground: () -> Unit,
    onReboot: () -> Unit,
    onShutdown: () -> Unit,
    onRecord: () -> Unit = {},
    onKillForeground: () -> Unit = {},
    onRebootRecovery: () -> Unit = {},
) {
    GroupCard(title = "导航键") {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PanelButton("返回") { onNavBack() }
            PanelButton("主页") { onNavHome() }
            PanelButton("最近任务") { onNavRecents() }
        }
    }

    Spacer(Modifier.height(12.dp))

    GroupCard(title = "快捷操作") {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PanelButton("锁屏") { onLock() }
            PanelButton("唤醒") { onWake() }
            PanelButton("截屏") { onScreenshot() }
        }
        Divider()
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PanelButton("清空后台") { onKillBackground() }
            PanelButton("强停前台") { onKillForeground() }
        }
        Divider()
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PanelButton("录屏 15 秒") { onRecord() }
        }
    }

    Spacer(Modifier.height(12.dp))

    DangerCard(
        rootReady = rootReady,
        onReboot = onReboot,
        onShutdown = onShutdown,
        onRecovery = onRebootRecovery,
    )
}

@Composable
private fun DangerCard(
    rootReady: Boolean,
    onReboot: () -> Unit,
    onShutdown: () -> Unit,
    onRecovery: () -> Unit = {},
) {
    var confirm by remember { mutableStateOf<String?>(null) }
    GroupCard(title = "危险操作") {
        if (confirm == null) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DangerButton("重启对方", enabled = rootReady) { confirm = "reboot" }
                DangerButton("关机对方", enabled = rootReady) { confirm = "shutdown" }
                DangerButton("进 Recovery", enabled = rootReady) { confirm = "recovery" }
                if (!rootReady) {
                    Text(
                        "需 Root",
                        fontSize = 10.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                }
            }
        } else {
            val label = when (confirm) {
                "reboot" -> "重启"
                "shutdown" -> "关机"
                else -> "重启到 Recovery"
            }
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(
                    "$label 会立刻中断对方正在做的事，这里无法撤销。",
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PanelButton("取消") { confirm = null }
                    DangerButton("确定$label") {
                        when (confirm) {
                            "reboot" -> onReboot()
                            "shutdown" -> onShutdown()
                            else -> onRecovery()
                        }
                        confirm = null
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupCard(title: String? = null, content: @Composable () -> Unit) {
    Column {
        if (title != null) {
            Text(
                title,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
            )
        }
        Column(
            Modifier
                .fillMaxWidth()
                .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.035f), RoundedCornerShape(16.dp)),
        ) {
            content()
        }
    }
}

@Composable
private fun Divider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp)
            .height(0.6.dp)
            .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
    )
}

@Composable
private fun InfoRow(title: String, value: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f))
        Spacer(Modifier.weight(1f))
        Text(
            value,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    hint: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    tag: String? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                if (tag != null) Tag(tag)
            }
            Spacer(Modifier.height(2.dp))
            Text(hint, fontSize = 11.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f))
        }
        // 没权限时开关本身也置灰，避免看起来还能点。
        Switch(checked = checked, enabled = enabled, onCheckedChange = onChange)
    }
}

@Composable
private fun Tag(text: String) {
    val color = MiuixTheme.colorScheme.primary
    Text(
        text,
        fontSize = 9.sp,
        fontWeight = FontWeight.Medium,
        color = color,
        maxLines = 1,
        modifier = Modifier
            .background(color.copy(alpha = 0.12f), RoundedCornerShape(5.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

@Composable
private fun Hint(main: String, sub: String?) {
    Text(
        main,
        fontSize = 13.sp,
        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
    )
    if (sub != null) {
        Spacer(Modifier.height(6.dp))
        Text(sub, fontSize = 11.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.4f))
    }
}

@Composable
private fun TabPill(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        label,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
        color = if (selected) MiuixTheme.colorScheme.onPrimary
        else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.65f),
        modifier = Modifier
            .background(
                if (selected) MiuixTheme.colorScheme.primary
                else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f),
                RoundedCornerShape(12.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 8.dp),
    )
}

@Composable
private fun RowScope.Chip(label: String, active: Boolean, onClick: () -> Unit) {
    Text(
        label,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
        color = if (active) MiuixTheme.colorScheme.onPrimary
        else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.7f),
        modifier = Modifier
            .weight(1f)
            .background(
                if (active) MiuixTheme.colorScheme.primary
                else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f),
                RoundedCornerShape(11.dp),
            )
            .clickable(onClick = onClick)
            .padding(vertical = 9.dp),
    )
}

@Composable
private fun RowScope.PanelButton(label: String, onClick: () -> Unit) {
    Text(
        label,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
        maxLines = 1,
        modifier = Modifier
            .weight(1f)
            .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f), RoundedCornerShape(11.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 11.dp),
    )
}

@Composable
private fun RowScope.DangerButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        label,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
        maxLines = 1,
        color = MiuixTheme.colorScheme.error.copy(alpha = if (enabled) 1f else 0.35f),
        modifier = Modifier
            .weight(1f)
            .background(MiuixTheme.colorScheme.error.copy(alpha = if (enabled) 0.1f else 0.04f), RoundedCornerShape(11.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 11.dp),
    )
}
