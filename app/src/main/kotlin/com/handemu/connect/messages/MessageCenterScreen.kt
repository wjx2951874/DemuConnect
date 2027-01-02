package com.handemu.connect.messages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ReportProblem
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Photo
import com.handemu.connect.transfer.FileTransferState
import com.handemu.connect.transfer.TransferDirection
import com.handemu.connect.transfer.TransferStatus
import com.handemu.connect.ui.DemuBottomSheet
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.ui.graphics.FilterQuality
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
    ALL("全部"), FILE("文件"), SMS("短信"), NOTIFICATION("通知"), CLIPBOARD("剪贴板")
}

/** 顶部设备条的一项：谁在线、走哪条链路。 */
data class DeviceBadge(
    val id: String,
    val name: String,
    val online: Boolean,
    val link: String,
    /** 由对端自报的 os / brand 判定，名字看不出来也不影响图标。 */
    val computer: Boolean = false,
)

/** 时间线上的一行：要么是同步来的消息，要么是本机/对端的文件传输记录。 */
private sealed interface FeedEntry {
    val key: String
    val at: Long

    data class Msg(val msg: FlowMessage) : FeedEntry {
        override val key get() = "m:${msg.id}"
        override val at get() = msg.occurredAt
    }

    data class File(val transfer: FileTransferState) : FeedEntry {
        override val key get() = "f:${transfer.id}"
        override val at get() = transfer.startedAt
    }
}

