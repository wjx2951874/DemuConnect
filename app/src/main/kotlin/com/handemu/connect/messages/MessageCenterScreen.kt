package com.handemu.connect.messages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.provider.Settings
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
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Sms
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
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class MessageFilter(val label: String) {
    ALL("全部"), SMS("短信"), NOTIFICATION("通知"), CLIPBOARD("剪贴板")
}

@Composable
fun MessageCenterScreen(
    messages: List<FlowMessage>,
    state: MessageCenterState,
    onLogin: () -> Unit,
    onSend: (String) -> Unit,
    onRefresh: () -> Unit,
) {
    val scrollScope = rememberCoroutineScope()
    var filter by remember { mutableStateOf(MessageFilter.ALL) }
    var draft by remember { mutableStateOf("") }
    val filtered = remember(messages, filter) {
        messages.filter {
            when (filter) {
                MessageFilter.ALL -> true
                MessageFilter.SMS -> it.kind == FlowKind.SMS
                MessageFilter.NOTIFICATION -> it.kind == FlowKind.APP_NOTIFICATION
                MessageFilter.CLIPBOARD -> it.kind == FlowKind.CLIPBOARD
            }
        }
    }
    val listState = rememberLazyListState()
    val nearBottom by remember {
        derivedStateOf {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= listState.layoutInfo.totalItemsCount - 3
        }
    }
    var unseen by remember { mutableIntStateOf(0) }
    LaunchedEffect(filtered.size, filter) {
        if (nearBottom && filtered.isNotEmpty()) {
            listState.animateScrollToItem(filtered.size + 3)
            unseen = 0
        } else if (filtered.isNotEmpty()) unseen++
    }
    LaunchedEffect(filter) {
        if (filtered.isNotEmpty()) listState.scrollToItem(filtered.size + 3)
        unseen = 0
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Spacer(Modifier.height(4.dp))
        Card(Modifier.fillMaxWidth().clickable { if (!state.loggedIn) onLogin() else onRefresh() }) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).background(
                    if (state.loggedIn && !state.needsKey) Color(0xFF34C759) else Color(0xFFFF9F0A), CircleShape,
                ))
                Spacer(Modifier.width(9.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (state.loggedIn) "同账户消息中心 · ${state.deviceCount} 台设备" else "登录后开启设备消息群聊",
                        fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        when {
                            !state.loggedIn -> "短信、通知、剪贴板与手动文字，端到端加密流转"
                            state.needsKey -> "等待另一台已授权设备上线，自动交换加密密钥"
                            state.pending > 0 -> "${state.connection} · ${state.pending} 条待发送"
                            else -> "${state.connection} · 服务器仅保存密文"
                        },
                        fontSize = 11.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MessageFilter.entries.forEach { item ->
                val selected = filter == item
                Box(
                    Modifier.clip(RoundedCornerShape(12.dp))
                        .background(if (selected) MiuixTheme.colorScheme.primary.copy(alpha = 0.13f) else Color.Transparent)
                        .clickable { filter = item }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text(item.label, fontSize = 13.sp,
                        color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (!state.loggedIn || filtered.isEmpty()) {
                Column(
                    Modifier.fillMaxSize().padding(32.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(Icons.Filled.Notifications, null, Modifier.size(36.dp),
                        tint = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.25f))
                    Spacer(Modifier.height(16.dp))
                    Text(if (!state.loggedIn) "把每台设备装进同一个群聊" else "这里还没有消息",
                        fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (!state.loggedIn) "登录 Demu 账户后，设备产生的短信、通知和剪贴板会在这里按时间聚合。"
                        else "新短信和通知会自动出现，也可以在下方发送一段文字。",
                        fontSize = 12.sp, lineHeight = 19.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.52f),
                    )
                    if (!state.loggedIn) {
                        Spacer(Modifier.height(18.dp))
                        Button(onClick = onLogin) { Text("登录 Demu 账户") }
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 6.dp, bottom = 12.dp),
                ) {
                    itemsIndexed(filtered, key = { _, item -> item.id }) { index, item ->
                        val previous = filtered.getOrNull(index - 1)
                        val sameGroup = previous != null && previous.kind == item.kind &&
                            previous.sourceDeviceId == item.sourceDeviceId && previous.appPackage == item.appPackage &&
                            item.occurredAt - previous.occurredAt < 120_000 && !item.own
                        if (previous == null || !isSameDay(previous.occurredAt, item.occurredAt)) {
                            DateDivider(item.occurredAt)
                        }
                        MessageBubble(item, !sameGroup)
                    }
                }
                if (unseen > 0 && !nearBottom) {
                    Card(Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp).clickable {
                        scrollScope.launch {
                            if (filtered.isNotEmpty()) listState.animateScrollToItem(filtered.size + 3)
                        }
                        unseen = 0
                    }) {
                        Text("$unseen 条新消息", Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                            fontSize = 12.sp, color = MiuixTheme.colorScheme.primary)
                    }
                }
            }
        }
        if (state.loggedIn) {
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                TextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.weight(1f),
                    label = if (state.needsKey) "等待加密授权" else "发送到同账户设备",
                    enabled = !state.needsKey,
                    singleLine = false,
                )
                Spacer(Modifier.width(8.dp))
                IconButton(
                    onClick = { onSend(draft); draft = "" },
                    enabled = draft.isNotBlank() && !state.needsKey,
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, "发送", tint = MiuixTheme.colorScheme.primary)
                }
            }
        } else Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun DateDivider(timestamp: Long) {
    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
        Text(SimpleDateFormat("M月d日 E", Locale.CHINA).format(Date(timestamp)), fontSize = 11.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.4f))
    }
}

