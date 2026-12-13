package ui

import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import top.yukonga.miuix.kmp.basic.TextField
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.NavigationRail
import top.yukonga.miuix.kmp.basic.NavigationRailItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.AccountsSync
import top.yukonga.miuix.kmp.icon.symbol.AppSettings
import top.yukonga.miuix.kmp.icon.symbol.Computer
import top.yukonga.miuix.kmp.icon.symbol.Send
import top.yukonga.miuix.kmp.window.WindowDialog
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import core.LocalTransfer

private val PageTitles = listOf("设备", "流转", "账户", "设置", "控制", "消息", "通道自检")

@Composable
fun App(state: AppUiState) {
    // Account / Engine 里的字段是普通 @Volatile，不是 Compose state：
    // 这里读一次 revision，任何数据变化才会真的触发重组。
    // 少了这一行，点登录后按钮不会变成「正在登录…」，登录成功也不会切到已登录界面。
    state.revision
    val behavior = MiuixScrollBehavior()
    Row(modifier = Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background)) {
        Box(modifier = Modifier.fillMaxHeight()) {
        NavigationRail(
            expanded = true,
            modifier = Modifier.fillMaxHeight(),
            header = {
                Column(modifier = Modifier.padding(start = 20.dp, top = 18.dp, bottom = 10.dp)) {
                    Text("Demu 互联", style = MiuixTheme.textStyles.title4)
                    Text(
                        "局域网直连 · 跨网走 iroh",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            },
        ) {
            NavigationRailItem(
                selected = state.page == 0,
                onClick = { state.page = 0 },
                icon = MiuixIcons.Symbol.Computer.toImageVector(),
                label = "设备",
            )
            NavigationRailItem(
                selected = state.page == 1,
                onClick = { state.page = 1 },
                icon = MiuixIcons.Symbol.Send.toImageVector(),
                label = if (state.notices.unread > 0) "流转 · ${state.notices.unread}" else "流转",
            )
            // 控制页只在有会话时出现：没连设备时不占导航位。
            if (state.screen != null) {
                NavigationRailItem(
                    selected = state.page == 4,
                    onClick = { state.page = 4 },
                    icon = MiuixIcons.Symbol.Computer.toImageVector(),
                    label = "控制",
                )
            }
            NavigationRailItem(
                selected = state.page == 6,
                onClick = { state.page = 6 },
                icon = MiuixIcons.Symbol.AccountsSync.toImageVector(),
                label = "自检",
            )
            NavigationRailItem(
                selected = state.page == 3,
                onClick = { state.page = 3 },
                icon = MiuixIcons.Symbol.AppSettings.toImageVector(),
                label = "设置",
            )
            // 给底部账户卡留出位置，避免被压在最后一项上
            Spacer(Modifier.height(66.dp))
        }
        AccountChip(state, Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp))
        }

        Scaffold(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            topBar = {
                TopAppBar(
                    title = PageTitles[state.page],
                    largeTitle = PageTitles[state.page],
                    subtitle = when (state.page) {
                        0 -> "已连接 ${state.onlineCount} 台设备"
                        1 -> "文件与消息，一个地方看"
                        2 -> "设备跟账号走，换电脑不用重配"
                        4 -> state.screenPeerName.ifBlank { "远程控制" }
                        5 -> "短信与通知，端到端加密"
                        6 -> "每条通道都真连一次，不通就说清原因"
                        else -> "接收、权限与外观"
                    },
                    expandable = true,
                    scrollBehavior = behavior,
                    defaultWindowInsetsPadding = false,
                )
            },
        ) { padding ->
            when (state.page) {
                0 -> DevicesSplit(state, padding)
                4 -> {
                    // 控制页要撑满剩余高度，不能塞进 LazyColumn（纵向无约束会让 fillMaxSize 失效）。
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(padding)
                            .padding(start = 22.dp, end = 22.dp, top = 6.dp, bottom = 20.dp),
                    ) {
                        ScreenPage(state)
                    }
                }
                6 -> {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(padding)
                            .padding(start = 22.dp, end = 22.dp, top = 6.dp, bottom = 20.dp),
                    ) {
                        SelfCheckPage(state)
                    }
                }
                else -> {
                    val listState = rememberLazyListState()
                    Box(
                        modifier = Modifier.fillMaxSize().padding(padding),
                        contentAlignment = Alignment.TopStart,
                    ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            // 桌面是宽屏，手机上正好占满的卡片到这里会拉成一条长带；
                            // 限宽后视觉上接近 Miuix 在手机上的比例。
                            .widthIn(max = when (state.page) { 2 -> 520.dp; 4 -> 1600.dp; else -> 680.dp })
                            .fillMaxWidth()
                            .fillMaxHeight()
                            .nestedScroll(behavior.nestedScrollConnection),
                        contentPadding = PaddingValues(start = 22.dp, end = 22.dp, top = 6.dp, bottom = 28.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        when (state.page) {
                            1 -> flowPage(state)
                            2 -> accountPage(state)
                            else -> settingsPage(state)
                        }
                    }
                    }
                }
            }
        }

        // 第三栏：控制页专属。离开控制页这块就消失，不占别的页面的位置。
        val sideSession = state.screen
        val previewSide = System.getenv("DEMU_SHOT_SIDE") == "1"
        if (state.page == 4 && (sideSession != null || previewSide)) {
            ControlSidebarRail(
                state = state,
                peerId = sideSession?.peerId ?: "preview",
                peerName = sideSession?.peerName ?: "Redmi Note 12 Turbo",
                modifier = Modifier.width(340.dp).fillMaxHeight(),
            )
        }
    }

    if (state.showNearby) NearbyDialog(state)
    if (state.pairing) PairCodeDialog(state)
}

