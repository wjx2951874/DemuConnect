package ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import core.FlowKind
import core.FlowMessage
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 消息页：同账号设备同步过来的短信、应用通知，以及自己发的文本。
 * 正文都是本机解密后的内容，服务器上只有密文。
 */
fun LazyListScope.messagesPage(state: AppUiState) {
    val center = state.messages

    item {
        StatusCard(state)
    }

    if (!state.loggedIn) {
        item {
            EmptyCard("登录后开启消息同步", "消息走账号的端到端加密通道，服务器只看到密文")
        }
        return
    }

    item { Composer(state) }

    item {
        Text(
            "最近消息",
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(start = 6.dp, top = 4.dp),
        )
    }

    if (center.messages.isEmpty()) {
        item { EmptyCard("还没有消息", "手机上的短信和应用通知会自动同步到这里") }
    } else {
        items(center.messages) { message -> MessageRow(message) }
    }
}

@androidx.compose.runtime.Composable
private fun StatusCard(state: AppUiState) {
    val center = state.messages
    Card(insideMargin = PaddingValues(16.dp)) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .height(8.dp)
                        .width(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(if (center.keyReady) Color(0xFF34C759) else Color(0xFFFF9F0A)),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    center.connection,
                    style = MiuixTheme.textStyles.body1,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                buildString {
                    append("${center.deviceCount} 台设备在同步")
                    if (center.lastSyncAt > 0) {
                        val ago = (System.currentTimeMillis() - center.lastSyncAt) / 1000
                        append(" · ")
                        append(if (ago < 5) "刚刚同步" else "${ago} 秒前同步")
                    }
                },
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            if (center.lastError.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    center.lastError,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.primary,
                )
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun Composer(state: AppUiState) {
    var text by remember { mutableStateOf("") }
    Card(insideMargin = PaddingValues(14.dp)) {
        Column {
            TextField(
                value = text,
                onValueChange = { text = it },
                label = "发一条消息到同账号设备",
                singleLine = false,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                TextButton(
                    text = "刷新",
                    onClick = { state.messages.refresh() },
                )
                Button(
                    onClick = {
                        val content = text.trim()
                        if (content.isNotEmpty() && state.messages.sendText(content)) text = ""
                    },
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) {
                    Text("发送")
                }
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun MessageRow(message: FlowMessage) {
    val (label, tint) = when (message.kind) {
        FlowKind.SMS -> "短信" to Color(0xFF34C759)
        FlowKind.APP_NOTIFICATION -> "通知" to Color(0xFF0A84FF)
        FlowKind.CLIPBOARD -> "剪贴板" to Color(0xFF8E8E93)
        FlowKind.USER_TEXT -> "文本" to Color(0xFFFF9F0A)
        FlowKind.IMAGE -> "图片" to Color(0xFFAF52DE)
    }
    Card(insideMargin = PaddingValues(16.dp)) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    message.title.ifBlank { label },
                    style = MiuixTheme.textStyles.body1,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    label,
                    style = MiuixTheme.textStyles.footnote2,
                    color = tint,
                )
            }
            // 图片：先用随消息带来的缩略图顶上，原图走点对点补，不等它。
            val picture = if (message.kind == FlowKind.IMAGE && message.thumb.isNotBlank()) {
                remember<androidx.compose.ui.graphics.ImageBitmap?>(message.id) {
                    runCatching {
                        org.jetbrains.skia.Image
                            .makeFromEncoded(java.util.Base64.getDecoder().decode(message.thumb))
                            .toComposeImageBitmap()
                    }.getOrNull()
                }
            } else {
                null
            }
            if (picture != null) {
                Spacer(Modifier.height(8.dp))
                androidx.compose.foundation.Image(
                    bitmap = picture,
                    contentDescription = message.title,
                    contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp)
                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)),
                )
            }
            if (message.body.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    message.body,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 6,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                buildString {
                    append(message.sourceName.ifBlank { "未知设备" })
                    if (message.own) append("（这台电脑）")
                    append(" · ")
                    append(clock(message.occurredAt))
                },
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

internal fun clock(at: Long): String {
    if (at <= 0) return "—"
    val calendar = java.util.Calendar.getInstance().apply { timeInMillis = at }
    val now = java.util.Calendar.getInstance()
    val sameDay = calendar.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR) &&
        calendar.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR)
    return if (sameDay) {
        "%02d:%02d".format(calendar.get(java.util.Calendar.HOUR_OF_DAY), calendar.get(java.util.Calendar.MINUTE))
    } else {
        "%d月%d日 %02d:%02d".format(
            calendar.get(java.util.Calendar.MONTH) + 1,
            calendar.get(java.util.Calendar.DAY_OF_MONTH),
            calendar.get(java.util.Calendar.HOUR_OF_DAY),
            calendar.get(java.util.Calendar.MINUTE),
        )
    }
}