/** 群聊式消息流：一行一条，图标带设备色点，自己的内容靠右。 */
@Composable
fun MessageCenterScreen(
    messages: List<FlowMessage>,
    state: MessageCenterState,
    devices: List<DeviceBadge> = emptyList(),
    highlightId: String? = null,
    transfers: List<FileTransferState> = emptyList(),
    onLogin: () -> Unit,
    onSend: (String) -> Unit,
    onSendFile: (peerId: String, uri: Uri) -> Unit = { _, _ -> },
    onSendImage: (peerId: String, uri: Uri) -> Unit = { _, _ -> },
    onOpenFile: (path: String) -> Unit = {},
    onRefresh: () -> Unit,
    /**
     * 点一条来自别的设备的消息，直接进那台设备的屏幕并把对应应用调到前台。
     * 以前要点开通知、或者长按才会出现这个入口，列表里那条消息本身点了没反应。
     */
    onMirrorApp: (FlowMessage) -> Unit = {},
) {
    val scrollScope = rememberCoroutineScope()
    val context = LocalContext.current
    val copyText: (String) -> Unit = { text -> copyToClipboard(context, text) }
    var filter by remember { mutableStateOf(MessageFilter.ALL) }
    var deviceFilter by remember { mutableStateOf<String?>(null) }
    // 长按弹出的操作面板：复制、展开、镜像。点一下是镜像，长按才是这些次要操作。
    var actionTarget by remember { mutableStateOf<FlowMessage?>(null) }
    // 验证码短信默认藏原文，点一下才展开；按消息 id 记，滚动回来还保持。
    val revealed = remember { mutableStateMapOf<String, Boolean>() }
    // 长消息默认截断，点一下展开。以前是“点一下就复制”，长消息根本没法看全。
    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    var draft by remember { mutableStateOf("") }
    // 消息和文件传输合成一条时间线：传过的文件也要像聊天记录一样留在消息页里。
    val filtered = remember(messages, transfers, filter, deviceFilter) {
        val msgBase = messages.filter {
            deviceFilter == null || it.sourceDeviceId == deviceFilter
        }.filter {
            when (filter) {
                MessageFilter.ALL -> true
                MessageFilter.FILE -> false
                MessageFilter.SMS -> it.kind == FlowKind.SMS
                MessageFilter.NOTIFICATION -> it.kind == FlowKind.APP_NOTIFICATION
                MessageFilter.CLIPBOARD -> it.kind == FlowKind.CLIPBOARD
            }
        }
        // 剪贴板是“当前剪贴板是什么”，不是聊天记录：全部里只占一行，翻历史去剪贴板页签。
        val trimmed = if (filter == MessageFilter.ALL) {
            val latest = msgBase.lastOrNull { it.kind == FlowKind.CLIPBOARD }
            msgBase.filter { it.kind != FlowKind.CLIPBOARD || it.id == latest?.id }
        } else msgBase

        val fileEntries = if (filter == MessageFilter.ALL || filter == MessageFilter.FILE) {
            transfers.filter { deviceFilter == null || it.peerId == deviceFilter }
                .map { FeedEntry.File(it) }
        } else emptyList()
        (trimmed.map { FeedEntry.Msg(it) } + fileEntries).sortedBy { it.at }
    }
    val listState = rememberLazyListState()
    // 从系统通知点进来时，滚到那一条并高亮，省得用户自己在 500 条里翻。
    // key 只用「高亮 id」和「列表是否为空」：新消息进来不该把用户从当前位置拽回去。
    LaunchedEffect(highlightId, filtered.isEmpty()) {
        if (highlightId == null || filtered.isEmpty()) return@LaunchedEffect
        val target = filtered.indexOfFirst { it is FeedEntry.Msg && it.msg.id == highlightId }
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
    Box(Modifier.fillMaxSize()) {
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
                    itemsIndexed(filtered, key = { _, entry -> entry.key }) { index, entry ->
                        val previousAt = filtered.getOrNull(index - 1)?.at
                        if (previousAt == null || !isSameDay(previousAt, entry.at)) {
                            DateDivider(entry.at)
                        }
                        when (entry) {
                            is FeedEntry.File -> TransferRow(
                                transfer = entry.transfer,
                                peerName = devices.firstOrNull { it.id == entry.transfer.peerId }?.name
                                    ?: "同账户设备",
                                onOpen = onOpenFile,
                            )
                            is FeedEntry.Msg -> when {
                                entry.msg.kind == FlowKind.IMAGE -> ImageBubble(
                                    item = entry.msg,
                                    transfer = transfers.firstOrNull { it.id == entry.msg.transferId },
                                    onOpen = onOpenFile,
                                )
                                entry.msg.kind == FlowKind.CLIPBOARD -> ClipboardLine(entry.msg, copyText)
                                entry.msg.kind == FlowKind.USER_TEXT -> ChatBubble(
                                    item = entry.msg,
                                    mine = entry.msg.own,
                                    expanded = expanded[entry.msg.id] == true,
                                    onToggleExpand = { expanded[entry.msg.id] = expanded[entry.msg.id] != true },
                                    onCopy = copyText,
                                    onLongPress = { actionTarget = entry.msg },
                                )
                                else -> MessageRow(
                                    item = entry.msg,
                                    revealed = revealed[entry.msg.id] == true,
                                    onToggleReveal = { revealed[entry.msg.id] = revealed[entry.msg.id] != true },
                                    expanded = expanded[entry.msg.id] == true,
                                    onToggleExpand = { expanded[entry.msg.id] = expanded[entry.msg.id] != true },
                                    onCopy = copyText,
                                    highlighted = entry.msg.id == highlightId,
                                    // 点一下就是「进对方屏幕并打开这个 App」；不能镜像的消息才退回展开。
                                    onTap = {
                                        if (mirrorable(entry.msg)) onMirrorApp(entry.msg)
                                        else if (needsExpand(entry.msg)) {
                                            expanded[entry.msg.id] = expanded[entry.msg.id] != true
                                        }
                                    },
                                    onLongPress = { actionTarget = entry.msg },
                                )
                            }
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
        if (state.loggedIn && !state.authStale) {
            Composer(
                draft = draft,
                needsKey = state.needsKey,
                devices = devices,
                onChange = { draft = it },
                onSendText = {
                    if (draft.isNotBlank()) {
                        onSend(draft)
                        draft = ""
                        scrollScope.launch { listState.scrollToLatest(animate = true) }
                    }
                },
                onSendFile = { peerId, uri ->
                    onSendFile(peerId, uri)
                    scrollScope.launch { listState.scrollToLatest(animate = true) }
                },
                onSendImage = { peerId, uri ->
                    onSendImage(peerId, uri)
                    scrollScope.launch { listState.scrollToLatest(animate = true) }
                },
            )
        }
    }
    actionTarget?.let { target ->
        MessageActionSheet(
            item = target,
            expanded = expanded[target.id] == true,
            canMirror = mirrorable(target),
            onDismiss = { actionTarget = null },
            onMirror = { actionTarget = null; onMirrorApp(target) },
            onCopy = { actionTarget = null; if (target.body.isNotBlank()) copyText(target.body) },
            onToggleExpand = {
                actionTarget = null
                expanded[target.id] = expanded[target.id] != true
            },
        )
    }
    }
}

/** 能镜像的前提：不是本机发的，且知道对方该调到哪个应用。 */
private fun mirrorable(item: FlowMessage): Boolean =
    !item.own && item.sourceDeviceId.isNotBlank() &&
        (item.appPackage.isNotBlank() || item.kind == FlowKind.SMS)

/**
 * 长按消息弹出的操作面板：直接复用 DemuBottomSheet（官方玻璃抽屉），
 * 背景遮罩、圆角、安全边距都由玻璃抽屉统一承担，这里只排信息行和动作行。
 */
@Composable
private fun MessageActionSheet(
    item: FlowMessage,
    expanded: Boolean,
    canMirror: Boolean,
    onDismiss: () -> Unit,
    onMirror: () -> Unit,
    onCopy: () -> Unit,
    onToggleExpand: () -> Unit,
) {
    DemuBottomSheet(onDismiss = onDismiss) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SourceIcon(item)
            Spacer(Modifier.width(10.dp))
            Column {
                Text(appLabel(item), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                Text(
                    if (item.sourceName.isBlank()) "同账户设备" else item.sourceName,
                    fontSize = 11.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                )
            }
        }
        if (canMirror) {
            SheetAction("镜像对方 App", Icons.Filled.Smartphone, primary = true, onClick = onMirror)
        }
        if (needsExpand(item)) {
            SheetAction(if (expanded) "收起全文" else "展开全文", Icons.Filled.Notifications, onClick = onToggleExpand)
        }
        SheetAction("复制正文", Icons.Filled.ContentCopy, enabled = item.body.isNotBlank(), onClick = onCopy)
        SheetAction("取消", Icons.Filled.Close, onClick = onDismiss)
    }
}

@Composable
private fun SheetAction(
    label: String,
    icon: ImageVector,
    primary: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val color = when {
        !enabled -> MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f)
        primary -> MiuixTheme.colorScheme.primary
        else -> MiuixTheme.colorScheme.onSurface.copy(alpha = 0.85f)
    }
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 18.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = color)
        Spacer(Modifier.width(12.dp))
        Text(label, fontSize = 15.sp, color = color)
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