// ---------------- 设备页 ----------------

private fun androidx.compose.foundation.lazy.LazyListScope.devicesPage(state: AppUiState) {
    item { ThisComputerCard(state) }
    item { SectionLabel("已配对设备") }
    if (state.peers.isEmpty()) {
        item { EmptyCard("还没有配对设备", "让手机打开 Demu 互联，会自动出现在下面") }
    } else {
        items(state.peers) { peer -> PeerRow(peer, state) }
    }
    item {
        Button(
            onClick = { state.showNearby = true },
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            colors = ButtonDefaults.buttonColorsPrimary(),
        ) {
            Text("添加设备")
        }
    }
}

@Composable
private fun ThisComputerCard(state: AppUiState) {
    Card(insideMargin = PaddingValues(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier.size(52.dp).clip(CircleShape).background(MiuixTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = MiuixIcons.Symbol.Computer.toImageVector(),
                    contentDescription = null,
                    modifier = Modifier.size(26.dp),
                    tint = MiuixTheme.colorScheme.onPrimaryContainer,
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    state.localName,
                    style = MiuixTheme.textStyles.title4,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "ID ${state.localId}",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("这台电脑", style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.primary)
                Text("Windows", style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.padding(start = 6.dp, top = 4.dp),
    )
}

/**
 * 侧边栏底部的账户卡：头像 + 名字，点一下进账户页。
 *
 * 「账户」原来和设置平级占一个导航位，但它是低频入口，做成头像卡更接近系统应用的习惯，
 * 也省掉一行导航。
 */
@Composable
private fun AccountChip(state: AppUiState, modifier: Modifier = Modifier) {
    val user = state.account.user
    val signedIn = user != null
    val name = user?.nickname?.ifBlank { user.username } ?: "未登录"
    val subtitle = if (signedIn) {
        user?.email?.ifBlank { user.username }.orEmpty()
    } else {
        "点此登录账号"
    }
    Row(
        modifier = modifier
            .width(212.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(MiuixTheme.colorScheme.secondaryContainer)
            .clickable { state.page = 2 }
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(
                    if (signedIn) MiuixTheme.colorScheme.primary
                    else MiuixTheme.colorScheme.background
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (signedIn) {
                Text(
                    name.take(1).uppercase(),
                    style = MiuixTheme.textStyles.title4,
                    color = MiuixTheme.colorScheme.onPrimary,
                )
            } else {
                Icon(
                    imageVector = MiuixIcons.Symbol.AccountsSync.toImageVector(),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        Spacer(Modifier.width(9.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                name,
                style = MiuixTheme.textStyles.footnote1,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PeerRow(peer: core.PeerView, state: AppUiState) {
    Card(insideMargin = PaddingValues(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(
                        if (peer.online) MiuixTheme.colorScheme.primaryContainer
                        else MiuixTheme.colorScheme.secondaryContainer,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    peer.name.take(1),
                    style = MiuixTheme.textStyles.title4,
                    color = if (peer.online) MiuixTheme.colorScheme.onPrimaryContainer
                    else MiuixTheme.colorScheme.onSecondaryContainer,
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        peer.name,
                        style = MiuixTheme.textStyles.body1,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (peer.source == "account") {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "账号",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.primary,
                        )
                    }
                }
                Text(
                    buildString {
                        append(if (peer.online) "在线" else "离线")
                        if (peer.link.isNotEmpty()) append(" · ${peer.link}")
                        if (peer.ip.isNotEmpty()) append(" · ${peer.ip}")
                    },
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            if (peer.online && peer.battery >= 0) {
                Text(
                    buildString {
                        append(peer.battery)
                        append("%")
                        if (peer.charging) append(" 充电中")
                    },
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Spacer(Modifier.width(10.dp))
            }
            if (peer.online) {
                TextButton(
                    text = if (state.screenPeerId == peer.id && state.screen != null) "控制中" else "控制",
                    onClick = { if (peer.online) state.startScreen(peer) },
                )
                Spacer(Modifier.width(10.dp))
            }
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (peer.online) Color(0xFF34C759) else MiuixTheme.colorScheme.disabledOnSurface),
            )
        }
    }
}

@Composable
internal fun EmptyCard(title: String, summary: String) {
    Card(insideMargin = PaddingValues(24.dp)) {
        Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, style = MiuixTheme.textStyles.body1)
            Spacer(Modifier.height(4.dp))
            Text(
                summary,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

// ---------------- 传输页 ----------------

/**
 * 流转页：文件和消息本来就都是「内容从一端流到另一端」，
 * 分两个导航项等于让用户在两套一模一样的空状态之间来回切。这里合成一个页，顶部切页签。
 */
private fun androidx.compose.foundation.lazy.LazyListScope.flowPage(state: AppUiState) {
    item { FlowTabs(state) }
    when (state.flowTab) {
        0 -> transfersPage(state)
        1 -> messagesPage(state)
        else -> noticesPage(state)
    }
}

/** 通知页：手机通知和电脑事件都在这里，点一条就跳到那台手机。 */
private fun androidx.compose.foundation.lazy.LazyListScope.noticesPage(state: AppUiState) {
    val center = state.notices
    if (!center.phoneToPc) {
        item { EmptyCard("手机通知同步已关闭", "到「设置 → 通知」里打开「手机通知到电脑」") }
        return
    }
    if (center.items.isEmpty()) {
        item { EmptyCard("还没有通知", "手机上的通知会出现在这里，点一条就能直接看那台手机") }
        return
    }
    item {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("${center.items.size} 条通知")
            Spacer(Modifier.weight(1f))
            TextButton(text = "全部已读", onClick = { center.markAllRead() })
            Spacer(Modifier.width(8.dp))
            TextButton(text = "清空", onClick = { center.clear() })
            Spacer(Modifier.width(10.dp))
        }
    }
    items(center.items) { notice -> NoticeRow(notice, state) }
}

@Composable
private fun NoticeAvatar(notice: core.DeskNotice) {
    val bitmap = remember(notice.id, notice.appIcon) {
        runCatching {
            if (notice.appIcon.isBlank()) return@runCatching null
            val bytes = java.util.Base64.getDecoder().decode(notice.appIcon)
            javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(bytes))?.toComposeImageBitmap()
        }.getOrNull()
    }
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MiuixTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(bitmap, contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)))
        } else {
            Text(
                notice.app.take(1).ifBlank { "通" },
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

@Composable
private fun NoticeRow(notice: core.DeskNotice, state: AppUiState) {
    Card(insideMargin = PaddingValues(16.dp), modifier = Modifier.clickable {
        state.notices.open(notice)
    }) {
        Row(verticalAlignment = Alignment.Top) {
            NoticeAvatar(notice)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        notice.app.ifBlank { "通知" },
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.primary,
                        maxLines = 1,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        clock(notice.at),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(notice.title.ifBlank { "（无标题）" }, style = MiuixTheme.textStyles.body1, maxLines = 2)
                if (notice.body.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        notice.body,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 3,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    if (notice.fromPhone) "来自 ${notice.deviceName.ifBlank { "手机" }} · 点开直接看画面"
                    else "电脑事件",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Spacer(Modifier.width(10.dp))
            Text("打开", style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun FlowTabs(state: AppUiState) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 2.dp)) {
        FlowTab("文件", state.flowTab == 0) { state.flowTab = 0 }
        FlowTab("消息", state.flowTab == 1) { state.flowTab = 1 }
        val unread = state.notices.unread
        FlowTab(if (unread > 0) "通知 $unread" else "通知", state.flowTab == 2) { state.flowTab = 2 }
    }
}

@Composable
private fun FlowTab(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(9.dp))
            .background(
                if (selected) MiuixTheme.colorScheme.primary
                else MiuixTheme.colorScheme.secondaryContainer,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    ) {
        Text(
            text,
            style = MiuixTheme.textStyles.footnote1,
            color = if (selected) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface,
        )
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.transfersPage(state: AppUiState) {
    item { DropZoneCard(state) }
    if (state.flowNotice.isNotBlank()) {
        item {
            Text(
                state.flowNotice,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
    val list = state.engine.files.transfers
    if (list.isEmpty()) {
        item { EmptyCard("还没有传输记录", "把文件拖进窗口，或点上面那块选文件") }
    } else {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionLabel("传输记录")
                Spacer(Modifier.weight(1f))
                TextButton(
                    text = "清掉已完成的",
                    onClick = { state.engine.files.clearFinished() },
                )
                Spacer(Modifier.width(10.dp))
            }
        }
        items(list) { item -> TransferRow(item, state) }
    }
}

@Composable
private fun DropZoneCard(state: AppUiState) {
    val target = state.engine.peers.firstOrNull { it.online && it.id == state.selectedPeerId }
        ?: state.engine.peers.firstOrNull { it.online }
    Card(insideMargin = PaddingValues(28.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = MiuixIcons.Symbol.Send.toImageVector(),
                contentDescription = null,
                modifier = Modifier.size(34.dp),
                tint = MiuixTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(10.dp))
            Text("把文件或文件夹拖到这里", style = MiuixTheme.textStyles.title4)
            Spacer(Modifier.height(4.dp))
            Text(
                if (target != null) "发给 ${target.name} · 局域网/打洞直连，不经过服务器"
                else "现在没有在线设备，连上手机就能发",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(
                    text = "选文件",
                    onClick = { state.sendFiles(state.pickFiles()) },
                )
                TextButton(
                    text = "选文件夹",
                    onClick = { state.pickFolder()?.let { dir -> state.sendFiles(listOf(dir)) } },
                )
            }
        }
    }
}

@Composable
private fun TransferRow(item: LocalTransfer, state: AppUiState) {
    val running = item.status == LocalTransfer.Status.TRANSFERRING
    Card(insideMargin = PaddingValues(16.dp)) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(item.name, style = MiuixTheme.textStyles.body1, maxLines = 1)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        buildString {
                            append(if (item.direction == LocalTransfer.Direction.RECEIVE) "接收" else "发送")
                            append(" · ")
                            append(formatSize(item.totalBytes))
                            when {
                                running && item.speedBps > 0 -> {
                                    append(" · ")
                                    append(formatSize(item.speedBps))
                                    append("/s")
                                }
                                item.status == LocalTransfer.Status.DONE -> append(" · 已完成")
                                item.message.isNotBlank() -> {
                                    append(" · ")
                                    append(item.message)
                                }
                            }
                        },
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 2,
                    )
                }
                when {
                    item.status == LocalTransfer.Status.DONE -> Text(
                        "已保存",
                        style = MiuixTheme.textStyles.footnote1,
                        color = Color(0xFF34C759),
                    )
                    running -> Text(
                        "${item.percent()}%",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.primary,
                    )
                    item.status == LocalTransfer.Status.FAILED -> Text(
                        "失败",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.primary,
                    )
                    item.status == LocalTransfer.Status.CANCELED -> Text(
                        "已取消",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    item.status == LocalTransfer.Status.PAUSED -> Text(
                        "已暂停",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
            if (running || item.status == LocalTransfer.Status.WAITING || item.status == LocalTransfer.Status.PAUSED) {
                Spacer(Modifier.height(10.dp))
                ProgressBar(item.progress)
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    buildString {
                        append("来自 ${item.peerName.ifBlank { "未知设备" }} · ${clock(item.startedAt)}")
                        item.folder?.let { append(" · 文件夹 $it") }
                    },
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f),
                )
                if ((running || item.status == LocalTransfer.Status.WAITING) &&
                    item.direction == LocalTransfer.Direction.SEND
                ) {
                    TextButton(text = "暂停", onClick = { state.engine.files.pause(item.id) })
                }
                if (running || item.status == LocalTransfer.Status.WAITING || item.status == LocalTransfer.Status.PAUSED) {
                    TextButton(text = "取消", onClick = { state.engine.files.cancel(item.id) })
                }
                if (item.status == LocalTransfer.Status.PAUSED) {
                    TextButton(text = "继续", onClick = { state.engine.files.resume(item.id) })
                }
                if (item.status == LocalTransfer.Status.FAILED && item.source != null) {
                    TextButton(text = "重试", onClick = { state.engine.files.retry(item.id) })
                }
                if (item.status == LocalTransfer.Status.DONE) {
                    TextButton(text = "打开文件夹", onClick = { state.engine.files.openFolder(item.savedPath) })
                }
            }
        }
    }
}

@Composable
private fun ProgressBar(progress: Float) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(CircleShape)
            .background(MiuixTheme.colorScheme.secondaryContainer),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(progress.coerceIn(0f, 1f))
                .fillMaxHeight()
                .clip(CircleShape)
                .background(MiuixTheme.colorScheme.primary),
        )
    }
}

// ---------------- 设置页 ----------------

private fun androidx.compose.foundation.lazy.LazyListScope.settingsPage(state: AppUiState) {
    item { SectionLabel("这台电脑") }
    item {
        Card(insideMargin = PaddingValues(6.dp)) {
            SettingRow("设备名称", state.localName)
            SettingRow("设备 ID", state.localId, last = true)
        }
    }
    item { SectionLabel("通知") }
    item {
        Card(insideMargin = PaddingValues(6.dp)) {
            SwitchRow(
                "手机通知到电脑",
                "手机上收到的通知弹到这个电脑的通知中心，点一下就能看画面",
                state.notices.phoneToPc,
            ) { state.notices.setPhoneToPc(it) }
            SwitchRow(
                "电脑通知到手机",
                "传输完成、设备上线这类事件推到手机通知栏",
                state.notices.pcToPhone,
            ) { state.notices.setPcToPhone(it) }
            SwitchRow(
                "点通知自动镜像",
                "顺手把对应应用打开并拉画面；关掉就只定位到设备",
                state.notices.autoMirror,
                last = true,
            ) { state.notices.setAutoMirror(it) }
        }
    }
    item { SectionLabel("接收") }
    item {
        Card(insideMargin = PaddingValues(6.dp)) {
            SettingRow("保存到", state.receiveDir)
            SwitchRow("自动接收文件", "对方发起传输时不再询问", state.autoAccept) {
                state.autoAccept = it
                state.engine.autoAccept = it
            }
            SwitchRow("剪贴板同步", "两台设备复制即互通", state.clipboardSync, last = true) {
                state.clipboardSync = it
                state.engine.clipboardSync = it
            }
        }
    }
    item { SectionLabel("USB 数据线") }
    item {
        Card(insideMargin = PaddingValues(6.dp)) {
            SettingRow("状态", state.engine.usbStatus)
            SettingRow(
                "用途",
                "插着线时优先走数据线：不占 Wi-Fi、延迟最低；拔掉自动回落",
                last = true,
            )
        }
    }
    item {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(text = "重新检测", onClick = { state.engine.rescanUsb() })
            Text(
                "手机需要打开「USB 调试」，并在弹窗里点允许",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
        }
    }
    item { SectionLabel("跨网（iroh）") }
    item {
        Card(insideMargin = PaddingValues(6.dp)) {
            SettingRow(
                "内核状态",
                when {
                    state.engine.irohReady -> "就绪 · 可跨网直连"
                    else -> "未加载（仅局域网）"
                },
            )
            SettingRow("节点 ID", state.engine.irohNodeId?.take(16)?.plus("…") ?: "—")
            SettingRow("本机端口", if (state.engine.port > 0) "${state.engine.port}" else "—")
            SwitchRow("开机自启", "开机后在托盘常驻", state.startOnBoot) {
                val next = it
                // 这里必须落到系统里（Windows 注册表 Run / Linux autostart），
                // 只改内存里的开关等于骗人，重启就没了。
                kotlin.concurrent.thread(isDaemon = true) {
                    val ok = Startup.set(next)
                    state.startOnBoot = if (ok) next else Startup.isEnabled()
                    state.bump()
                }
            }
        }
    }
    item { SectionLabel("自建中转") }
    item { RelayCard(state) }
    item { SectionLabel("关于与更新") }
    item { UpdateCard(state) }
}

/**
 * 自建 iroh-relay 配置。
 *
 * 官方 relay 在国内经常连不上，跨网就永远停在「打洞中」，这时候必须有自己的中转。
 * 地址必须在端点 bind 之前生效，所以保存后要重启应用。
 */
/**
 * 在线更新卡片。
 *
 * 一眼能看清三件事：现在是什么版本、远端有没有更新、下一步该点哪个按钮。
 * 下载走断点续传，装的时候 Inno 静默跑完自己起回来，不用再去找安装包。
 */
@Composable
private fun UpdateCard(state: AppUiState) {
    val up = state.updater
    val phase = up.phase
    Card(insideMargin = PaddingValues(16.dp)) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Demu 互联", style = MiuixTheme.textStyles.title4)
                    Spacer(Modifier.height(3.dp))
                    Text(
                        up.currentLabel,
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                up.status,
                style = MiuixTheme.textStyles.footnote2,
                color = when (phase) {
                    core.UpdatePhase.FAILED -> MiuixTheme.colorScheme.error
                    core.UpdatePhase.AVAILABLE, core.UpdatePhase.READY -> MiuixTheme.colorScheme.primary
                    else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
                },
            )
            if (phase == core.UpdatePhase.DOWNLOADING) {
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(progress = { up.progress })
            }
            if (phase == core.UpdatePhase.AVAILABLE && up.latest.notes.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    up.latest.notes,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                when (phase) {
                    core.UpdatePhase.DOWNLOADING -> TextButton(text = "暂停", onClick = {
                        up.cancel()
                        state.bump()
                    })
                    core.UpdatePhase.AVAILABLE -> TextButton(text = "下载更新", onClick = {
                        up.download()
                        state.bump()
                    })
                    core.UpdatePhase.READY -> TextButton(text = "立即重启并安装", onClick = {
                        up.install()
                    })
                    core.UpdatePhase.INSTALLING -> TextButton(
                        text = "正在安装…",
                        onClick = {},
                        enabled = false,
                    )
                    else -> TextButton(text = "检查更新", onClick = {
                        up.check()
                        state.bump()
                    })
                }
                if (phase == core.UpdatePhase.FAILED || phase == core.UpdatePhase.READY ||
                    up.downloadedBytes > 0L
                ) {
                    TextButton(text = "打开文件夹", onClick = { up.openUpdatesFolder() })
                }
            }
        }
    }
}

@Composable
private fun RelayCard(state: AppUiState) {
    var text by remember { mutableStateOf(core.relayConfigText()) }
    var saved by remember { mutableStateOf(false) }
    Card(insideMargin = PaddingValues(16.dp)) {
        Column {
            Text("中转服务器", style = MiuixTheme.textStyles.title4)
            Spacer(Modifier.height(3.dp))
            Text(
                "一行一个地址，填多台会自动实测选最快的。保存后重启生效。",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            if (state.engine.relayPickInfo.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "实测：" + state.engine.relayPickInfo,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.height(10.dp))
            TextField(
                value = text,
                onValueChange = {
                    text = it
                    saved = false
                },
                label = "https://relay.example.com",
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (saved) {
                    Text(
                        "已保存 · 重启后生效",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.primary,
                        modifier = Modifier.align(Alignment.CenterVertically).padding(end = 12.dp),
                    )
                }
                Button(
                    onClick = {
                        core.saveRelayConfig(text)
                        saved = true
                    },
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) {
                    Text("保存")
                }
            }
        }
    }
}

@Composable
private fun SettingRow(title: String, value: String, last: Boolean = false) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = MiuixTheme.textStyles.body1, modifier = Modifier.weight(1f))
            Text(
                value,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
            )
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

@Composable
private fun SwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    last: Boolean = false,
    onChange: (Boolean) -> Unit,
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MiuixTheme.textStyles.body1)
                Text(
                    summary,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = checked, onCheckedChange = onChange)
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

// ---------------- 配对弹窗 ----------------

@Composable
private fun PairCodeDialog(state: AppUiState) {
    WindowDialog(
        show = state.pairing,
        title = "与新设备配对",
        summary = state.pairPeerName,
        onDismissRequest = { state.engine.cancelPairing(); state.bump() },
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
            ) {
                val code = state.pairCode.padStart(6, '0')
                listOf(code.take(3), code.drop(3)).forEach { group ->
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 4.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MiuixTheme.colorScheme.secondaryContainer)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(group, style = MiuixTheme.textStyles.title2, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(
                "在手机上输入这 6 位数字确认配对。配对码由两台设备的密钥协商产生，服务器看不到。",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            if (state.pairError.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(state.pairError, style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.error)
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                TextButton(
                    text = "取消",
                    onClick = { state.engine.cancelPairing(); state.bump() },
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = { state.engine.confirmPairing() },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) {
                    Text("完成")
                }
            }
        }
    }
}

@Composable
private fun NearbyDialog(state: AppUiState) {
    WindowDialog(
        show = state.showNearby,
        title = "附近设备",
        summary = if (state.nearby.isEmpty()) "正在搜索同一 Wi-Fi 下的设备…" else "在同一 Wi-Fi 下自动发现",
        onDismissRequest = { state.showNearby = false },
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (state.nearby.isEmpty()) {
                Text(
                    "让手机端打开 Demu 互联并停留在设备页，两台设备会互相广播身份。",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            } else {
                state.nearby.forEach { peer ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(peer.name, style = MiuixTheme.textStyles.body1, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                peer.ip,
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        Button(
                            onClick = {
                                state.showNearby = false
                                state.engine.pairWith(peer)
                            },
                            colors = ButtonDefaults.buttonColorsPrimary(),
                        ) {
                            Text("配对")
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            TextButton(text = "关闭", onClick = { state.showNearby = false }, modifier = Modifier.fillMaxWidth())
        }
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> String.format("%.2f GB", bytes / 1_000_000_000.0)
    bytes >= 1_000_000 -> String.format("%.1f MB", bytes / 1_000_000.0)
    bytes >= 1_000 -> String.format("%.1f KB", bytes / 1_000.0)
    else -> "$bytes B"
}