package ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import core.PeerView
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Computer
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 设备页的三栏布局：左边是设备列表，右边是选中设备的详情与操作，
 * 「远程控制」再进一层，占满整个内容区。
 */
@Composable
fun DevicesSplit(state: AppUiState, padding: PaddingValues) {
    // 默认选中第一台在线设备，少点一次。
    if (state.selectedPeerId.isBlank()) {
        state.selectedPeerId = state.peers.firstOrNull { it.online }?.id ?: state.peers.firstOrNull()?.id.orEmpty()
    }

    Row(modifier = Modifier.fillMaxSize().padding(padding)) {
        Column(
            modifier = Modifier
                .width(268.dp)
                .fillMaxHeight()
                .padding(start = 16.dp, top = 6.dp, bottom = 16.dp),
        ) {
            ThisPcMini(state)
            Spacer(Modifier.height(10.dp))
            Text(
                "设备",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(start = 6.dp, bottom = 6.dp),
            )
            Box(modifier = Modifier.weight(1f)) {
                if (state.peers.isEmpty()) {
                    EmptyCard("还没有配对设备", "手机打开 Demu 互联会自动出现在这里")
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(state.peers) { peer ->
                            PeerListItem(peer, peer.id == state.selectedPeerId) {
                                state.selectedPeerId = peer.id
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { state.showNearby = true },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text("添加设备")
            }
        }

        // 细分隔线：两栏之间不靠阴影，靠一条 1dp 的线，和 MIUI 列表分割一个观感
        Box(
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.12f)),
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .padding(start = 22.dp, end = 22.dp, top = 6.dp, bottom = 16.dp),
        ) {
            val peer = state.selectedPeer
            if (peer == null) {
                EmptyCard("选一台设备", "左边点一下设备，这里显示它的状态和操作")
            } else {
                PeerDetail(peer, state)
            }
        }
    }
}

@Composable
private fun ThisPcMini(state: AppUiState) {
    Card(insideMargin = PaddingValues(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier.size(36.dp).clip(CircleShape).background(MiuixTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = MiuixIcons.Symbol.Computer.toImageVector(),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MiuixTheme.colorScheme.onPrimaryContainer,
                )
            }
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    state.localName,
                    style = MiuixTheme.textStyles.body1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "这台电脑 · 在线",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

@Composable
private fun PeerListItem(peer: PeerView, selected: Boolean, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable { onClick() },
        insideMargin = PaddingValues(12.dp),
        colors = if (selected) {
            top.yukonga.miuix.kmp.basic.CardDefaults.defaultColors(
                color = MiuixTheme.colorScheme.primaryContainer,
            )
        } else {
            top.yukonga.miuix.kmp.basic.CardDefaults.defaultColors()
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(if (peer.online) Color(0x2234C759) else Color(0x228E8E93)),
                contentAlignment = Alignment.Center,
            ) {
                Text(peer.name.take(1), style = MiuixTheme.textStyles.body1)
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    peer.name,
                    style = MiuixTheme.textStyles.body1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    buildString {
                        append(
                            when {
                                peer.online -> "在线"
                                peer.accountOnline -> "账号在线"
                                else -> "离线"
                            }
                        )
                        if (peer.online && peer.link.isNotEmpty()) append(" · ${peer.link}")
                        if (peer.source == "account") append(" · 账号")
                    },
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                )
            }
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            peer.online -> Color(0xFF34C759)
                            peer.accountOnline -> Color(0xFFFF9F0A)
                            else -> MiuixTheme.colorScheme.disabledOnSurface
                        }
                    ),
            )
        }
    }
}

@Composable
private fun PeerDetail(peer: PeerView, state: AppUiState) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Card(insideMargin = PaddingValues(20.dp)) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(CircleShape)
                                .background(
                                    if (peer.online) MiuixTheme.colorScheme.primaryContainer
                                    else MiuixTheme.colorScheme.secondaryContainer,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                peer.name.take(1),
                                style = MiuixTheme.textStyles.title3,
                                color = if (peer.online) MiuixTheme.colorScheme.onPrimaryContainer
                                else MiuixTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(peer.name, style = MiuixTheme.textStyles.title4)
                            Text(
                                buildString {
                                    append(
                                        when {
                                            peer.online -> "在线"
                                            peer.accountOnline -> "账号在线"
                                            else -> "离线"
                                        }
                                    )
                                    if (peer.link.isNotEmpty()) append(" · ${peer.link}")
                                },
                                style = MiuixTheme.textStyles.footnote1,
                                color = when {
                                    peer.online -> Color(0xFF34C759)
                                    peer.accountOnline -> Color(0xFFFF9F0A)
                                    else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
                                },
                            )
                        }
                        if (peer.battery >= 0) {
                            Column(horizontalAlignment = Alignment.End) {
                                Text("${peer.battery}%", style = MiuixTheme.textStyles.title4)
                                Text(
                                    if (peer.charging) "充电中" else "电池",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    InfoLine("设备 ID", peer.id)
                    InfoLine("地址", peer.ip.ifBlank { "—" })
                    InfoLine("来源", if (peer.source == "account") "账号同步" else "本机配对")
                    if (peer.model.isNotBlank()) InfoLine("型号", peer.model, last = true)
                    val report = state.engine.dialReport[peer.id]
                    if (!peer.online && !report.isNullOrBlank()) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "最近一次连接：$report",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }

        item {
            Card(insideMargin = PaddingValues(16.dp)) {
                Column {
                    Button(
                        onClick = {
                            if (peer.online) state.startScreen(peer) else state.tryWake(peer.id)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColorsPrimary(),
                        enabled = peer.online || peer.accountOnline,
                    ) {
                        Text(
                            when {
                                peer.online -> "远程控制这台手机"
                                peer.accountOnline -> "账号在线，点击尝试连接"
                                else -> "设备离线，无法控制"
                            }
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TextButton(
                            text = "重新连接",
                            onClick = { state.tryWake(peer.id) },
                        )
                        TextButton(
                            text = "同步到账号",
                            onClick = { state.syncSelected() },
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            text = "忘记设备",
                            onClick = {
                                state.engine.forgetPeer(peer.id)
                                state.selectedPeerId = ""
                                state.bump()
                            },
                        )
                    }
                }
            }
        }

        if (peer.online && peer.link.startsWith("iroh")) {
            item {
                Card(insideMargin = PaddingValues(16.dp)) {
                    Column {
                        Text("当前走跨网链路", style = MiuixTheme.textStyles.body1)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "画面通道目前只支持局域网。跨网控制需要 iroh 多通道，还没接。",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoLine(title: String, value: String, last: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            style = MiuixTheme.textStyles.body1,
            modifier = Modifier.weight(1f),
        )
        Text(
            value,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (!last) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.08f)),
        )
    }
}