@Composable
private fun MessageBubble(item: FlowMessage, showHeader: Boolean) {
    if (item.kind == FlowKind.USER_TEXT && item.own) {
        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.End) {
            Card(Modifier.widthIn(max = 300.dp)) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(item.body, fontSize = 14.sp, lineHeight = 21.sp, color = MiuixTheme.colorScheme.primary)
                    Spacer(Modifier.height(3.dp))
                    Text(formatTime(item.occurredAt), Modifier.align(Alignment.End), fontSize = 10.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f))
                }
            }
        }
        return
    }
    val compact = item.kind == FlowKind.CLIPBOARD
    Row(Modifier.fillMaxWidth().padding(top = if (showHeader) 7.dp else 2.dp, bottom = 2.dp)) {
        if (showHeader) AppIcon(item) else Spacer(Modifier.width(44.dp))
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            if (showHeader) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(item.sourceName.ifBlank { "未知设备" }, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.68f))
                    Spacer(Modifier.width(7.dp))
                    Text(formatTime(item.occurredAt), fontSize = 10.sp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.36f))
                }
                Spacer(Modifier.height(4.dp))
            }
            Card(Modifier.fillMaxWidth(if (compact) 0.94f else 1f)) {
                Column(Modifier.padding(horizontal = 13.dp, vertical = if (compact) 8.dp else 11.dp)) {
                    Text(
                        when (item.kind) {
                            FlowKind.SMS -> "短信 · ${item.address.ifBlank { item.title }}"
                            FlowKind.APP_NOTIFICATION -> item.title.ifBlank { "应用通知" }
                            FlowKind.CLIPBOARD -> "同步了剪贴板"
                            FlowKind.USER_TEXT -> item.sourceName
                        },
                        fontSize = if (compact) 11.sp else 13.sp,
                        fontWeight = if (compact) FontWeight.Normal else FontWeight.SemiBold,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = if (compact) 0.52f else 0.9f),
                    )
                    if (item.body.isNotBlank()) {
                        Spacer(Modifier.height(3.dp))
                        Text(item.body, fontSize = if (compact) 12.sp else 14.sp,
                            lineHeight = if (compact) 18.sp else 21.sp,
                            maxLines = if (compact) 2 else 12, overflow = TextOverflow.Ellipsis,
                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = if (compact) 0.65f else 1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun AppIcon(item: FlowMessage) {
    val context = LocalContext.current
    val bitmap = remember(item.appPackage) {
        if (item.appPackage.isBlank()) null else runCatching {
            context.packageManager.getApplicationIcon(item.appPackage).toBitmap(96, 96, Bitmap.Config.ARGB_8888).asImageBitmap()
        }.getOrNull()
    }
    Box(Modifier.size(44.dp)) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(
            MiuixTheme.colorScheme.primary.copy(alpha = 0.09f),
        ), contentAlignment = Alignment.Center) {
            if (bitmap != null) {
                Image(bitmap, null, Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)), contentScale = ContentScale.Fit)
            } else {
                val icon: ImageVector = when (item.kind) {
                    FlowKind.SMS -> Icons.Filled.Sms
                    FlowKind.CLIPBOARD -> Icons.Filled.ContentPaste
                    else -> Icons.Filled.Notifications
                }
                Icon(icon, null, Modifier.size(22.dp), tint = MiuixTheme.colorScheme.primary)
            }
        }
        Box(Modifier.align(Alignment.BottomEnd).size(16.dp).background(MiuixTheme.colorScheme.surface, CircleShape),
            contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Smartphone, item.sourceName, Modifier.size(11.dp), tint = MiuixTheme.colorScheme.primary)
        }
    }
}

private fun formatTime(timestamp: Long): String = SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(timestamp))

private fun isSameDay(left: Long, right: Long): Boolean =
    SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(Date(left)) == SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(Date(right))
