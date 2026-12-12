package com.handemu.connect.ui

import com.handemu.connect.system.DeviceKind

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Email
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
import com.handemu.connect.pairing.RemoteDeviceInfo
import com.handemu.connect.transfer.FileTransferState
import com.handemu.connect.transfer.TransferStatus
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun DevicesScreen(
    peers: List<PairedPeer>,
    loggedIn: Boolean,
    infos: Map<String, RemoteDeviceInfo>,
    connected: Set<String>,
    linkModes: Map<String, LinkMode> = emptyMap(),
    relayOnline: Set<String> = emptySet(),
    statuses: Map<String, String> = emptyMap(),
    selfRelay: Boolean = false,
    p2p: Map<String, String> = emptyMap(),
    transfers: List<FileTransferState>,
    onAdd: () -> Unit,
    onOpenDetail: (PairedPeer) -> Unit,
    onSendFile: (PairedPeer, Uri) -> Unit,
    onOpenScreen: (PairedPeer) -> Unit,
    onPlanned: (String) -> Unit,
    sharing: Boolean = false,
    sharingMessage: String = "",
    onStopSharing: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
) {
    var pickFor by remember { mutableStateOf<PairedPeer?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = pickFor
        pickFor = null
        if (uri != null && target != null) onSendFile(target, uri)
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp)
            .padding(bottom = 24.dp),
    ) {
        Spacer(Modifier.height(10.dp))
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "已配对设备",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                modifier = Modifier.weight(1f),
            )
            // 触摸区做够 34dp，之前 12sp 纯文字点不中，看起来就是「点了没反应」。
            Box(
                Modifier
                    .height(30.dp)
                    .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f), RoundedCornerShape(15.dp))
                    .clickable(onClick = onOpenDiagnostics)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "连接诊断",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.width(8.dp))
            if (peers.isNotEmpty()) {
                // 添加设备降级成右上角的小按钮，不再占一整张卡片。
                Box(
                    Modifier
                        .size(30.dp)
                        .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f), CircleShape)
                        .clickable(onClick = onAdd),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Add,
                        contentDescription = "添加设备",
                        tint = MiuixTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        // 只要还在共享就必须显示这张卡：以前按「提示文案非空」判断，
        // 提示被清空后卡片消失，用户就再也找不到停止按钮了。
        if (sharing) {
            // 原来是一整张「绿色标题 + 一条占满宽的大灰按钮」的卡，比下面的设备卡还高，
            // 在列表里像一块补丁。现在按设备卡的语言重排：左边图标、中间两行字、右边一个小停止钮。
            Card(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(42.dp)
                            .background(Color(0xFF34C759).copy(alpha = 0.14f), RoundedCornerShape(12.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Filled.Cast,
                            contentDescription = null,
                            tint = Color(0xFF34C759),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(6.dp).background(Color(0xFF34C759), CircleShape))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "正在共享本机屏幕",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                color = MiuixTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            sharingMessage.ifBlank { "对端正在观看，可随时停止" },
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Box(
                        Modifier
                            .height(30.dp)
                            .background(Color(0xFFFF453A).copy(alpha = 0.14f), RoundedCornerShape(15.dp))
                            .clickable(onClick = onStopSharing)
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "停止",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xFFFF453A),
                        )
                    }
                }
            }
        }

        if (peers.isEmpty()) {
            EmptyDevicesCard(onAdd)
        } else {
            peers.forEach { peer ->
                DeviceCard(
                    peer = peer,
                    info = infos[peer.id],
                    online = connected.contains(peer.id) || relayOnline.contains(peer.id),
                    // 没有链路时不要瞎猜成“中继”：之前这里一旦在途就回落到中继，
                    // 局域网明明连着也会显示中继，看着就像走了公网。
                    mode = linkModes[peer.id],
                    statusText = statuses[peer.id].orEmpty(),
                    p2pText = p2p[peer.id].orEmpty(),
                    transfer = transfers.lastOrNull { it.peerId == peer.id },
                    onOpen = { onOpenDetail(peer) },
                    onSendFile = {
                        pickFor = peer
                        picker.launch(arrayOf("*/*"))
                    },
                    onScreen = { onOpenScreen(peer) },
                )
                Spacer(Modifier.height(10.dp))
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            if (selfRelay) "本机中继已连接 · 跨网络在线依赖两台设备都连上中继"
            else "本机中继未连接 · 检查本机网络是否能访问中继服务器",
            fontSize = 11.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            modifier = Modifier.padding(horizontal = 6.dp),
        )
        Spacer(Modifier.height(8.dp))
    }
}