/** 顶部筛选 / 设备条共用的小胶囊：主色浅底为选中，灰底为未选中。 */
@Composable
private fun SectionChip(active: Boolean, label: String, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(12.dp))
            .background(
                if (active) MiuixTheme.colorScheme.primary.copy(alpha = 0.12f)
                else MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp),
    ) {
        Text(
            label, fontSize = 12.sp,
            color = if (active) MiuixTheme.colorScheme.primary
            else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

@Composable
private fun FilterRow(selected: MessageFilter, onSelect: (MessageFilter) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        MessageFilter.entries.forEach { item ->
            SectionChip(active = item == selected, label = item.label, onClick = { onSelect(item) })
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
                Modifier.clip(RoundedCornerShape(12.dp))
                    .background(
                        if (active) MiuixTheme.colorScheme.primary.copy(alpha = 0.12f)
                        else MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f)
                    )
                    .clickable { onSelect(device.id) }
                    .padding(horizontal = 11.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (device.computer) Icons.Filled.Computer else Icons.Filled.Smartphone,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = if (active) MiuixTheme.colorScheme.primary
                    else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                )
                Spacer(Modifier.width(4.dp))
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

/** 类型小标签：短信 / 通知 / 剪贴板 / 图片统一一个样式，纯文字消息不带标签。 */
@Composable
private fun KindTag(item: FlowMessage) {
    val icon: ImageVector
    val label: String
    when (item.kind) {
        FlowKind.SMS -> { icon = Icons.Filled.Sms; label = "短信" }
        FlowKind.APP_NOTIFICATION -> { icon = Icons.Filled.Notifications; label = "通知" }
        FlowKind.CLIPBOARD -> { icon = Icons.Filled.ContentPaste; label = "剪贴板" }
        FlowKind.IMAGE -> { icon = Icons.Filled.Image; label = "图片" }
        FlowKind.USER_TEXT -> return
    }
    Row(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.10f))
            .padding(horizontal = 5.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(10.dp), tint = MiuixTheme.colorScheme.primary)
        Spacer(Modifier.width = 3.dp)
        Text(label, fontSize = 9.sp, color = MiuixTheme.colorScheme.primary)
    }
}

/** 一条消息：应用图标 + 应用名 + 正文，右侧是“设备 时间”。 */
@Composable
private fun MessageRow(
    item: FlowMessage,
    revealed: Boolean,
    onToggleReveal: () -> Unit,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onCopy: (String) -> Unit,
    highlighted: Boolean = false,
    onTap: () -> Unit = { if (needsExpand(item)) onToggleExpand() },
    onLongPress: () -> Unit = { if (item.body.isNotBlank()) onCopy(item.body) },
) {
    // 和文字消息同一套规则：本机发出的靠右，别的设备发来的靠左。
    // 以前短信、通知是整行左对齐，来源设备那头和“自己发的”看不出区别。
    val mine = item.own
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Top,
    ) {
        if (!mine) {
            SourceIcon(item)
            Spacer(Modifier.width(10.dp))
        }
        Column(
            Modifier.widthIn(max = 292.dp)
                .clip(
                    if (mine) RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp)
                    else RoundedCornerShape(18.dp, 18.dp, 18.dp, 4.dp),
                )
                .background(
                    when {
                        highlighted -> MiuixTheme.colorScheme.primary.copy(alpha = 0.14f)
                        mine -> MiuixTheme.colorScheme.primary.copy(alpha = 0.12f)
                        else -> MiuixTheme.colorScheme.surfaceContainer
                    },
                )
                .combinedClickable(
                    onClick = onTap,
                    onLongClick = onLongPress,
                )
                .padding(horizontal = 13.dp, vertical = 10.dp),
            horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                KindTag(item)
                Spacer(Modifier.width = 6.dp)
                Text(
                    appLabel(item), fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.88f),
                )
                Spacer(Modifier.width = 6.dp)
                Text(
                    metaText(item), fontSize = 10.sp, maxLines = 1,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f),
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
                    displayBody(item), fontSize = 15.sp, lineHeight = 22.sp,
                    maxLines = if (expanded) Int.MAX_VALUE else if (item.kind == FlowKind.SMS) 6 else 4,
                    overflow = TextOverflow.Ellipsis,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.92f),
                )
                if (needsExpand(item)) {
                    Text(
                        if (expanded) "收起" else "全文",
                        fontSize = 11.sp,
                        color = MiuixTheme.colorScheme.primary.copy(alpha = 0.75f),
                        modifier = Modifier
                            .clickable { onToggleExpand() }
                            .padding(top = 4.dp, bottom = 2.dp),
                    )
                }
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
            if (mine) {
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SendStatusIcon(item.sendState)
                }
            }
        }
        if (mine) {
            Spacer(Modifier.width(10.dp))
            SourceIcon(item)
        }
    }
}

