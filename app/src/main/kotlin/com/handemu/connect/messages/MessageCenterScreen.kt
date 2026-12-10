package com.handemu.connect.messages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 悬浮胶囊（约 56dp）+ 离底 28dp + 呼吸间隙：内容层必须让出的底部高度。 */
private val NavBarReserved = 92.dp

private enum class MessageFilter(val label: String) {
    ALL("全部"), SMS("短信"), NOTIFICATION("通知"), CLIPBOARD("剪贴板")
}

/** 群聊式消息流：一行一条，图标带设备角标，自己的内容靠右。 */
@Composable
fun MessageCenterScreen(
    messages: List<FlowMessage>,
    state: MessageCenterState,
    onLogin: () -> Unit,
    onSend: (String) -> Unit,
    onRefresh: () -> Unit,
) {
    val scrollScope = rememberCoroutineScope()
    val context = LocalContext.current
    val copyText: (String) -> Unit = { text -> copyToClipboard(context, text) }
    var filter by remember { mutableStateOf(MessageFilter.ALL) }
    var draft by remember { mutableStateOf("") }
    val filtered = remember(messages, filter) {
        val base = messages.filter {
            when (filter) {
                MessageFilter.ALL -> true
                MessageFilter.SMS -> it.kind == FlowKind.SMS
                MessageFilter.NOTIFICATION -> it.kind == FlowKind.APP_NOTIFICATION
                MessageFilter.CLIPBOARD -> it.kind == FlowKind.CLIPBOARD
            }
        }
        // 剪贴板是“当前剪贴板是什么”，不是聊天记录：全部里只占一行，翻历史去剪贴板页签。
        if (filter == MessageFilter.ALL) {
            val latest = base.lastOrNull { it.kind == FlowKind.CLIPBOARD }
            base.filter { it.kind != FlowKind.CLIPBOARD || it.id == latest?.id }
        } else base
    }
    val listState = rememberLazyListState()
    val nearBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= info.totalItemsCount - 3
        }
    }
    var unseen by remember { mutableIntStateOf(0) }
    LaunchedEffect(filtered.size) {
        if (filtered.isEmpty()) return@LaunchedEffect
        if (nearBottom) {
            listState.scrollToLatest(animate = true)
            unseen = 0
        } else unseen++
    }
    LaunchedEffect(filter) {
        listState.scrollToLatest(animate = false)
        unseen = 0
    }

    // 底部胶囊是覆盖在内容之上的兄弟节点（AppShell），页面必须自己让出高度，
    // 否则输入框会被“消息/设备/设置”胶囊压住。
    Column(Modifier.fillMaxSize().padding(bottom = NavBarReserved)) {
        if (!state.loggedIn || state.authStale || state.needsKey || state.pending > 0 || state.error.isNotBlank()) {
            StatusLine(state, onLogin, onRefresh)
        }
        FilterRow(filter) { filter = it }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (!state.loggedIn || filtered.isEmpty()) {
                EmptyState(state, onLogin)
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    itemsIndexed(filtered, key = { _, item -> item.id }) { index, item ->
                        val previous = filtered.getOrNull(index - 1)
                        if (previous == null || !isSameDay(previous.occurredAt, item.occurredAt)) {
                            DateDivider(item.occurredAt)
                        }
                        when {
                            item.kind == FlowKind.CLIPBOARD -> ClipboardLine(item, copyText)
                            item.kind == FlowKind.USER_TEXT && item.own -> OwnBubble(item, copyText)
                            else -> MessageRow(item, copyText)
                        }
                    }
                }
                if (unseen > 0 && !nearBottom) {
                    Box(
                        Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(MiuixTheme.colorScheme.surfaceContainer)
                            .clickable {
                                scrollScope.launch { listState.scrollToLatest(animate = true) }
                                unseen = 0
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text("$unseen 条新消息", fontSize = 12.sp, color = MiuixTheme.colorScheme.primary)
                    }
                }
            }
        }
        if (state.loggedIn && !state.authStale) Composer(draft, state.needsKey, onChange = { draft = it }) {
            if (draft.isNotBlank()) {
                onSend(draft)
                draft = ""
                scrollScope.launch { listState.scrollToLatest(animate = true) }
            }
        }
    }
}

