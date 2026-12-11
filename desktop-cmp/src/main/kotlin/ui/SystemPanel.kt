package ui

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import core.SysKeys
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * 系统控制面板。
 *
 * 这里每一项都只是往控制总线发一条 JSON，没有任何一项会新开流——
 * 手机端 SystemControlManager 早就支持这些 key，桌面端只是把按钮补上。
 */
@Composable
fun SystemPanel(state: AppUiState, peerId: String, peerName: String) {
    val engine = state.engine
    val sys = engine.sysStateOf(peerId)
    var text by remember { mutableStateOf("") }

    WindowDialog(
        show = state.showSystemPanel,
        title = "系统控制",
        summary = "$peerName · 下滑看刷新率、文字、Wi-Fi",
        onDismissRequest = { state.showSystemPanel = false },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 300.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                "亮度 ${sys?.brightness ?: "--"}/255 · 音量 ${sys?.volume ?: "--"}/${sys?.volumeMax ?: "--"}" +
                    (sys?.refreshRate?.let { " · ${it}Hz" } ?: ""),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            if (engine.sysMessage.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    engine.sysMessage,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }

            Spacer(Modifier.height(10.dp))
            Card(insideMargin = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
                Column {
                    SysSwitch("勿扰模式", null, sys?.dnd) {
                        engine.setSwitch(peerId, SysKeys.DND, it)
                    }
                    SysSwitch("自动旋转", null, sys?.autoRotate) {
                        engine.setSwitch(peerId, SysKeys.ROTATE, it)
                    }
                    SysSwitch("Wi-Fi", null, sys?.wifi) {
                        engine.setSwitch(peerId, SysKeys.WIFI, it)
                    }
                    SysSwitch("蓝牙", null, sys?.bluetooth) {
                        engine.setSwitch(peerId, SysKeys.BLUETOOTH, it)
                    }
                    SysSwitch("飞行模式", null, sys?.airplane, last = true) {
                        engine.setSwitch(peerId, SysKeys.AIRPLANE, it)
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Card(insideMargin = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
                Column {
                    Text("刷新率", style = MiuixTheme.textStyles.body1)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(60, 90, 120, 144).forEach { hz ->
                            TextButton(
                                text = if (sys?.refreshRate == hz) "$hz Hz ✓" else "$hz Hz",
                                onClick = { engine.setRefreshRate(peerId, hz) },
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "部分机型要同时锁住最低刷新率才生效，点了没变化就是没放权限。",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            Card(insideMargin = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
                Column {
                    TextField(
                        value = text,
                        onValueChange = { text = it },
                        label = "向手机当前输入框发送文字",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(text = "发送", onClick = {
                            engine.sendTextToPhone(peerId, text)
                            text = ""
                        })
                        Text(
                            "只支持英文和数字，中文请用剪贴板",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Card(insideMargin = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(text = "扫描 Wi-Fi", onClick = { engine.scanWifi(peerId) })
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (engine.wifiList.isEmpty()) "点一下读手机附近的网络" else "对方已保存的会标「已存」",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    if (engine.wifiList.isNotEmpty()) {
                        Column {
                            engine.wifiList.take(8).forEach { net ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(net.ssid, style = MiuixTheme.textStyles.footnote1, modifier = Modifier.weight(1f))
                                    if (net.secured) Tag("加密")
                                    if (net.saved) {
                                        Spacer(Modifier.width(6.dp))
                                        Tag("已存")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Card(insideMargin = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(text = "读取应用", onClick = { engine.listApps(peerId) })
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (engine.appList.isEmpty()) "列第三方应用，最多 80 个" else "共 ${engine.appList.size} 个",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    if (engine.appList.isNotEmpty()) {
                        Column {
                            engine.appList.take(10).forEach { pkg ->
                                Text(
                                    pkg,
                                    style = MiuixTheme.textStyles.footnote1,
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SysSwitch(
    title: String,
    summary: String?,
    checked: Boolean?,
    last: Boolean = false,
    onChange: (Boolean) -> Unit,
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MiuixTheme.textStyles.body1)
                val line = summary ?: if (checked == null) "这台机不支持或没授权" else null
                if (line != null) {
                    Text(
                        line,
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = checked ?: false, onCheckedChange = { if (checked != null) onChange(it) })
        }
        if (!last) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 14.dp)
                    .height(0.6.dp)
                    .background(MiuixTheme.colorScheme.secondaryContainer),
            )
        }
    }
}

/** 小标签，用于「加密」「已存」。 */
@Composable
private fun Tag(text: String) {
    Box(
        modifier = Modifier
            .background(MiuixTheme.colorScheme.secondaryContainer, shape = androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(text, style = MiuixTheme.textStyles.footnote2)
    }
}