/** 本机发出消息的发送状态：发送中转圈、已同步小勾、失败红点；收到的消息不显示。 */
@Composable
private fun SendStatusIcon(state: String) {
    when (state) {
        "pending" -> CircularProgressIndicator(modifier = Modifier.size(11.dp))
        "sent" -> Icon(
            Icons.Filled.Check, "已发送", Modifier.size(13.dp),
            tint = MiuixTheme.colorScheme.primary.copy(alpha = 0.7f),
        )
        "failed" -> Icon(
            Icons.Filled.ReportProblem, "发送失败", Modifier.size(13.dp),
            tint = Color(0xFFE5484D),
        )
        else -> {}
    }
}

/**
 * 文字消息统一用这一个气泡：自己发的靠右，对端发的靠左。
 * 以前“自己发的”和“收到的”是两套完全不同的排版，同一条消息在发送端同步回来时
 * 还会跑到左边，看起来既像发送又像接收。
 */
@Composable
private fun ChatBubble(
    item: FlowMessage,
    mine: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onCopy: (String) -> Unit,
    onLongPress: () -> Unit = { if (item.body.isNotBlank()) onCopy(item.body) },
) {
    val long = needsExpand(item)
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Top,
    ) {
        if (!mine) {
            SourceIcon(item)
            Spacer(Modifier.width(10.dp))
        }
        Column(
            Modifier.widthIn(max = 290.dp)
                .clip(
                    if (mine) RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp)
                    else RoundedCornerShape(18.dp, 18.dp, 18.dp, 4.dp)
                )
                .background(
                    if (mine) MiuixTheme.colorScheme.primary.copy(alpha = 0.12f)
                    else MiuixTheme.colorScheme.surfaceContainer
                )
                .combinedClickable(
                    onClick = { if (long) onToggleExpand() },
                    onLongClick = onLongPress,
                )
                .padding(horizontal = 13.dp, vertical = 10.dp),
            horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
        ) {
            if (!mine) {
                Text(
                    text = if (item.sourceName.isBlank()) "同账户设备" else item.sourceName,
                    fontSize = 10.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.42f),
                )
                Spacer(Modifier.height(3.dp))
            }
            Text(
                item.body,
                fontSize = 15.sp,
                lineHeight = 22.sp,
                maxLines = if (expanded) Int.MAX_VALUE else 5,
                overflow = TextOverflow.Ellipsis,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.95f),
            )
            if (long) {
                Spacer(Modifier.height(2.dp))
                Text(
                    if (expanded) "收起" else "展开全文",
                    fontSize = 10.5.sp,
                    color = MiuixTheme.colorScheme.primary.copy(alpha = 0.85f),
                )
            }
            Spacer(Modifier.height(2.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    formatTime(item.occurredAt),
                    fontSize = 9.5.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.34f),
                )
                if (mine) {
                    Spacer(Modifier.width(5.dp))
                    SendStatusIcon(item.sendState)
                }
            }
        }
    }
}

