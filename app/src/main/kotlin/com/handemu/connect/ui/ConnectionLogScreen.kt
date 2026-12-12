package com.handemu.connect.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.handemu.connect.history.ConnectionLog
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 互联记录页：只读本机文件，按天分组、按时间倒序。
 * 这里是「自己看的账本」，所以不做编辑、不上传，也没有清空以外的操作。
 */
@Composable
fun ConnectionLogScreen(onBack: () -> Unit) {
    // 每次进页面重读一次，避免停留在旧快照。
    var reloadTick by remember { mutableIntStateOf(0) }
    val entries = remember(reloadTick) { ConnectionLog.all().sortedByDescending { it.at } }
    // 分组在组合前算好，避免在 LazyColumn 的 item 里改外部状态。
    val rows = remember(entries) {
        var day = ""
        entries.map { entry ->
            val label = ConnectionLog.dayLabel(entry.at)
            val header = if (label != day) label.also { day = it } else null
            header to entry
        }
    }

    Column(Modifier.fillMaxSize()) {
        if (entries.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "还没有记录。连上一台设备后，谁在什么时候连过、传过什么，都会记在这里。",
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    modifier = Modifier.padding(horizontal = 40.dp),
                )
            }
            return@Column
        }

        LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(rows) { (day, entry) ->
                if (day != null) {
                    Text(
                        day,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.5f),
                        modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 2.dp),
                    )
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(MiuixTheme.colorScheme.surfaceContainer, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        ConnectionLog.timeLabel(entry.at),
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                entry.peerName.ifBlank { "未知设备" },
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                entry.kind.label,
                                fontSize = 11.sp,
                                color = MiuixTheme.colorScheme.primary.copy(alpha = 0.8f),
                            )
                        }
                        if (entry.detail.isNotBlank()) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                entry.detail,
                                fontSize = 12.sp,
                                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                            )
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(20.dp)) }
        }
    }
}