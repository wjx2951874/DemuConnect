package com.handemu.connect.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.handemu.connect.system.SystemControlManager
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 控制面板：远程改对方设备的系统状态。
 *
 * 原则：显示的每一项都来自对方回报；读不到就显示「状态未知」而不是编一个值。
 * 危险动作（重启/关机）必须在本机二次确认，并且要求对方已授予「控制面板」权限。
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
    onRefresh: () -> Unit,
) {
    val maxHeight = (LocalConfiguration.current.screenHeightDp - 150).dp
    DemuBottomSheet(onDismiss = onClose) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("控制面板", fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(3.dp))
                Text(
                    state.peerName.ifBlank { "对方的设备" },
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                )
            }
            Text(
                if (state.busy) "同步中…" else "刷新",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.primary,
                modifier = Modifier
                    .clickable(onClick = onRefresh)
                    .padding(vertical = 6.dp, horizontal = 4.dp),
            )
        }

        Spacer(Modifier.height(12.dp))

        if (!allowed) {
            Text(
                "对方尚未允许「控制面板」。请在对方设备的设备详情里，把「控制面板」打开再来。",
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "这个权限默认关闭：它能改网络、系统设置，甚至重启对方设备。",
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.4f),
            )
            return@DemuBottomSheet
        }

        val current = state.state
        if (current == null) {
            Text(
                state.message.ifBlank { "正在读取对方状态…" },
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
            return@DemuBottomSheet
        }

        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight)
                .verticalScroll(rememberScrollState()),
        ) {
            InfoRow("当前前台", current.foreground?.substringBefore("/") ?: "读不到")

            Spacer(Modifier.height(16.dp))

            // ---- 网络 ----
            SectionTitle("网络")
            FlagRow("Wi-Fi", current.wifi, "无线局域网开关", onWifi)
            FlagRow("移动数据", current.mobileData, "蜂窝数据开关", onMobileData)
            FlagRow("蓝牙", current.bluetooth, "蓝牙开关", onBluetooth)
            FlagRow("飞行模式", current.airplane, "切断全部无线连接", onAirplane)
            FlagRow("定位", current.location, "允许应用获取位置", onLocation)
            Spacer(Modifier.height(6.dp))
            InfoRow("当前网络", listOfNotNull(current.ssid, current.ip).joinToString(" · ").ifBlank { "读不到" })

            Spacer(Modifier.height(16.dp))

            // ---- 显示 ----
            SectionTitle("显示")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("暗" to 40, "中" to 110, "亮" to 180, "最亮" to 255).forEach { (label, value) ->
                    val active = !current.brightnessAuto && kotlin.math.abs(current.brightness - value) <= 25
                    Chip(label, active) { onBrightness(value) }
                }
            }
            Spacer(Modifier.height(4.dp))
            SwitchRow("自动亮度", "由光线传感器决定", current.brightnessAuto, onBrightnessAuto)
            SwitchRow("深色模式", "整机主题切换", current.darkMode ?: false, onDarkMode)
            SwitchRow("自动旋转", "关闭后锁定当前方向", current.autoRotate, onAutoRotate)
            Spacer(Modifier.height(6.dp))
            Text(
                "屏幕超时",
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("15 秒" to 15_000, "30 秒" to 30_000, "1 分钟" to 60_000, "5 分钟" to 300_000)
                    .forEach { (label, value) ->
                        Chip(label, kotlin.math.abs(current.screenTimeout - value) < 1_000) { onScreenTimeout(value) }
                    }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PanelButton("屏幕常亮 开") { onStayAwake(true) }
                PanelButton("屏幕常亮 关") { onStayAwake(false) }
            }

            Spacer(Modifier.height(16.dp))

            // ---- 声音与勿扰 ----
            SectionTitle("声音与勿扰")
            SwitchRow("勿扰模式", "来电与通知静音", current.dnd, onDnd)
            SwitchRow("省电模式", "限制后台与性能", current.powerSave ?: false, onPowerSave)
            Spacer(Modifier.height(6.dp))
            InfoRow(
                "媒体音量",
                if (current.volume != null && current.volumeMax != null) {
                    "${current.volume} / ${current.volumeMax}"
                } else {
                    "读不到"
                },
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PanelButton("音量 −") { onVolumeDown() }
                PanelButton("静音") { onMute() }
                PanelButton("音量 +") { onVolumeUp() }
            }

            Spacer(Modifier.height(16.dp))

            // ---- 导航与操作 ----
            SectionTitle("导航与操作")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PanelButton("返回") { onNavBack() }
                PanelButton("主页") { onNavHome() }
                PanelButton("最近任务") { onNavRecents() }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PanelButton("锁屏") { onLock() }
                PanelButton("唤醒") { onWake() }
                PanelButton("截屏") { onScreenshot() }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PanelButton("清空后台") { onKillBackground() }
            }

            Spacer(Modifier.height(18.dp))

            // ---- 危险区 ----
            DangerArea(onReboot = onReboot, onShutdown = onShutdown)

            Spacer(Modifier.height(12.dp))
            Text(
                state.message.ifBlank { "操作在对方设备上执行，需要对方已开启 Shizuku 或 Root。" },
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.4f),
            )
        }
    }
}

@Composable
private fun DangerArea(onReboot: () -> Unit, onShutdown: () -> Unit) {
    var confirm by remember { mutableStateOf<String?>(null) }
    Text(
        "危险操作",
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        color = MiuixTheme.colorScheme.error.copy(alpha = 0.8f),
        modifier = Modifier.padding(bottom = 8.dp),
    )
    if (confirm == null) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DangerButton("重启对方") { confirm = "reboot" }
            DangerButton("关机对方") { confirm = "shutdown" }
        }
        return
    }
    val label = if (confirm == "reboot") "重启" else "关机"
    Text(
        "$label 会立即中断对方正在做的事，且这里无法撤销。确定要执行吗？",
        fontSize = 12.sp,
        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.65f),
    )
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PanelButton("取消") { confirm = null }
        DangerButton("确定$label") {
            if (confirm == "reboot") onReboot() else onShutdown()
            confirm = null
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
        modifier = Modifier.padding(bottom = 8.dp),
    )
}

@Composable
private fun InfoRow(title: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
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
private fun SwitchRow(title: String, hint: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(2.dp))
            Text(hint, fontSize = 11.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f))
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** 网络类开关：状态读不到时提示「状态未知」，但仍允许操作，避免部分 ROM 读不到就整项变灰。 */
@Composable
private fun FlagRow(title: String, value: Boolean?, hint: String, onChange: (Boolean) -> Unit) {
    SwitchRow(title, if (value == null) "$hint · 状态未知" else hint, checked = value == true, onChange = onChange)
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
private fun RowScope.DangerButton(label: String, onClick: () -> Unit) {
    Text(
        label,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
        maxLines = 1,
        color = MiuixTheme.colorScheme.error,
        modifier = Modifier
            .weight(1f)
            .background(MiuixTheme.colorScheme.error.copy(alpha = 0.1f), RoundedCornerShape(11.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 11.dp),
    )
}