/** 太长的正文才值得给“展开”。 */
private fun needsExpand(item: FlowMessage): Boolean =
    item.body.length > 90 || item.body.count { it == '\n' } >= 4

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
                // 图标已经按 192px 渲染，显示 42dp 时用 High 过滤，缩放边缘不会发毛。
                Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                    filterQuality = FilterQuality.High)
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
    // 短信消息不带包名，用系统默认「信息」应用补上，否则永远是一个灰色占位图标。
    val pkg = item.appPackage.ifBlank {
        if (item.kind == FlowKind.SMS) {
            runCatching { android.provider.Telephony.Sms.getDefaultSmsPackage(context) }.getOrNull().orEmpty()
        } else ""
    }
    // 顺序很关键：本机装了该应用，就直接用系统给的高清图标（AdaptiveIcon 渲染到 288px），
    // 它比随消息传过来的位图清楚得多。以前反过来——先解传输图标，小图盖住了本机更好的图。
    // 288 不是随手定的：42dp 的框在 3x 屏上要 126px，192px 只有 1.5 倍余量，
    // 缩小后仍剩一点软；288px 是 2.3 倍超采样，肉眼才觉得跟系统图标一个锐度。
    AppIcons.bitmap(context, pkg, 288)?.let { return it.asImageBitmap() }
    AppIcons.decode(item.icon)?.let { return it.asImageBitmap() }
    return null
}

