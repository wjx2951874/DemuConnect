package com.handemu.connect.ui

import com.handemu.connect.system.DeviceKind

import android.net.Uri
import android.widget.Toast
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
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.handemu.connect.pairing.LinkMode
import com.handemu.connect.pairing.PairedPeer
import com.handemu.connect.pairing.PeerPermission
import com.handemu.connect.pairing.RemoteDeviceInfo
import com.handemu.connect.transfer.FileTransferState
import com.handemu.connect.transfer.TransferStatus
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 单台设备的完整页面。
 *
 * 排版原则：一屏只留两个主操作（控制面板 / 屏幕控制），其余降级为胶囊；
 * 设备名只在大标题出现一次，卡片里不再重复，避免整页都是同一串字。
 */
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
    onOpenSystemControl: () -> Unit,
    onOpenMore: () -> Unit,
    onOpenReceived: (String) -> Unit,
    onDelete: () -> Unit,
    onOpenDiagnostics: () -> Unit = {},
    onTestIroh: () -> Unit = {},
    /** 本机允许这台设备做什么（权威值，开关就是它）。 */
    grants: Set<PeerPermission> = PeerPermission.defaults(),
    /** 这台设备允许本机做什么（决定本机能点哪些入口）。 */
    peerGrants: Set<PeerPermission> = PeerPermission.defaults(),
    onGrantChange: (PeerPermission, Boolean) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    var confirmDelete by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onSendFile(uri)
    }
    val canMirror = connected && peerGrants.contains(PeerPermission.Mirror)
    val canSystem = connected && peerGrants.contains(PeerPermission.SystemControl)
    val canFiles = connected && peerGrants.contains(PeerPermission.Files)
    val canSms = connected && peerGrants.contains(PeerPermission.Messages)
    fun denied(what: String) {
        Toast.makeText(context, "对方未允许${what}", Toast.LENGTH_SHORT).show()
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = 30.dp),
    ) {
        Spacer(Modifier.height(6.dp))

        // 设备名由外层 TopAppBar 的大标题负责（那份会随滚动收起），
        // 这里不再重复画一遍，否则会出现两行一模一样的设备名。
        Spacer(Modifier.height(3.dp))
        Text(
            listOfNotNull(
                info?.deviceModel?.takeIf { it.isNotBlank() },
                "已配对 ${daysSince(peer.pairedAt)} 天",
            ).joinToString(" · "),
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )

        Spacer(Modifier.height(16.dp))

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DeviceAvatar(connected, DeviceKind.isComputer(info), size = 70)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            when {
                                !connected && relayOnline -> "中继待连接"
                                !connected -> "离线"
                                linkMode == LinkMode.Lan -> "在线 · 局域网"
                                linkMode == LinkMode.P2p -> "在线 · 直连"
                                linkMode == LinkMode.Turn -> "在线 · UDP 中继"
                                linkMode == LinkMode.Relay -> "在线 · 中继"
                                else -> "在线"
                            },
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (connected || relayOnline) Color(0xFF17924A)
                            else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                            modifier = Modifier
                                .background(
                                    if (connected || relayOnline) Color(0xFF17924A).copy(alpha = 0.11f)
                                    else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f),
                                    RoundedCornerShape(8.dp),
                                )
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                        Spacer(Modifier.height(7.dp))
                        Text(
                            if (connected) "下面两个按钮直接操作这台设备"
                            else "打开对端 Demu 即可自动重连",
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
                )
                Spacer(Modifier.height(12.dp))

                Row {
                    Metric("电量", info?.let { "${it.battery}%" } ?: "—", Modifier.weight(1f))
                    Metric("网络", info?.network?.takeIf { it.isNotBlank() } ?: "—", Modifier.weight(1f))
                    Metric("更新", info?.let { shortTime(it.updatedAt) } ?: "—", Modifier.weight(1f))
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // 两个主操作：控制面板（浅色）在左，屏幕控制（实心）在右。
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PrimaryAction(
                label = "控制面板",
                icon = Icons.Filled.Tune,
                filled = false,
                enabled = canSystem,
                modifier = Modifier.weight(1f),
            ) {
                if (canSystem) onOpenSystemControl() else denied("控制面板")
            }
            PrimaryAction(
                label = "屏幕控制",
                icon = Icons.Filled.Smartphone,
                filled = true,
                enabled = canMirror,
                modifier = Modifier.weight(1f),
            ) {
                if (canMirror) onOpenScreen() else denied("查看屏幕")
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GhostAction("发送文件", Icons.Filled.Send, canFiles, Modifier.weight(1f)) {
                if (canFiles) picker.launch(arrayOf("*/*")) else denied("接收文件")
            }
            GhostAction("查看短信", Icons.Filled.Email, canSms, Modifier.weight(1f)) {
                if (canSms) onOpenSms() else denied("短信同步")
            }
            GhostAction("更多", Icons.Filled.MoreHoriz, connected, Modifier.weight(1f)) {
                onOpenMore()
            }
        }

        if (transfer != null) {
            Spacer(Modifier.height(12.dp))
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
                        Text(
                            "打开文件",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.primary,
                            modifier = Modifier
                                .clickable { onOpenReceived(transfer.savedPath) }
                                .padding(vertical = 4.dp),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(vertical = 6.dp)) {
                Text(
                    "这台设备可以",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                )
                PeerPermission.values().forEach { permission ->
                    // 前置权限没开时，后置项（远程控制）直接置灰：不允许「不能看却能控制」。
                    val blockedBy = permission.dependsOn?.takeIf { it !in grants }
                    val enabled = blockedBy == null
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                permission.title,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = MiuixTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.4f),
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                if (blockedBy != null) "需先开启「${blockedBy.title}」" else permission.hint,
                                fontSize = 11.sp,
                                color = MiuixTheme.colorScheme.onSurface.copy(alpha = if (enabled) 0.5f else 0.3f),
                            )
                        }
                        Switch(
                            checked = grants.contains(permission),
                            onCheckedChange = { onGrantChange(permission, it) },
                            enabled = enabled,
                        )
                    }
                }
                Text(
                    "关闭立即生效：对方做不到这件事，正在进行的操作也会当场中断。",
                    fontSize = 11.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.42f),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row {
                    DetailItem("IP 地址", info?.ip?.takeIf { it.isNotBlank() } ?: "—", Modifier.weight(1f))
                    DetailItem(
                        "系统",
                        info?.let {
                            it.os.ifBlank {
                                // 老版本对端不带 os 字段：安卓按 sdk 拼，PC 只显示品牌。
                                listOf(it.brand, if (it.sdk > 0) "Android ${it.sdk}" else "")
                                    .filter { value -> value.isNotBlank() }
                                    .joinToString(" ")
                            }
                        } ?: "—",
                        Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(12.dp))
                Row {
                    DetailItem("配对时间", formatDate(peer.pairedAt), Modifier.weight(1f))
                    DetailItem("上次更新", info?.let { formatTime(it.updatedAt) } ?: "—", Modifier.weight(1f))
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Card(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { confirmDelete = true }
                    .padding(vertical = 16.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "移除此设备",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.error,
                )
            }
        }
    }

    if (confirmDelete) {
        DemuBottomSheet(onDismiss = { confirmDelete = false }) {
            Text("移除这台设备？", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text(
                "会解除配对并清空对它的权限授权，重新连接需要再配对一次。",
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
            Spacer(Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "取消",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .weight(1f)
                        .background(
                            MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f),
                            RoundedCornerShape(14.dp),
                        )
                        .clickable { confirmDelete = false }
                        .padding(vertical = 13.dp),
                )
                Text(
                    "移除",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .weight(1f)
                        .background(MiuixTheme.colorScheme.error, RoundedCornerShape(14.dp))
                        .clickable {
                            confirmDelete = false
                            onDelete()
                        }
                        .padding(vertical = 13.dp),
                )
            }
        }
    }
}

