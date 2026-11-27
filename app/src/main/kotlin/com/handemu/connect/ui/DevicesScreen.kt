package com.handemu.connect.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.net.Uri
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Devices
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.handemu.connect.pairing.PairedPeer
import com.handemu.connect.pairing.RemoteDeviceInfo
import com.handemu.connect.transfer.FileTransferState
import com.handemu.connect.transfer.TransferStatus
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DevicesScreen(
    peers: List<PairedPeer>,
    loggedIn: Boolean,
    infos: Map<String, RemoteDeviceInfo>,
    connected: Set<String>,
    transfers: List<FileTransferState>,
    onAdd: () -> Unit,
    onDelete: (PairedPeer) -> Unit,
    onRequestInfo: (PairedPeer) -> Unit,
    onSendFile: (PairedPeer, Uri) -> Unit,
    onOpenReceived: (String) -> Unit,
    onBack: (() -> Unit)? = null,
) {
    var pendingDelete by remember { mutableStateOf<PairedPeer?>(null) }
    var detailPeer by remember { mutableStateOf<PairedPeer?>(null) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        AddDeviceCard(onAdd)
        Spacer(Modifier.height(8.dp))

        SmallTitle("已配对设备")
        if (peers.isEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("暂无已配对设备", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(5.dp))
                    Text(
                        "两台设备连接同一个局域网后，点上面的卡片添加设备。",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    )
                }
            }
        } else {
            peers.forEach { peer ->
                val transfer = transfers.lastOrNull { it.peerId == peer.id }
                Card(
                    Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = {
                                detailPeer = peer
                                onRequestInfo(peer)
                            },
                            onLongClick = { pendingDelete = peer },
                        ),
                ) {
                    Row(
                        Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(44.dp)
                                .background(
                                    MiuixTheme.colorScheme.primary.copy(alpha = 0.12f),
                                    RoundedCornerShape(14.dp),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Filled.Devices,
                                null,
                                tint = MiuixTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                peer.name.ifBlank { "Android 设备" },
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(3.dp))
                            val isConnected = connected.contains(peer.id)
                            val info = infos[peer.id]
                            val batteryText = info?.let {
                                "${it.battery}%${if (it.charging) " · 充电中" else ""}"
                            }
                            Text(
                                when {
                                    transfer != null && transfer.status == TransferStatus.Transferring ->
                                        "${if (transfer.direction.name == "Send") "正在发送" else "正在接收"} ${(transfer.progress * 100).toInt()}% · ${transfer.name}"
                                    isConnected && batteryText != null -> "已连接 · $batteryText"
                                    isConnected -> "已连接 · 正在同步电量"
                                    batteryText != null -> "离线 · 上次 $batteryText"
                                    else -> "离线 · 长按删除"
                                },
                                fontSize = 11.sp,
                                color = if (isConnected) {
                                    MiuixTheme.colorScheme.primary
                                } else {
                                    MiuixTheme.colorScheme.onSurface.copy(alpha = 0.52f)
                                },
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }

    detailPeer?.let { peer ->
        DeviceDetailSheet(
            peer = peer,
            info = infos[peer.id],
            connected = connected.contains(peer.id),
            transfer = transfers.lastOrNull { it.peerId == peer.id },
            onRequestInfo = { onRequestInfo(peer) },
            onSendFile = { uri -> onSendFile(peer, uri) },
            onOpenReceived = onOpenReceived,
            onDismiss = { detailPeer = null },
        )
    }

    pendingDelete?.let { peer ->
        DeleteDeviceSheet(
            name = peer.name.ifBlank { "Android 设备" },
            onDismiss = { pendingDelete = null },
            onConfirm = {
                onDelete(peer)
                pendingDelete = null
            },
        )
    }
}

@Composable
private fun AddDeviceCard(onAdd: () -> Unit) {
    Card(
        Modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onAdd,
            ),
    ) {
        Row(
            Modifier.padding(horizontal = 18.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(52.dp)
                    .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Add,
                    contentDescription = "添加设备",
                    tint = MiuixTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text("添加设备", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(3.dp))
                Text(
                    "连接同一 Wi-Fi 的另一台设备",
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                )
            }
            Text(
                "›",
                fontSize = 20.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.4f),
            )
        }
    }
}

