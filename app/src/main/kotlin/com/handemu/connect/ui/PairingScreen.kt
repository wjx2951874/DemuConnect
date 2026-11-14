package com.handemu.connect.ui

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.handemu.connect.pairing.PairPhase
import com.handemu.connect.pairing.PairingManager
import com.handemu.connect.pairing.PairingUiState
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.runtime.collectAsState
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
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

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        TextButton(text = "‹ 返回", onClick = onBack)

        SmallTitle("本机")
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    manager.loadPeers().size.let { "已配对 $it 台设备" },
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "两台设备都打开 Demu 互联，连接同一个 Wi-Fi 后会自动出现在附近。",
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.58f),
                )
            }
        }

        PairingStatus(state, manager)
        Spacer(Modifier.height(4.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallTitle("附近设备", Modifier.weight(1f))
            TextButton(
                text = "刷新",
                onClick = { manager.refresh() },
            )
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
                        "确认另一台设备已打开配对页，并允许局域网访问。不会自动连接，也不会读取通讯录。",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    )
                }
            }
        } else {
            state.nearby.forEach { peer ->
                Card(Modifier.fillMaxWidth()) {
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
                                if (connected.contains(peer.id)) {
                                    "已连接 · 信任设备"
                                } else {
                                    "${peer.ip}:${if (peer.port6 > 0) peer.port6 else peer.port}"
                                },
                                fontSize = 11.sp,
                                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            )
                        }
                        Button(
                            onClick = { manager.requestPair(peer) },
                            enabled = state.phase == PairPhase.Idle ||
                                state.phase == PairPhase.Error ||
                                state.phase == PairPhase.Success,
                        ) {
                            Text("配对")
                        }
                    }
                }
            }
        }

        if (state.phase == PairPhase.Confirm || state.phase == PairPhase.Waiting) {
            Spacer(Modifier.height(12.dp))
            SmallTitle("确认码")
            Card(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.fillMaxWidth().padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        state.code,
                        fontSize = 42.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 8.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (state.phase == PairPhase.Waiting) {
                            "等待对方确认…"
                        } else {
                            "请确认对方屏幕上显示相同的 6 位数字"
                        },
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.58f),
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = { manager.confirm() },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = state.phase == PairPhase.Confirm,
                    ) {
                        Icon(Icons.Filled.Check, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("双方已确认")
                    }
                    TextButton(
                        text = "取消",
                        onClick = { manager.cancel() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        if (state.phase == PairPhase.Success) {
            Spacer(Modifier.height(12.dp))
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(20.dp)) {
                    Text("配对完成", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "${state.paired?.name ?: state.peerName} 已加入设备列表。",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.58f),
                    )
                    Spacer(Modifier.height(14.dp))
                    Button(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                        Text("返回设备列表")
                    }
                }
            }
        }
    }
}

@Composable
private fun PairingStatus(state: PairingUiState, manager: PairingManager) {
    when (state.phase) {
        PairPhase.Connecting -> {
            Card(Modifier.fillMaxWidth()) {
                Text(
                    "正在连接 ${state.peerName}…",
                    Modifier.padding(16.dp),
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.primary,
                )
            }
        }
        PairPhase.Error -> {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        state.message.ifBlank { "配对失败" },
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.error,
                    )
                    Spacer(Modifier.height(8.dp))
                    TextButton(text = "重试", onClick = { manager.cancel() })
                }
            }
        }
        else -> Unit
    }
}