/** 链路来源小标签：连的是同一局域网还是走了公网中继。 */
@Composable
fun LinkModeBadge(mode: LinkMode, modifier: Modifier = Modifier) {
    val color = when (mode) {
        LinkMode.Relay, LinkMode.Turn -> Color(0xFFFF9F0A)
        else -> Color(0xFF34C759)
    }
    Box(
        modifier
            .background(color.copy(alpha = 0.14f), RoundedCornerShape(6.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    ) {
        Text(mode.label, fontSize = 10.sp, color = color)
    }
}

@Composable
private fun EmptyDevicesCard(onAdd: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onAdd)) {
        Column(Modifier.padding(20.dp)) {
            Box(
                Modifier
                    .size(48.dp)
                    .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f), RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Add,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
            Spacer(Modifier.height(12.dp))
            Text("还没有配对设备", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(
                "两台设备连上同一个 Wi-Fi 后点这里配对",
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
            )
        }
    }
}

@Composable
private fun DeviceCard(
    peer: PairedPeer,
    info: RemoteDeviceInfo?,
    online: Boolean,
    mode: LinkMode?,
    statusText: String = "",
    p2pText: String = "",
    transfer: FileTransferState?,
    onOpen: () -> Unit,
    onSendFile: () -> Unit,
    onScreen: () -> Unit,
) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                DeviceAvatar(online, DeviceKind.isComputer(info))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        peer.name.ifBlank { "Android 设备" },
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(online)
                        Spacer(Modifier.width(5.dp))
                        Text(
                            if (online) "在线" else "离线",
                            fontSize = 12.sp,
                            color = if (online) MiuixTheme.colorScheme.primary
                            else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.50f),
                        )
                        val subtitle = when {
                            !online -> " · " + statusText.ifBlank { "正在重连" }
                            info == null -> " · 正在同步"
                            info.network.isNotBlank() -> " · ${info.network}" + if (p2pText.isBlank()) "" else " · $p2pText"
                            else -> ""
                        }
                        Text(
                            subtitle,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                        )
                        if (mode != null) {
                            Spacer(Modifier.width(6.dp))
                            LinkModeBadge(mode)
                        }
                    }
                }
                if (info != null) {
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            "${info.battery}%",
                            fontSize = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (info.charging) MiuixTheme.colorScheme.primary
                            else MiuixTheme.colorScheme.onSurface,
                        )
                        Text(
                            if (info.charging) "充电中" else "电量",
                            fontSize = 10.sp,
                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                        )
                    }
                }
            }

            if (transfer != null && transfer.status == TransferStatus.Transferring) {
                Spacer(Modifier.height(12.dp))
                ProgressLine(transfer.progress)
                Spacer(Modifier.height(6.dp))
                Text(
                    "${if (transfer.direction.name == "Send") "发送中" else "接收中"} ${(transfer.progress * 100).toInt()}% · ${transfer.message.ifBlank { transfer.name }}",
                    fontSize = 11.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.height(14.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(0.6.dp)
                    .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionChip("发送文件", Icons.Filled.Send, enabled = online, onClick = onSendFile)
                ActionChip("屏幕控制", Icons.Filled.Smartphone, enabled = online, onClick = onScreen)
            }
        }
    }
}

@Composable
internal fun DeviceAvatar(online: Boolean, computer: Boolean = false, size: Int = 52) {
    Box {
        Box(
            Modifier
                .size(size.dp)
                .background(MiuixTheme.colorScheme.primary.copy(alpha = if (online) 0.14f else 0.07f), RoundedCornerShape(18.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (computer) Icons.Filled.Computer else Icons.Filled.Smartphone,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.primary.copy(alpha = if (online) 1f else 0.45f),
                modifier = Modifier.size((size * 0.42f).dp),
            )
        }
        if (online) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .size(13.dp)
                    .background(MiuixTheme.colorScheme.surface, CircleShape)
                    .padding(2.5.dp)
                    .background(Color(0xFF34C759), CircleShape),
            )
        }
    }
}

@Composable
private fun StatusDot(online: Boolean) {
    Box(
        Modifier
            .size(6.dp)
            .background(
                if (online) Color(0xFF34C759) else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                CircleShape,
            )
    )
}

@Composable
internal fun ActionChip(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val tint = if (enabled) MiuixTheme.colorScheme.primary
    else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.32f)
    Row(
        Modifier
            .background(
                if (enabled) MiuixTheme.colorScheme.primary.copy(alpha = 0.10f)
                else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.05f),
                RoundedCornerShape(12.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = tint, maxLines = 1)
    }
}

@Composable
internal fun ProgressLine(progress: Float) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(5.dp)
            .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.10f), RoundedCornerShape(3.dp)),
    ) {
        Box(
            Modifier
                .fillMaxWidth(progress.coerceIn(0f, 1f))
                .height(5.dp)
                .background(MiuixTheme.colorScheme.primary, RoundedCornerShape(3.dp)),
        )
    }
}