@Composable
private fun Metric(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, fontSize = 11.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f))
        Spacer(Modifier.height(3.dp))
        Text(value, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun DetailItem(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier.padding(end = 8.dp)) {
        Text(label, fontSize = 11.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f))
        Spacer(Modifier.height(3.dp))
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun PrimaryAction(
    label: String,
    icon: ImageVector,
    filled: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val background = when {
        filled && enabled -> MiuixTheme.colorScheme.primary
        filled -> MiuixTheme.colorScheme.primary.copy(alpha = 0.35f)
        else -> MiuixTheme.colorScheme.primary.copy(alpha = if (enabled) 0.12f else 0.06f)
    }
    val content = when {
        filled -> MiuixTheme.colorScheme.onPrimary
        enabled -> MiuixTheme.colorScheme.primary
        else -> MiuixTheme.colorScheme.onSurface.copy(alpha = 0.35f)
    }
    Row(
        modifier
            .height(52.dp)
            .background(background, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(7.dp))
        Text(label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = content)
    }
}

@Composable
private fun GhostAction(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier
            .height(66.dp)
            .background(MiuixTheme.colorScheme.surface, RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (enabled) MiuixTheme.colorScheme.primary
            else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.28f),
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.height(5.dp))
        Text(
            label,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = if (enabled) MiuixTheme.colorScheme.onSurface.copy(alpha = 0.85f)
            else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.32f),
        )
    }
}

private fun daysSince(millis: Long): Int {
    if (millis <= 0L) return 0
    return (((System.currentTimeMillis() - millis) / 86_400_000L).toInt()).coerceAtLeast(0)
}

private fun shortTime(millis: Long): String {
    if (millis <= 0L) return "—"
    val delta = System.currentTimeMillis() - millis
    return when {
        delta < 60_000L -> "刚刚"
        delta < 3_600_000L -> "${delta / 60_000L} 分钟前"
        delta < 86_400_000L -> "${delta / 3_600_000L} 小时前"
        else -> formatDate(millis)
    }
}

private fun formatDate(millis: Long): String =
    if (millis <= 0L) "—" else SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(millis))

private fun formatTime(millis: Long): String =
    if (millis <= 0L) "—" else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
