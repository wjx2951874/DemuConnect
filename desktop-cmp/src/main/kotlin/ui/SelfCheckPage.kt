package ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import core.CheckItem
import core.CheckLevel
import core.SelfCheck
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.foundation.background
import kotlin.concurrent.thread

/**
 * 通道自检页。
 *
 * 目的：连接不正常时不用猜。这里对每条通道真的发一次请求，把「通 / 不通 / 为什么」摆出来，
 * 用户截个图就能定位问题（IPv6 有没有、路由器防火墙、UDP 被挡、中继挂没挂）。
 */
@Composable
fun SelfCheckPage(state: AppUiState) {
    var items by remember { mutableStateOf(listOf<CheckItem>()) }
    var running by remember { mutableStateOf(false) }

    fun start() {
        if (running) return
        running = true
        items = emptyList()
        thread(isDaemon = true, name = "self-check") {
            SelfCheck.run(state.engine, state.account) { item ->
                items = items + item
            }
            running = false
        }
    }

    // 进页面就自动跑一次：多数人不会主动点按钮
    remember(Unit) { start(); 0 }

    Column(
        modifier = Modifier
            .widthIn(max = 760.dp)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(insideMargin = PaddingValues(16.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("通道自检", style = MiuixTheme.textStyles.title4)
                Text(
                    "逐条真连一次：账号服务、iroh 内核与中转、自建 TCP 中继、局域网发现，" +
                        "以及每台设备的 IPv6 / 局域网直连。",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        text = if (running) "自检中…" else "重新自检",
                        onClick = { start() },
                    )
                    Spacer(Modifier.width(10.dp))
                    if (items.isNotEmpty()) {
                        val pass = items.count { it.level == CheckLevel.PASS }
                        val fail = items.count { it.level == CheckLevel.FAIL }
                        Text(
                            "$pass 项通过 · $fail 项失败",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }

        if (items.isEmpty() && running) {
            Card(insideMargin = PaddingValues(16.dp)) {
                Text("正在逐条检测…", style = MiuixTheme.textStyles.body2)
            }
        }

        items.forEach { item ->
            Card(insideMargin = PaddingValues(14.dp)) {
                Row(verticalAlignment = Alignment.Top) {
                    // 状态点：绿=通过，黄=警告，红=失败，灰=跳过
                    val color = when (item.level) {
                        CheckLevel.PASS -> Color(0xFF34A853)
                        CheckLevel.WARN -> Color(0xFFF9A825)
                        CheckLevel.FAIL -> Color(0xFFE53935)
                        CheckLevel.SKIP -> Color(0xFF9E9E9E)
                    }
                    Spacer(
                        Modifier
                            .padding(top = 5.dp)
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(color),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                item.name,
                                style = MiuixTheme.textStyles.body1,
                                fontWeight = FontWeight.Medium,
                            )
                            if (item.ms > 0) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "${item.ms}ms",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        }
                        Text(
                            item.detail,
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
    }
}