private fun appLabel(item: FlowMessage): String = when (item.kind) {
    FlowKind.SMS -> smsBrand(item.body) ?: item.address.ifBlank { "短信" }
    FlowKind.APP_NOTIFICATION -> item.title.ifBlank { "应用通知" }
    FlowKind.CLIPBOARD -> "剪贴板"
    FlowKind.USER_TEXT -> item.sourceName.ifBlank { "设备" }
    FlowKind.IMAGE -> "图片"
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
    // 验证码不一定以短信形式到达：微信、QQ、某些服务号会走通知。
    // 只要正文/标题里有验证码字样加数字，就给同一张可复制卡片。
    if (item.kind != FlowKind.SMS && item.kind != FlowKind.APP_NOTIFICATION) return null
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
private fun Composer(
    draft: String,
    needsKey: Boolean,
    devices: List<DeviceBadge>,
    onChange: (String) -> Unit,
    onSendText: () -> Unit,
    onSendFile: (peerId: String, uri: Uri) -> Unit,
    onSendImage: (peerId: String, uri: Uri) -> Unit,
) {
    val appContext = LocalContext.current.applicationContext
    var expanded by remember { mutableStateOf(false) }
    // 多设备时挂起等选目标：记下是不是图片，决定走缩略图通道还是纯文件通道
    var pending by remember { mutableStateOf<Pair<Uri, Boolean>?>(null) }
    val dispatch: (String, Uri, Boolean) -> Unit = { id, uri, isImage ->
        if (isImage) onSendImage(id, uri) else onSendFile(id, uri)
    }
    val online = remember(devices) { devices.filter { it.online } }
    val targets = if (online.isNotEmpty()) online else devices

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            if (targets.size <= 1) {
                val id = targets.firstOrNull()?.id
                if (id.isNullOrBlank()) Toast.makeText(appContext, "没有在线的设备", Toast.LENGTH_SHORT).show()
                else dispatch(id, uri, true)
            } else pending = uri to true
        }
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            if (targets.size <= 1) {
                val id = targets.firstOrNull()?.id
                if (id.isNullOrBlank()) Toast.makeText(appContext, "没有在线的设备", Toast.LENGTH_SHORT).show()
                else dispatch(id, uri, false)
            } else pending = uri to false
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .imePadding(),
    ) {
        // 选好文件但有多台设备时，就地挑一个，不再弹大对话框
        pending?.let { (uri, isImage) ->
            Row(
                Modifier.fillMaxWidth().padding(bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("发送到", fontSize = 11.5.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                Spacer(Modifier.width(8.dp))
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    targets.forEach { device ->
                        Box(
                            Modifier.clip(RoundedCornerShape(10.dp))
                                .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f))
                                .clickable {
                                    dispatch(device.id, uri, isImage)
                                    pending = null
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(device.name, fontSize = 12.sp, color = MiuixTheme.colorScheme.primary, maxLines = 1)
                        }
                    }
                }
                Box(
                    Modifier.size(26.dp).clip(CircleShape)
                        .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                        .clickable { pending = null },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Close, "取消", Modifier.size(15.dp),
                        tint = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                }
            }
        }

        if (expanded) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AttachChip("图片", Icons.Filled.Photo) { expanded = false; imagePicker.launch("image/*") }
                AttachChip("文件", Icons.Filled.AttachFile) { expanded = false; filePicker.launch(arrayOf("*/*")) }
            }
        }

        Row(verticalAlignment = Alignment.Bottom) {
            Box(
                Modifier.size(40.dp).clip(CircleShape)
                    .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                    .clickable(enabled = !needsKey && targets.isNotEmpty()) { expanded = !expanded },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (expanded) Icons.Filled.Close else Icons.Filled.Add,
                    "附件",
                    Modifier.size(20.dp),
                    tint = MiuixTheme.colorScheme.onSurface.copy(alpha = if (needsKey) 0.25f else 0.65f),
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier.weight(1f)
                    .clip(RoundedCornerShape(20.dp))
                    .background(MiuixTheme.colorScheme.surfaceContainer)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                if (draft.isEmpty()) {
                    Text(
                        if (needsKey) "等待另一台设备交换密钥" else "发到同账户设备",
                        fontSize = 14.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.32f),
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = { if (it.length <= 8000) onChange(it) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !needsKey,
                    textStyle = TextStyle(fontSize = 14.sp, color = MiuixTheme.colorScheme.onSurface),
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                )
            }
            Spacer(Modifier.width(8.dp))
            val canSend = draft.isNotBlank() && !needsKey
            Box(
                Modifier.size(40.dp).clip(CircleShape)
                    .background(
                        if (canSend) MiuixTheme.colorScheme.primary
                        else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f)
                    )
                    .clickable(enabled = canSend) { onSendText() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Send, "发送", Modifier.size(19.dp),
                    tint = if (canSend) Color.White else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                )
            }
        }
    }
}

@Composable
private fun AttachChip(label: String, icon: ImageVector, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(12.dp))
            .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.10f))
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(16.dp), tint = MiuixTheme.colorScheme.primary)
        Spacer(Modifier.width(6.dp))
        Text(label, fontSize = 12.5.sp, color = MiuixTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
    }
}

