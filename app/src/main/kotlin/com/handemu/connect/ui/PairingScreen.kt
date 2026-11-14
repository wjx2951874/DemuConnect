package com.handemu.connect.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.handemu.connect.pairing.DiscoveredPeer
import com.handemu.connect.pairing.PairPhase
import com.handemu.connect.pairing.PairingManager
import com.handemu.connect.pairing.PairingUiState
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun PairingScreen(
    manager: PairingManager,
    onBack: () -> Unit,
) {
    val state by manager.state.collectAsState()
    val connected by manager.connected.collectAsState()
    var selectedPeer by remember { mutableStateOf<DiscoveredPeer?>(null) }
    var dialogVisible by remember { mutableStateOf(false) }

    // 对方发起配对时也要自动弹确认窗，而不是只在列表下面追加一块内容。
    LaunchedEffect(state.phase) {
        if (state.phase != PairPhase.Idle) dialogVisible = true
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Spacer(Modifier.height(8.dp))

        SmallTitle("添加设备")
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    "两台设备都停在这一页",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.height(5.dp))
                Text(
                    "连接同一个 Wi-Fi 后会自动出现在附近；配对完成后会记住对方，之后靠近自动重连。",
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.58f),
                )
            }
        }

        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallTitle("附近设备", Modifier.weight(1f))
            IconButton(
                onClick = { manager.refresh() },
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    Icons.Filled.Refresh,
                    contentDescription = "刷新附近设备",
                    tint = MiuixTheme.colorScheme.primary,
                    modifier = Modifier.size(21.dp),
                )
            }
        }

        if (state.nearby.isEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Filled.Refresh,
                            null,
                            tint = MiuixTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("正在查找附近设备", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "确认另一台设备也停在这一页，并允许本地网络访问。",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    )
                }
            }
        } else {
            state.nearby.forEach { peer ->
                Card(
                    Modifier
                        .fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            if (state.phase == PairPhase.Idle ||
                                state.phase == PairPhase.Error ||
                                state.phase == PairPhase.Success
                            ) {
                                manager.cancel()
                                selectedPeer = peer
                                dialogVisible = true
                            }
                        },
                ) {
                    Row(
                        Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Filled.Devices,
                            null,
                            tint = MiuixTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                peer.name.ifBlank { "Android 设备" },
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                if (connected.contains(peer.id)) "已连接 · 信任设备" else "可配对",
                                fontSize = 11.sp,
                                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            )
                        }
                        TextButton(
                            text = if (connected.contains(peer.id)) "已连接" else "配对",
                            onClick = {
                                if (state.phase == PairPhase.Idle ||
                                    state.phase == PairPhase.Error ||
                                    state.phase == PairPhase.Success
                                ) {
                                    manager.cancel()
                                    selectedPeer = peer
                                    dialogVisible = true
                                }
                            },
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
    }

    if (dialogVisible) {
        PairingDialog(
            state = state,
            peer = selectedPeer,
            connectedName = state.paired?.name ?: state.peerName,
            onDismiss = {
                if (state.phase == PairPhase.Confirm || state.phase == PairPhase.Waiting) {
                    manager.cancel()
                }
                dialogVisible = false
                selectedPeer = null
            },
            onStart = {
                selectedPeer?.let { manager.requestPair(it) }
            },
            onConfirm = { manager.confirm() },
            onRetry = {
                val peer = selectedPeer
                if (peer != null) manager.requestPair(peer) else manager.cancel()
            },
            onDone = {
                dialogVisible = false
                selectedPeer = null
                onBack()
            },
        )
    }
}

@Composable
private fun PairingDialog(
    state: PairingUiState,
    peer: DiscoveredPeer?,
    connectedName: String,
    onDismiss: () -> Unit,
    onStart: () -> Unit,
    onConfirm: () -> Unit,
    onRetry: () -> Unit,
    onDone: () -> Unit,
) {
    val name = peer?.name ?: state.peerName.ifBlank { connectedName.ifBlank { "这台设备" } }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.42f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Card(
                Modifier
                    .padding(horizontal = 28.dp)
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {},
            ) {
                Column(
                    Modifier.padding(horizontal = 24.dp, vertical = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    when (state.phase) {
                        PairPhase.Idle -> {
                            Text("配对设备", fontSize = 18.sp, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "与「$name」配对？两台设备会显示同一个 6 位确认码。",
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(18.dp))
                            Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) {
                                Text("开始配对")
                            }
                            TextButton(text = "取消", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
                        }

                        PairPhase.Connecting -> {
                            Text("正在连接", fontSize = 18.sp, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "正在和「$name」建立加密通道…",
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(16.dp))
                            TextButton(text = "取消", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
                        }

                        PairPhase.Confirm -> {
                            Text("确认配对", fontSize = 18.sp, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "与「$name」",
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
                            )
                            Spacer(Modifier.height(14.dp))
                            Text(
                                state.code,
                                fontSize = 40.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 7.sp,
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "两台设备显示相同数字才确认",
                                fontSize = 12.sp,
                                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(18.dp))
                            Button(onClick = onConfirm, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Filled.Check, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("确认配对")
                            }
                            TextButton(text = "取消", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
                        }

                        PairPhase.Waiting -> {
                            Text("等待对方确认", fontSize = 18.sp, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(14.dp))
                            Text(
                                state.code,
                                fontSize = 40.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 7.sp,
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "已在这台设备确认，请在另一台设备点“确认配对”",
                                fontSize = 12.sp,
                                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(16.dp))
                            TextButton(text = "取消", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
                        }

                        PairPhase.Error -> {
                            Text("配对失败", fontSize = 18.sp, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(10.dp))
                            Text(
                                state.message.ifBlank { "无法连接对方，请重试" },
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.error,
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(18.dp))
                            if (peer != null) {
                                Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) {
                                    Text("重试")
                                }
                            }
                            TextButton(text = "关闭", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
                        }

                        PairPhase.Success -> {
                            Text("配对完成", fontSize = 18.sp, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "「$connectedName」已加入设备列表，之后靠近会自动重连。",
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(18.dp))
                            Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) {
                                Text("完成")
                            }
                        }
                    }
                }
            }
        }
    }
}
