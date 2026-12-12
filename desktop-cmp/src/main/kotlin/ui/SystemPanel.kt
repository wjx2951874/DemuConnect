package ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import core.SysKeys
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 系统控制面板。
 *
 * 这里每一项都只是往控制总线发一条 JSON，没有任何一项会新开流——
 * 手机端 SystemControlManager 早就支持这些 key，桌面端只是把按钮补上。
 */
/**
 * 控制页的右区：和左导航、中间画面并列的第三块，不是弹窗，也不是画面旁边的小条。
 * 顶部两个页签自己管自己的内容，点「设备信息」这块就被换掉。
 */
@Composable
fun ControlSidebarRail(
    state: AppUiState,
    peerId: String,
    peerName: String,
    modifier: Modifier = Modifier,
) {
    var tab by remember { mutableStateOf(0) }
    Row(modifier = modifier) {
        // 和中间栏之间画一条线，不然两块白底会糊在一起。
        Box(
            modifier = Modifier.width(0.6.dp).fillMaxHeight()
                .background(MiuixTheme.colorScheme.secondaryContainer),
        )
        Column(modifier = Modifier.fillMaxHeight().padding(start = 16.dp, end = 18.dp, top = 56.dp, bottom = 16.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SideTab("控制台", tab == 0) { tab = 0 }
                SideTab("设备信息", tab == 1) { tab = 1 }
            }
            Spacer(Modifier.height(10.dp))
            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                if (tab == 0) {
                    ControlConsole(state, peerId, Modifier.fillMaxSize())
                } else {
                    DeviceInfoPanel(state, peerId, peerName, Modifier.fillMaxSize())
                }
            }
        }
    }
}

@Composable
private fun SideTab(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(9.dp))
            .background(
                if (selected) MiuixTheme.colorScheme.primary
                else MiuixTheme.colorScheme.secondaryContainer,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            text,
            style = MiuixTheme.textStyles.footnote1,
            color = if (selected) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface,
        )
    }
}

/** 控制台本体：开关、刷新率、文字注入、Wi-Fi、应用列表。 */
@Composable
private fun ControlConsole(
    state: AppUiState,
    peerId: String,
    modifier: Modifier = Modifier,
) {
    val engine = state.engine
    val sys = engine.sysStateOf(peerId)
    var text by remember { mutableStateOf("") }

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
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
            Card(insideMargin = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
                Column {
                    StepRow("亮度", sys?.brightness) { delta -> engine.brightnessStep(peerId, delta) }
                    Spacer(Modifier.height(6.dp))
                    StepRow("音量", sys?.volume) { delta -> engine.volumeStep(peerId, delta > 0) }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(text = "静音", onClick = { engine.setSys(peerId, SysKeys.VOLUME_MUTE, 1) })
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "点一次走一格，数值是手机回报的实时值",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Card(insideMargin = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
                Column {
                    Text("媒体与快捷", style = MiuixTheme.textStyles.body1)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(text = "上一首", onClick = { engine.media(peerId, "prev") })
                        TextButton(text = "播放/暂停", onClick = { engine.media(peerId, "play") })
                        TextButton(text = "下一首", onClick = { engine.media(peerId, "next") })
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(text = "返回", onClick = { engine.nav(peerId, SysKeys.NAV_BACK) })
                        TextButton(text = "主页", onClick = { engine.nav(peerId, SysKeys.NAV_HOME) })
                        TextButton(text = "最近", onClick = { engine.nav(peerId, SysKeys.NAV_RECENTS) })
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(text = "锁屏", onClick = { engine.setSys(peerId, SysKeys.LOCK, 1) })
                        TextButton(text = "手机截屏", onClick = { engine.screenshot(peerId) })
                        TextButton(text = "亮屏", onClick = { engine.setSys(peerId, SysKeys.WAKE, 1) })
                    }
                }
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
                        listOf(60, 90, 120).forEach { hz ->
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

/** 亮度/音量这种一格一格调的行：－ 数值 ＋。数值读不到就显示 --，不假装是 0。 */
@Composable
private fun StepRow(label: String, value: Int?, onStep: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MiuixTheme.textStyles.body1,
            modifier = Modifier.width(40.dp),
        )
        TextButton(text = "－", onClick = { onStep(-1) })
        Text(
            if (value == null) "--" else "$value",
            style = MiuixTheme.textStyles.body1,
            modifier = Modifier.width(52.dp),
            textAlign = TextAlign.Center,
        )
        TextButton(text = "＋", onClick = { onStep(1) })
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

/** 设备信息页：只读，来自对端自报的 INFO_RES。 */
@Composable
private fun DeviceInfoPanel(
    state: AppUiState,
    peerId: String,
    peerName: String,
    modifier: Modifier = Modifier,
) {
    val info = state.engine.infoOf(peerId)
    val rows = listOf(
        "名称" to (info?.optString("model")?.takeIf { it.isNotBlank() } ?: peerName),
        "机型" to info?.optString("deviceModel").orEmpty(),
        "品牌" to info?.optString("brand").orEmpty(),
        "系统" to (info?.optString("os")?.takeIf { it.isNotBlank() }
            ?: info?.optInt("sdk", 0)?.takeIf { it > 0 }?.let { "Android SDK $it" }.orEmpty()),
        "电量" to (info?.optInt("battery", -1)?.takeIf { it >= 0 }?.let { "$it%" } ?: ""),
        "充电" to if (info?.optBoolean("charging") == true) "是" else if (info != null) "否" else "",
        "网络" to info?.optString("network").orEmpty(),
        "IP" to info?.optString("ip").orEmpty(),
        "iroh" to (info?.optString("node").orEmpty().take(16)),
    ).filter { it.second.isNotBlank() }

    Column(modifier = modifier.verticalScroll(rememberScrollState())) {
        if (rows.isEmpty()) {
            Text(
                "还没拿到对方的设备信息，等链路握手完成后会自动刷新。",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            return@Column
        }
        Card(insideMargin = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
            Column {
                rows.forEachIndexed { index, row ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            row.first,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.width(56.dp),
                        )
                        Text(
                            row.second,
                            style = MiuixTheme.textStyles.footnote1,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (index != rows.lastIndex) {
                        Box(
                            modifier = Modifier.fillMaxWidth().height(0.6.dp)
                                .background(MiuixTheme.colorScheme.secondaryContainer),
                        )
                    }
                }
            }
        }
    }
}