@Composable
private fun StatusLine(state: MessageCenterState, onLogin: () -> Unit, onRefresh: () -> Unit) {
    val stale = state.authStale
    val text = when {
        stale -> "本机凭证已被云端作废（账户正常）· 点此重新登录"
        state.error.isNotBlank() -> state.error
        !state.loggedIn -> "登录后开启设备消息群聊"
        state.needsKey -> "等待另一台已授权设备上线交换密钥"
        else -> "${state.connection} · ${state.pending} 条待发送"
    }
    Row(
        Modifier.fillMaxWidth().clickable { if (state.loggedIn && !stale) onRefresh() else onLogin() }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(6.dp).background(
                when {
                    !state.loggedIn || state.authStale || state.error.isNotBlank() -> Color(0xFFFF9F0A)
                    state.needsKey -> Color(0xFFFF9F0A)
                    else -> Color(0xFF34C759)
                }, CircleShape,
            ),
        )
        Spacer(Modifier.width(8.dp))
        Text(text, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f))
    }
}

@Composable
private fun FilterRow(selected: MessageFilter, onSelect: (MessageFilter) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        MessageFilter.entries.forEach { item ->
            val active = item == selected
            Box(
                Modifier.clip(RoundedCornerShape(9.dp))
                    .background(if (active) MiuixTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent)
                    .clickable { onSelect(item) }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    item.label, fontSize = 11.5.sp,
                    color = if (active) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
private fun EmptyState(state: MessageCenterState, onLogin: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(36.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Filled.Notifications, null, Modifier.size(34.dp),
            tint = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.22f))
        Spacer(Modifier.height(14.dp))
        Text(if (!state.loggedIn) "把每台设备装进同一个群聊" else "还没有消息", fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(7.dp))
        Text(
            if (!state.loggedIn) "登录后，各设备的短信、通知和剪贴板会按时间汇总到这里。"
            else "新短信和通知会自动出现，也可以在下方发送文字。",
            fontSize = 12.sp, lineHeight = 19.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
        )
        if (!state.loggedIn) {
            Spacer(Modifier.height(16.dp))
            Button(onClick = onLogin) { Text("登录 Demu 账户") }
        }
    }
}

@Composable
private fun DateDivider(timestamp: Long) {
    Box(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp), contentAlignment = Alignment.Center) {
        Text(
            SimpleDateFormat("M月d日 EEE", Locale.CHINA).format(Date(timestamp)),
            fontSize = 10.5.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        )
    }
}

/** 剪贴板：一行细字条，不占聊天消息的高度。 */
@Composable
private fun ClipboardLine(item: FlowMessage, onCopy: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .background(MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.5f))
            .clickable { if (item.body.isNotBlank()) onCopy(item.body) }
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Filled.ContentPaste, null, Modifier.size(11.dp),
            tint = MiuixTheme.colorScheme.primary.copy(alpha = 0.75f),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            item.body, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f), color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            "${item.sourceName.ifBlank { "未知设备" }} · ${formatTime(item.occurredAt)}",
            fontSize = 9.5.sp, maxLines = 1,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f),
        )
    }
}

/** 一条消息：左图标（带设备角标）+ 名称行 + 正文，像群聊里别人发的消息。 */
@Composable
private fun MessageRow(item: FlowMessage, onCopy: (String) -> Unit) {
    val clipboard = item.kind == FlowKind.CLIPBOARD
    Row(
        Modifier.fillMaxWidth().clickable { if (item.body.isNotBlank()) onCopy(item.body) }
            .padding(vertical = if (clipboard) 3.dp else 7.dp),
        verticalAlignment = Alignment.Top,
    ) {
        SourceIcon(item)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    appLabel(item), fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "· ${item.sourceName.ifBlank { "未知设备" }}", fontSize = 10.5.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                )
                Spacer(Modifier.weight(1f))
                Text(formatTime(item.occurredAt), fontSize = 10.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.32f))
            }
            Spacer(Modifier.height(3.dp))
            if (clipboard) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.ContentPaste, null, Modifier.size(12.dp),
                        tint = MiuixTheme.colorScheme.primary.copy(alpha = 0.7f))
                    Spacer(Modifier.width(4.dp))
                    Text(item.body, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f))
                }
            } else {
                Text(
                    item.body.ifBlank { item.title }, fontSize = 14.sp, lineHeight = 20.sp,
                    maxLines = if (item.kind == FlowKind.SMS) 6 else 4, overflow = TextOverflow.Ellipsis,
                    color = MiuixTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

/** 自己发出的文字：右侧气泡。 */
@Composable
private fun OwnBubble(item: FlowMessage, onCopy: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), horizontalArrangement = Arrangement.End) {
        Box(
            Modifier.widthIn(max = 280.dp)
                .clip(RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp))
                .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.14f))
                .clickable { onCopy(item.body) }
                .padding(horizontal = 13.dp, vertical = 9.dp),
        ) {
            Column {
                Text(item.body, fontSize = 14.sp, lineHeight = 20.sp)
                Spacer(Modifier.height(3.dp))
                Text(formatTime(item.occurredAt), Modifier.align(Alignment.End), fontSize = 9.5.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.4f))
            }
        }
    }
}

