package com.handemu.connect.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import com.handemu.connect.pairing.LinkMode
import com.handemu.connect.pairing.PairedPeer
import com.handemu.connect.pairing.PeerPermission
import com.handemu.connect.pairing.RemoteDeviceInfo
import com.handemu.connect.transfer.FileTransferState
import com.handemu.connect.transfer.TransferStatus
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 单台设备的完整页面：概览、动作入口、详情、传输状态、移除。 */
@Composable
fun DeviceDetailScreen(
    peer: PairedPeer,
    info: RemoteDeviceInfo?,
    connected: Boolean,
    linkMode: LinkMode? = null,
    relayOnline: Boolean = false,
    transfer: FileTransferState?,
    onRequestInfo: () -> Unit,
    onSendFile: (Uri) -> Unit,
    onOpenSms: () -> Unit,
    onOpenScreen: () -> Unit,
    onPlanned: (String) -> Unit,
    onOpenReceived: (String) -> Unit,
    onDelete: () -> Unit,
    onOpenDiagnostics: () -> Unit = {},
    onTestIroh: () -> Unit = {},
    /** 本机允许这台设备做什么（权威值，开关就是它）。 */
    grants: Set<PeerPermission> = PeerPermission.defaults(),
    /** 这台设备允许本机做什么（决定上面的动作入口能不能点）。 */
    peerGrants: Set<PeerPermission> = PeerPermission.defaults(),
    onGrantChange: (PeerPermission, Boolean) -> Unit = { _, _ -> },
) {
    var confirmDelete by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onSendFile(uri)
    }
    val name = peer.name.ifBlank { "Android 设备" }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp)
            .padding(bottom = 28.dp),
    ) {
        Spacer(Modifier.height(10.dp))

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DeviceAvatar(connected, size = 62)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            name,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(5.dp))
                        Text(
                            info?.deviceModel?.takeIf { it.isNotBlank() } ?: "型号未识别",
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        when {
                            !connected && relayOnline -> "在线 · 中继待连接"
                            !connected -> "离线"
                            linkMode == LinkMode.Relay -> "在线 · 中继"
                            linkMode == LinkMode.Turn -> "在线 · UDP 中继"
                            linkMode == LinkMode.Lan -> "在线 · 局域网"
                            else -> "在线"
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (connected || relayOnline) Color(0xFF34C759)
                        else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                        modifier = Modifier
                            .background(
                                if (connected || relayOnline) Color(0xFF34C759).copy(alpha = 0.12f)
                                else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f),
                                RoundedCornerShape(9.dp),
                            )
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                    )
                }

                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                // 设备详情里也留一个入口：连接不对劲时第一反应是点进设备看详情。
                Text(
                    "连接诊断 ›",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable(onClick = onOpenDiagnostics)
                        .padding(vertical = 6.dp)
                        .width(92.dp),
                )
                Text(
                    "iroh 测试 ›",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable(onClick = onTestIroh)
                        .padding(vertical = 6.dp)
                        .width(96.dp),
                )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Tile(
                        "发送文件",
                        Icons.Filled.Send,
                        enabled = connected && peerGrants.contains(PeerPermission.Files),
                        Modifier.weight(1f),
                    ) { picker.launch(arrayOf("*/*")) }
                    Tile(
                        "查看短信",
                        Icons.Filled.Email,
                        enabled = connected && peerGrants.contains(PeerPermission.Messages),
                        Modifier.weight(1f),
                    ) { onOpenSms() }
                    Tile(
                        "屏幕控制",
                        Icons.Filled.Smartphone,
                        enabled = connected && peerGrants.contains(PeerPermission.Mirror),
                        Modifier.weight(1f),
                    ) { onOpenScreen() }
                    Tile("刷新状态", Icons.Filled.Refresh, enabled = connected, Modifier.weight(1f)) { onRequestInfo() }
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(vertical = 4.dp)) {
                Text(
                    "这台设备可以",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                )
                PeerPermission.values().forEach { permission ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(permission.title, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                permission.hint,
                                fontSize = 11.sp,
                                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            )
                        }
                        Switch(
                            checked = grants.contains(permission),
                            onCheckedChange = { onGrantChange(permission, it) },
                        )
                    }
                }
                Text(
                    "关闭立即生效：对方做不到这件事，正在进行的操作也会当场中断。",
                    fontSize = 11.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                )
            }
        }

        if (transfer != null) {
            Spacer(Modifier.height(10.dp))
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        "${if (transfer.direction.name == "Send") "发送" else "接收"} · ${transfer.name}",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(8.dp))
                    ProgressLine(transfer.progress)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        when (transfer.status) {
                            TransferStatus.Waiting -> transfer.message.ifBlank { "等待对方接收" }
                            TransferStatus.Transferring -> "${(transfer.progress * 100).toInt()}% · ${transfer.message}"
                            TransferStatus.Done -> transfer.message.ifBlank { "已完成" }
                            TransferStatus.Rejected -> transfer.message.ifBlank { "对方拒绝" }
                            TransferStatus.Failed -> transfer.message.ifBlank { "传输失败" }
                        },
                        fontSize = 12.sp,
                        color = if (transfer.status == TransferStatus.Failed) MiuixTheme.colorScheme.error
                        else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    )
                    if (transfer.status == TransferStatus.Done && transfer.savedPath.isNotBlank()) {
                        Spacer(Modifier.height(10.dp))
                        TextButton(
                            text = "打开文件",
                            onClick = { onOpenReceived(transfer.savedPath) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                if (info == null) {
                    Text(
                        if (connected) "正在获取设备信息…" else "设备未连接",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "打开对端 Demu 互联即可自动重连并同步电量、网络等信息。",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("电量", fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f))
                        Spacer(Modifier.width(14.dp))
                        Box(Modifier.weight(1f)) {
                            ProgressLine(info.battery.coerceIn(0, 100) / 100f)
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(
                            "${info.battery}%",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    InfoLine("网络", info.network)
                    Spacer(Modifier.height(11.dp))
                    InfoLine("IP 地址", info.ip)
                    Spacer(Modifier.height(11.dp))
                    InfoLine("设备名称", info.model.ifBlank { name })
                    Spacer(Modifier.height(11.dp))
                    InfoLine("设备型号", info.deviceModel.ifBlank { "未识别" })
                    if (info.brand.isNotBlank() || info.sdk > 0) {
                        Spacer(Modifier.height(11.dp))
                        InfoLine(
                            "系统",
                            listOf(info.brand, "Android ${info.sdk}").filter { it.isNotBlank() }.joinToString(" "),
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "更新于 ${formatTime(info.updatedAt)}${if (connected || relayOnline) "" else " · 离线显示上次记录"}",
                        fontSize = 11.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Card(Modifier.fillMaxWidth()) {
            Column {
                Text(
                    "配对于 ${formatDate(peer.pairedAt)}",
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    modifier = Modifier.padding(16.dp),
                )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(0.6.dp)
                        .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { confirmDelete = true }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Filled.Delete,
                        contentDescription = null,
                        tint = MiuixTheme.colorScheme.error,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("移除这台设备", fontSize = 14.sp, color = MiuixTheme.colorScheme.error)
                }
            }
        }
    }

    if (confirmDelete) {
        DemuBottomSheet(onDismiss = { confirmDelete = false }) {
            Text("移除设备", fontSize = 18.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            Text(
                "确定移除「$name」吗？移除后需要重新配对才能自动连接。",
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
            )
            Spacer(Modifier.height(20.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(text = "取消", onClick = { confirmDelete = false }, modifier = Modifier.weight(1f))
                Button(
                    onClick = {
                        confirmDelete = false
                        onDelete()
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("移除") }
            }
        }
    }
}

@Composable
private fun Tile(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val tint = if (enabled) MiuixTheme.colorScheme.primary
    else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.32f)
    Column(
        modifier
            .background(
                if (enabled) MiuixTheme.colorScheme.primary.copy(alpha = 0.10f)
                else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.05f),
                RoundedCornerShape(14.dp),
            )
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(19.dp))
        Spacer(Modifier.height(6.dp))
        Text(label, fontSize = 11.sp, color = tint, maxLines = 1)
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f))
        Text(
            value.ifBlank { "—" },
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun formatDate(millis: Long): String {
    if (millis <= 0) return "未知时间"
    return SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date(millis))
}

private fun formatTime(millis: Long): String {
    if (millis <= 0) return "未知时间"
    return SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date(millis))
}