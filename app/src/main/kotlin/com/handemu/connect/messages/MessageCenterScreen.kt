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
import androidx.compose.material.icons.filled.ContentCopy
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

/** 顶部设备条的一项：谁在线、走哪条链路。 */
data class DeviceBadge(
    val id: String,
    val name: String,
    val online: Boolean,
    val link: String,
)

/** 群聊式消息流：一行一条，图标带设备色点，自己的内容靠右。 */
@Composable
fun MessageCenterScreen(
    messages: List<FlowMessage>,
    state: MessageCenterState,
    devices: List<DeviceBadge> = emptyList(),
    highlightId: String? = null,
    onLogin: () -> Unit,
    onSend: (String) -> Unit,
    onRefresh: () -> Unit,
) {
    val scrollScope = rememberCoroutineScope()
    val context = LocalContext.current
    val copyText: (String) -> Unit = { text -> copyToClipboard(context, text) }
    var filter by remember { mutableStateOf(MessageFilter.ALL) }
    var deviceFilter by remember { mutableStateOf<String?>(null) }
    // 验证码短信默认藏原文，点一下才展开；按消息 id 记，滚动回来还保持。
    val revealed = remember { mutableStateMapOf<String, Boolean>() }
    var draft by remember { mutableStateOf("") }
    val filtered = remember(messages, filter, deviceFilter) {
        val base = messages.filter {
            deviceFilter == null || it.sourceDeviceId == deviceFilter
        }.filter {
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
    // 从系统通知点进来时，滚到那一条并高亮，省得用户自己在 500 条里翻。
    // key 只用「高亮 id」和「列表是否为空」：新消息进来不该把用户从当前位置拽回去。
    LaunchedEffect(highlightId, filtered.isEmpty()) {
        if (highlightId == null || filtered.isEmpty()) return@LaunchedEffect
        val target = filtered.indexOfFirst { it.id == highlightId }
        if (target >= 0) listState.animateScrollToItem(target)
    }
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
        if (devices.size > 1) {
            DeviceStrip(devices, deviceFilter) { id -> deviceFilter = if (deviceFilter == id) null else id }
        }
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
                            else -> MessageRow(
                                item = item,
                                revealed = revealed[item.id] == true,
                                onToggleReveal = { revealed[item.id] = revealed[item.id] != true },
                                onCopy = copyText,
                                highlighted = item.id == highlightId,
                            )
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
            .padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        MessageFilter.entries.forEach { item ->
            val active = item == selected
            Box(
                Modifier.clip(RoundedCornerShape(10.dp))
                    .background(if (active) MiuixTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent)
                    .clickable { onSelect(item) }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    item.label, fontSize = 12.sp,
                    color = if (active) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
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
    Box(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp), contentAlignment = Alignment.Center) {
        Text(
            SimpleDateFormat("M月d日 EEE", Locale.CHINA).format(Date(timestamp)),
            fontSize = 10.5.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.34f),
            modifier = Modifier
                .clip(RoundedCornerShape(7.dp))
                .background(MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f))
                .padding(horizontal = 9.dp, vertical = 3.dp),
        )
    }
}

/** 顶部设备条：在线状态 + 当前链路，点一下只看这台设备。 */
@Composable
private fun DeviceStrip(devices: List<DeviceBadge>, selected: String?, onSelect: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        devices.forEach { device ->
            val active = selected == device.id
            Row(
                Modifier.clip(RoundedCornerShape(11.dp))
                    .background(
                        if (active) MiuixTheme.colorScheme.primary.copy(alpha = 0.12f)
                        else MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f)
                    )
                    .clickable { onSelect(device.id) }
                    .padding(horizontal = 9.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(6.dp).background(
                        if (device.online) Color(0xFF34C759) else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.22f),
                        CircleShape,
                    ),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    device.name, fontSize = 11.5.sp, maxLines = 1,
                    color = if (active) MiuixTheme.colorScheme.primary
                    else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                )
                if (device.online && device.link.isNotBlank()) {
                    Spacer(Modifier.width(4.dp))
                    Text(
                        device.link, fontSize = 9.5.sp, maxLines = 1,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.35f),
                    )
                }
            }
        }
    }
}

/** 剪贴板：缩进一行细字，像群聊里的系统提示，不占消息高度。 */
@Composable
private fun ClipboardLine(item: FlowMessage, onCopy: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .clickable { if (item.body.isNotBlank()) onCopy(item.body) }
            .padding(start = 54.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Filled.ContentPaste, null, Modifier.size(11.dp),
            tint = MiuixTheme.colorScheme.primary.copy(alpha = 0.6f),
        )
        Spacer(Modifier.width(5.dp))
        Text(
            item.body, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f), color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.52f),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            formatTime(item.occurredAt), fontSize = 9.5.sp, maxLines = 1,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.26f),
        )
    }
}

/** 验证码卡片：等宽带大字 + 右侧复制键，一眼看清、一下复制。 */
@Composable
private fun CodeCard(code: String, onCopy: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.85f))
            .padding(start = 13.dp, end = 8.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "验证码", fontSize = 10.sp, letterSpacing = 0.6.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.42f),
            )
            Spacer(Modifier.height(3.dp))
            Text(
                code, fontSize = 21.sp, fontWeight = FontWeight.SemiBold,
                letterSpacing = 3.5.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.95f),
            )
        }
        Box(
            Modifier.size(36.dp).clip(CircleShape)
                .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f))
                .clickable { onCopy(code) },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.ContentCopy, "复制验证码", Modifier.size(17.dp),
                tint = MiuixTheme.colorScheme.primary,
            )
        }
    }
}

