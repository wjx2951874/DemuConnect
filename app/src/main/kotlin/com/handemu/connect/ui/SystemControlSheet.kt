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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.handemu.connect.system.SystemControlManager
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 按钮控制面板：远程改对方设备的系统开关。
 * 所有数值都来自对方回报，界面上不做本地乐观更新，避免「显示已静音、实际没静音」。
 */
@Composable
fun SystemControlSheet(
    state: SystemControlManager.UiState,
    allowed: Boolean,
    onClose: () -> Unit,
    onDnd: (Boolean) -> Unit,
    onAutoRotate: (Boolean) -> Unit,
    onBrightness: (Int) -> Unit,
    onVolumeDown: () -> Unit,
    onVolumeUp: () -> Unit,
    onMute: () -> Unit,
    onRefresh: () -> Unit,
) {
    DemuBottomSheet(onDismiss = onClose) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("按钮控制", fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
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

        Spacer(Modifier.height(14.dp))

        if (!allowed) {
            Text(
                "对方尚未允许「按钮控制」。请在对方设备的设备详情里，把「按钮控制」打开再来。",
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "这个权限默认关闭，因为它能改系统设置。",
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

        SwitchRow("勿扰模式", "来电与通知静音", current.dnd, onDnd)
        Spacer(Modifier.height(6.dp))
        SwitchRow("自动旋转", "关闭后锁定当前方向", current.autoRotate, onAutoRotate)

        Spacer(Modifier.height(16.dp))
        Text(
            "屏幕亮度",
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.75f),
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("暗" to 40, "中" to 110, "亮" to 180, "最亮" to 255).forEach { (label, value) ->
                val active = kotlin.math.abs(current.brightness - value) <= 25
                Text(
                    label,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (active) MiuixTheme.colorScheme.onPrimary
                    else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    modifier = Modifier
                        .weight(1f)
                        .background(
                            if (active) MiuixTheme.colorScheme.primary
                            else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f),
                            RoundedCornerShape(11.dp),
                        )
                        .clickable { onBrightness(value) }
                        .padding(vertical = 9.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        Text(
            "音量",
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.75f),
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            VolumeButton("音量 −") { onVolumeDown() }
            VolumeButton("静音") { onMute() }
            VolumeButton("音量 +") { onVolumeUp() }
        }

        Spacer(Modifier.height(14.dp))
        Text(
            state.message.ifBlank { "操作在对方设备上执行，需要对方已开启 Shizuku 或 Root。" },
            fontSize = 11.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.4f),
        )
    }
}

@Composable
private fun SwitchRow(title: String, hint: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(2.dp))
            Text(hint, fontSize = 11.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f))
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun RowScope.VolumeButton(label: String, onClick: () -> Unit) {
    Text(
        label,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        modifier = Modifier
            .weight(1f)
            .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f), RoundedCornerShape(11.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 11.dp),
    )
}