/** 文件传输记录：和消息混在一起，图片/文件用不同图标，传完能直接点开。 */
@Composable
private fun TransferRow(transfer: FileTransferState, peerName: String, onOpen: (String) -> Unit) {
    val name = transfer.name
    val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
    val isImage = ext in setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "bmp", "avif")
    val info = when (transfer.direction) {
        TransferDirection.Send -> "发给 $peerName"
        TransferDirection.Receive -> "来自 $peerName"
    }
    val status = when (transfer.status) {
        TransferStatus.Waiting -> "等待传输"
        TransferStatus.Transferring -> buildString {
            append("${(transfer.progress * 100).toInt()}% · ")
            append(formatBytes(transfer.sentBytes)).append(" / ").append(formatBytes(transfer.totalBytes))
            if (transfer.speedBps > 0) append(" · ").append(formatBytes(transfer.speedBps)).append("/s")
        }
        TransferStatus.Paused -> transfer.message.ifBlank { "已暂停" }
        TransferStatus.Done -> "已完成 · ${formatBytes(transfer.totalBytes)}"
        TransferStatus.Failed -> transfer.message.ifBlank { "传输失败" }
        TransferStatus.Rejected -> transfer.message.ifBlank { "已拒绝" }
    }
    val active = transfer.status == TransferStatus.Transferring || transfer.status == TransferStatus.Waiting
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f))
            .clickable(enabled = transfer.savedPath.isNotBlank()) { onOpen(transfer.savedPath) }
            .padding(horizontal = 13.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(12.dp))
                .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (isImage) Icons.Filled.Image else Icons.Filled.InsertDriveFile,
                null, Modifier.size(20.dp), tint = MiuixTheme.colorScheme.primary,
            )
        }
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(name, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(3.dp))
            Text(
                "$info · $status", fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
            )
            if (active) {
                Spacer(Modifier.height(7.dp))
                Box(
                    Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp))
                        .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                ) {
                    Box(
                        Modifier.fillMaxHeight().fillMaxWidth(transfer.progress.coerceIn(0.02f, 1f))
                            .background(MiuixTheme.colorScheme.primary),
                    )
                }
            }
        }
        if (transfer.savedPath.isNotBlank()) {
            Spacer(Modifier.width(8.dp))
            Icon(Icons.Filled.FolderOpen, "打开", Modifier.size(18.dp),
                tint = MiuixTheme.colorScheme.primary.copy(alpha = 0.8f))
        }
    }
}

/** 图片消息：先显示随消息到的缩略图，原图在后台 P2P 补传，传完点一下就是清晰原图。 */
@Composable
private fun ImageBubble(
    item: FlowMessage,
    transfer: FileTransferState?,
    onOpen: (String) -> Unit,
) {
    val context = LocalContext.current
    val bitmap = remember(item.id, item.imagePath) {
        if (item.imagePath.isBlank()) null
        else runCatching {
            android.graphics.BitmapFactory.decodeFile(
                java.io.File(context.filesDir, item.imagePath).absolutePath,
            )?.asImageBitmap()
        }.getOrNull()
    }
    val caption = when {
        transfer == null -> if (item.imagePath.isBlank()) "图片" else "缩略图"
        transfer.status == TransferStatus.Done -> "原图已就位 · 点开查看"
        transfer.status == TransferStatus.Failed -> transfer.message.ifBlank { "原图没传完" }
        transfer.status == TransferStatus.Waiting -> "原图排队中"
        else -> "原图传输中 ${(transfer.progress * 100).toInt()}%"
    }
    val ready = transfer != null && transfer.status == TransferStatus.Done
    Column(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        horizontalAlignment = if (item.own) Alignment.End else Alignment.Start,
    ) {
        Box(
            Modifier.widthIn(max = 220.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(MiuixTheme.colorScheme.surfaceContainer)
                .clickable(enabled = ready) { onOpen(transfer?.savedPath.orEmpty()) },
        ) {
            if (bitmap != null) {
                Image(bitmap, item.body, Modifier.fillMaxWidth().heightIn(max = 260.dp),
                    contentScale = ContentScale.Crop)
            } else {
                Box(Modifier.width(180.dp).height(120.dp), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Photo, null, Modifier.size(26.dp),
                        tint = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f))
                }
            }
            if (transfer?.status == TransferStatus.Transferring) {
                Box(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp)
                        .background(Color.Black.copy(alpha = 0.12f)),
                ) {
                    Box(
                        Modifier.fillMaxHeight().fillMaxWidth(transfer.progress.coerceIn(0.02f, 1f))
                            .background(MiuixTheme.colorScheme.primary),
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                caption, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            )
            if (item.own) {
                Spacer(Modifier.width(5.dp))
                SendStatusIcon(item.sendState)
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes / 1024.0
    var index = 0
    while (value >= 1024 && index < units.lastIndex) {
        value /= 1024
        index++
    }
    return String.format(Locale.US, "%.1f %s", value, units[index])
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