@Composable
private fun DeviceDetailSheet(
    peer: PairedPeer,
    info: RemoteDeviceInfo?,
    connected: Boolean,
    transfer: FileTransferState?,
    onRequestInfo: () -> Unit,
    onSendFile: (Uri) -> Unit,
    onOpenReceived: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onSendFile(uri)
    }
    DemuBottomSheet(onDismiss = onDismiss) {
        Text(
            peer.name.ifBlank { "Android 设备" },
            fontSize = 18.sp,
            fontWeight = FontWeight.Medium,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            if (connected) "已连接 · 信任设备" else "离线 · 连接后会自动获取信息",
            fontSize = 12.sp,
            color = if (connected) MiuixTheme.colorScheme.primary
            else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
        )
        Spacer(Modifier.height(16.dp))

        if (info == null) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        if (connected) "正在获取设备信息…" else "设备未连接",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "电量、网络等信息只在已连接时读取。",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    )
                }
            }
        } else {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    InfoRow(
                        "电量",
                        "${info.battery}%${if (info.charging) " · 充电中" else ""}",
                    )
                    Spacer(Modifier.height(8.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .background(
                                MiuixTheme.colorScheme.onSurface.copy(alpha = 0.10f),
                                RoundedCornerShape(3.dp),
                            ),
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth(info.battery.coerceIn(0, 100) / 100f)
                                .height(6.dp)
                                .background(
                                    MiuixTheme.colorScheme.primary,
                                    RoundedCornerShape(3.dp),
                                ),
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    InfoRow("网络", info.network)
                    Spacer(Modifier.height(10.dp))
                    InfoRow("IP 地址", info.ip)
                    Spacer(Modifier.height(10.dp))
                    InfoRow("设备名称", info.model.ifBlank { peer.name.ifBlank { "Android 设备" } })
                    Spacer(Modifier.height(10.dp))
                    InfoRow("设备型号", info.deviceModel.ifBlank { peer.name.ifBlank { "未识别" } })
                    if (info.brand.isNotBlank() || info.sdk > 0) {
                        Spacer(Modifier.height(10.dp))
                        InfoRow(
                            "系统",
                            listOf(info.brand, "Android ${info.sdk}")
                                .filter { it.isNotBlank() }
                                .joinToString(" "),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "信息更新于 ${formatTime(info.updatedAt)}${if (connected) "" else " · 离线显示上次记录"}",
                        fontSize = 11.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                    )
                }
            }
        }

        if (transfer != null) {
            Spacer(Modifier.height(12.dp))
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        "${if (transfer.direction.name == "Send") "发送" else "接收"} · ${transfer.name}",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        when (transfer.status) {
                            TransferStatus.Waiting -> transfer.message.ifBlank { "等待对方接收" }
                            TransferStatus.Transferring -> "${(transfer.progress * 100).toInt()}% · ${transfer.message}"
                            TransferStatus.Done -> transfer.message.ifBlank { "已完成" }
                            TransferStatus.Rejected -> transfer.message.ifBlank { "对方拒绝" }
                            TransferStatus.Failed -> transfer.message.ifBlank { "传输失败" }
                        },
                        fontSize = 12.sp,
                        color = if (transfer.status == TransferStatus.Failed) {
                            MiuixTheme.colorScheme.error
                        } else {
                            MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                        },
                    )
                    if (transfer.totalBytes > 0) {
                        Spacer(Modifier.height(8.dp))
                        Box(
                            Modifier.fillMaxWidth().height(6.dp).background(
                                MiuixTheme.colorScheme.onSurface.copy(alpha = 0.10f),
                                RoundedCornerShape(3.dp),
                            ),
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth(transfer.progress)
                                    .height(6.dp)
                                    .background(MiuixTheme.colorScheme.primary, RoundedCornerShape(3.dp)),
                            )
                        }
                    }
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
        Text(
            "配对时间 ${formatDate(peer.pairedAt)}",
            fontSize = 11.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
        )
        if (connected) {
            Spacer(Modifier.height(12.dp))
            Button(onClick = { pickFile.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                Text("发送文件")
            }
        }
        Spacer(Modifier.height(18.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(text = "关闭", onClick = onDismiss, modifier = Modifier.weight(1f))
            if (connected) {
                Button(onClick = onRequestInfo, modifier = Modifier.weight(1f)) {
                    Text("重新获取")
                }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            label,
            fontSize = 13.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
        )
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun DeleteDeviceSheet(
    name: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    DemuBottomSheet(onDismiss = onDismiss) {
        Text("删除设备", fontSize = 18.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))
        Text(
            "确定移除「$name」吗？移除后需要重新配对才能自动连接。",
            fontSize = 13.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
        )
        Spacer(Modifier.height(20.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(text = "取消", onClick = onDismiss, modifier = Modifier.weight(1f))
            Button(onClick = onConfirm, modifier = Modifier.weight(1f)) {
                Text("删除")
            }
        }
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