/** 一条消息：应用图标 + 应用名 + 正文，右侧是“设备 时间”。 */
@Composable
private fun MessageRow(
    item: FlowMessage,
    revealed: Boolean,
    onToggleReveal: () -> Unit,
    onCopy: (String) -> Unit,
    highlighted: Boolean = false,
) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (highlighted) MiuixTheme.colorScheme.primary.copy(alpha = 0.09f)
                else androidx.compose.ui.graphics.Color.Transparent,
            )
            .clickable { if (item.body.isNotBlank()) onCopy(item.body) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        SourceIcon(item)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (item.kind == FlowKind.SMS) {
                    Text(
                        "短信", fontSize = 9.sp,
                        color = MiuixTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.10f))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                    Spacer(Modifier.width(5.dp))
                }
                Text(
                    appLabel(item), fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.88f),
                )
                Spacer(Modifier.weight(1f))
                Text(
                    metaText(item), fontSize = 10.sp, maxLines = 1,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            Spacer(Modifier.height(3.dp))
            val code = codeOf(item)
            if (code != null && !revealed) {
                Row(
                    Modifier.clip(RoundedCornerShape(8.dp))
                        .clickable { onToggleReveal() }
                        .padding(vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "原文已隐藏", fontSize = 12.5.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.42f),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "点此显示", fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.primary.copy(alpha = 0.9f),
                    )
                }
            } else {
                Text(
                    displayBody(item), fontSize = 14.5.sp, lineHeight = 21.sp,
                    maxLines = if (item.kind == FlowKind.SMS) 6 else 4, overflow = TextOverflow.Ellipsis,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.92f),
                )
                if (code != null) {
                    Text(
                        "收起原文", fontSize = 11.sp,
                        color = MiuixTheme.colorScheme.primary.copy(alpha = 0.75f),
                        modifier = Modifier
                            .clickable { onToggleReveal() }
                            .padding(top = 4.dp, bottom = 2.dp),
                    )
                }
            }
            code?.let {
                Spacer(Modifier.height(9.dp))
                CodeCard(it, onCopy)
            }
        }
    }
}

/** 自己发出的文字：右侧气泡，时间压在气泡右下角。 */
@Composable
private fun OwnBubble(item: FlowMessage, onCopy: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.End) {
        Column(
            Modifier.widthIn(max = 292.dp)
                .clip(RoundedCornerShape(18.dp, 18.dp, 6.dp, 18.dp))
                .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.13f))
                .clickable { onCopy(item.body) }
                .padding(horizontal = 13.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.End,
        ) {
            Text(
                item.body, fontSize = 14.5.sp, lineHeight = 21.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.95f),
            )
            Spacer(Modifier.height(2.dp))
            Text(
                formatTime(item.occurredAt), fontSize = 9.5.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.34f),
            )
        }
    }
}

@Composable
private fun SourceIcon(item: FlowMessage) {
    val context = LocalContext.current
    val bitmap = remember(item.appPackage, item.icon, item.kind) { iconBitmap(context, item) }
    Box(Modifier.size(42.dp)) {
        Box(
            Modifier.size(42.dp).clip(RoundedCornerShape(12.dp))
                .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.05f)),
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
                Icon(fallback, null, Modifier.size(21.dp), tint = MiuixTheme.colorScheme.primary.copy(alpha = 0.8f))
            }
        }
        // 设备标识：右下一个小圆点，比压一块手机图标干净。
        Box(
            Modifier.align(Alignment.BottomEnd).size(11.dp)
                .background(MiuixTheme.colorScheme.surface, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(8.dp).background(deviceColor(item.sourceDeviceId), CircleShape))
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
    FlowKind.SMS -> smsBrand(item.body) ?: item.address.ifBlank { "短信" }
    FlowKind.APP_NOTIFICATION -> item.title.ifBlank { "应用通知" }
    FlowKind.CLIPBOARD -> "剪贴板"
    FlowKind.USER_TEXT -> item.sourceName.ifBlank { "设备" }
}

/** 右上角元信息：设备名在前、时间在后，整体只有 10sp，不再挤标题。 */
/** 展开原文时去掉开头重复的【品牌】，品牌已经显示在标题上了。 */
private fun displayBody(item: FlowMessage): String {
    val body = item.body.ifBlank { item.title }
    if (item.kind != FlowKind.SMS) return body
    return body.replaceFirst(Regex("^\\s*【[^】]{1,12}】\\s*"), "")
}

/** 短信头部的【品牌】标记，京东、顺丰这类一眼认出来。 */
private fun smsBrand(body: String): String? =
    Regex("^\\s*【([^】]{1,12})】").find(body)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }

/** 短信里的验证码：4–8 位数字，且上下文提到验证码/校验码这类词。 */
private fun codeOf(item: FlowMessage): String? {
    if (item.kind != FlowKind.SMS) return null
    val body = item.body
    if (!body.contains("验证码") && !body.contains("校验码") &&
        !body.contains("动态码") && !body.contains("code", ignoreCase = true)
    ) return null
    return Regex("(?<!\\d)(\\d{4,8})(?!\\d)").find(body)?.groupValues?.get(1)
}

private fun metaText(item: FlowMessage): String {
    val device = item.sourceName.ifBlank { "未知设备" }
    val short = if (device.length > 12) device.take(11) + "…" else device
    return "$short  ${formatTime(item.occurredAt)}"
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