@Composable
private fun SourceIcon(item: FlowMessage) {
    val context = LocalContext.current
    val bitmap = remember(item.appPackage, item.icon, item.kind) { iconBitmap(context, item) }
    Box(Modifier.size(40.dp)) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(11.dp))
                .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                val fallback: ImageVector = when (item.kind) {
                    FlowKind.SMS -> Icons.Filled.Sms
                    FlowKind.CLIPBOARD -> Icons.Filled.ContentPaste
                    else -> Icons.Filled.Notifications
                }
                Icon(fallback, null, Modifier.size(20.dp), tint = MiuixTheme.colorScheme.primary.copy(alpha = 0.85f))
            }
        }
        // 设备角标：一眼看出这条是哪个设备来的。
        Box(
            Modifier.align(Alignment.BottomEnd).size(15.dp)
                .background(MiuixTheme.colorScheme.surface, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(13.dp).background(deviceColor(item.sourceDeviceId), CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Smartphone, item.sourceName, Modifier.size(8.dp), tint = Color.White)
            }
        }
    }
}

private fun iconBitmap(context: Context, item: FlowMessage): androidx.compose.ui.graphics.ImageBitmap? {
    // 优先用来源设备随消息发来的图标，其次是本机已安装应用的真实图标。
    AppIcons.decode(item.icon)?.let { return it.asImageBitmap() }
    AppIcons.bitmap(context, item.appPackage, 96)?.let { return it.asImageBitmap() }
    return null
}

private fun appLabel(item: FlowMessage): String = when (item.kind) {
    FlowKind.SMS -> item.address.ifBlank { "短信" }
    FlowKind.APP_NOTIFICATION -> item.title.ifBlank { "应用通知" }
    FlowKind.CLIPBOARD -> "剪贴板"
    FlowKind.USER_TEXT -> item.sourceName.ifBlank { "设备" }
}

private val devicePalette = listOf(
    Color(0xFF3B82F6), Color(0xFF22C55E), Color(0xFFF59E0B),
    Color(0xFFEF4444), Color(0xFF8B5CF6), Color(0xFF06B6D4),
)

private fun deviceColor(deviceId: String): Color {
    if (deviceId.isBlank()) return devicePalette.first()
    return devicePalette[(deviceId.hashCode() and 0x7FFFFFFF) % devicePalette.size]
}

@Composable
private fun Composer(draft: String, needsKey: Boolean, onChange: (String) -> Unit, onSend: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        TextField(
            value = draft,
            onValueChange = onChange,
            modifier = Modifier.weight(1f),
            label = if (needsKey) "等待加密授权" else "发到同账户设备",
            enabled = !needsKey,
            singleLine = false,
        )
        Spacer(Modifier.width(6.dp))
        IconButton(onClick = onSend, enabled = draft.isNotBlank() && !needsKey) {
            Icon(Icons.AutoMirrored.Filled.Send, "发送", tint = MiuixTheme.colorScheme.primary)
        }
    }
}

private fun copyToClipboard(context: Context, text: String) {
    runCatching {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("Demu 消息", text))
        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
    }
}

/** 滚到最后一条；总条数未测量时退化为 0，避免越界。 */
private suspend fun androidx.compose.foundation.lazy.LazyListState.scrollToLatest(animate: Boolean) {
    val last = (layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
    if (animate) animateScrollToItem(last) else scrollToItem(last)
}

private fun formatTime(timestamp: Long): String =
    SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(timestamp))

private fun isSameDay(left: Long, right: Long): Boolean =
    SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(Date(left)) ==
        SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(Date(right))
