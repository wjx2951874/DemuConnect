package com.handemu.connect

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlaySpinnerPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import androidx.compose.ui.input.nestedscroll.nestedScroll
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import com.handemu.connect.account.DemuAccount
import com.handemu.connect.account.DemuCloudDevice
import com.handemu.connect.account.DemuAccountState
import com.handemu.connect.pairing.PairedPeer
import com.handemu.connect.transfer.FileTransferState
import com.handemu.connect.transfer.IncomingFileOffer
import com.handemu.connect.sync.SyncedCode
import com.handemu.connect.sync.SyncedSms
import com.handemu.connect.pairing.PairingManager
import com.handemu.connect.pairing.PeerPermission
import com.handemu.connect.privilege.PrivilegeChannel
import com.handemu.connect.privilege.PrivilegeState
import com.handemu.connect.privilege.ShizukuRequestResult
import com.handemu.connect.ui.OnboardingScreen
import com.handemu.connect.ui.AccountScreen
import com.handemu.connect.ui.AppShell
import com.handemu.connect.ui.BAR_DEFAULT
import com.handemu.connect.ui.BAR_FLOATING
import com.handemu.connect.ui.BAR_GLASS
import kotlinx.coroutines.launch
import java.util.Locale
import com.handemu.connect.ui.DemuBottomSheet
import com.handemu.connect.ui.DevicesScreen
import com.handemu.connect.ui.DiagnosticsScreen
import com.handemu.connect.ui.ScreenControlScreen
import com.handemu.connect.ui.DeviceDetailScreen
import com.handemu.connect.ui.PairingScreen
import com.handemu.connect.ui.SystemControlSheet

/**
 * 远控页返回键的路由表。远控界面与 Activity 不在同一个作用域里，
 * 用一个文件级对象传递：route 非空即表示「现在在远控页，返回要特殊处理」。
 */
object RemoteBackRouter {
    /**
     * 参数 true 表示长按（退出远控），false 表示短按（把返回发给被控机）。
     */
    @Volatile var route: ((Boolean) -> Unit)? = null

    /** 长按已生效，这一次按键的 UP 要吞掉，否则退出页面后松手会再退一层。 */
    @Volatile var consumed: Boolean = false

    /** 离开远控页时清掉路由，并让 Activity 把未触发的长按计时器取消。 */
    @Volatile var onClear: (() -> Unit)? = null

    fun clear() {
        route = null
        // 故意不动 consumed：长按退出后这次按键还没松手，UP 仍要靠它吞掉。
        onClear?.invoke()
        onClear = null
    }
}

/**
 * 测试期开关：每次构建（versionCode 变化）都重走一遍引导，方便反复验界面。
 * 准备正式发版时改成 false，就恢复成「只第一次启动才出现」。
 */
private const val ONBOARDING_RESET_PER_BUILD = true

class MainActivity : ComponentActivity() {
    /** 从系统通知点进来的 intent。点通知时 App 通常已在后台，只会走 onNewIntent。 */
    private val launchIntent = kotlinx.coroutines.flow.MutableStateFlow<Intent?>(null)

    private val keyHandler = Handler(Looper.getMainLooper())
    private var backLongPress: Runnable? = null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (RemoteBackRouter.consumed) {
                if (event.action == KeyEvent.ACTION_UP) RemoteBackRouter.consumed = false
                return true
            }
            val route = RemoteBackRouter.route
            if (route != null) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (event.repeatCount == 0) {
                            backLongPress?.let { keyHandler.removeCallbacks(it) }
                            val hold = Runnable {
                                backLongPress = null
                                RemoteBackRouter.consumed = true
                                route(true)
                            }
                            backLongPress = hold
                            keyHandler.postDelayed(hold, 650)
                        }
                        return true
                    }
                    KeyEvent.ACTION_UP -> {
                        val hold = backLongPress
                        backLongPress = null
                        if (hold != null) {
                            keyHandler.removeCallbacks(hold)
                            route(false)
                        }
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun startKeepAliveService() = DemuKeepAliveService.start(this)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        launchIntent.value = intent
    }

    override fun onResume() {
        super.onResume()
        // 从 Shizuku 启动服务或授权返回时立即重查，不必杀掉 Demu 重进。
        (application as DemuApp).privilege.refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DLog.i(this, "onCreate")
        // 离开远控页时，把还没触发的长按计时器收掉，避免 650ms 后误退一层。
        RemoteBackRouter.onClear = {
            backLongPress?.let { keyHandler.removeCallbacks(it) }
            backLongPress = null
        }
        launchIntent.value = intent
        enableEdgeToEdge()
        startKeepAliveService()
        setContent {
            val pendingLaunch by launchIntent.collectAsState()
            var themeMode by remember { mutableStateOf("system") }
            val controller = remember(themeMode) {
                ThemeController(
                    when (themeMode) {
                        "light" -> ColorSchemeMode.Light
                        "dark" -> ColorSchemeMode.Dark
                        else -> ColorSchemeMode.System
                    }
                )
            }
            // Miuix 弹层内部会注册 NavigationBackHandler；没有 root owner 会直接 checkNotNull 崩溃。
            // HyperFlow 由 NavDisplay 提供这个 owner，Connect 没有导航栈，必须自己补一个 root。
            val navigationEventOwner = rememberNavigationEventDispatcherOwner(parent = null)
            CompositionLocalProvider(
                LocalNavigationEventDispatcherOwner provides navigationEventOwner,
            ) {
                MiuixTheme(controller = controller) {
                    DemuConnectApp(
                        themeMode,
                        onThemeModeChange = { themeMode = it },
                        launchIntent = pendingLaunch,
                        onLaunchConsumed = { launchIntent.value = null },
                    )
                }
            }
        }
    }
}

private const val SCREEN_PREFIX = "屏幕控制:"

private val bottomTabs = listOf(
    "消息" to Icons.Filled.Home,
    "设备" to Icons.Filled.Devices,
    "设置" to Icons.Filled.Settings,
)

@Composable
private fun DemuConnectApp(
    themeMode: String,
    onThemeModeChange: (String) -> Unit,
    launchIntent: Intent? = null,
    onLaunchConsumed: () -> Unit = {},
) {
    var tab by remember { mutableIntStateOf(0) }
    var detail by remember { mutableStateOf<String?>(null) }
    /** 从系统通知点进来时要定位的消息 id。 */
    var highlightFlowId by remember { mutableStateOf<String?>(null) }

    // 「更多」面板针对哪台设备。必须声明在这个 Composable 里：
    // 设备详情页和底部面板都在这个作用域内用它。
    var moreFor by remember { mutableStateOf<PairedPeer?>(null) }
    var webConsoleOpen by remember { mutableStateOf(false) }
    // Android 13 以下没有“柔光玻璃”选项，默认走“默认”导航。
    var barMode by remember { mutableIntStateOf(if (Build.VERSION.SDK_INT >= 33) BAR_GLASS else BAR_DEFAULT) }
    val context = LocalContext.current.applicationContext
    val app = context as DemuApp
    val account = app.account
    val pairing = app.pairing

    // 首次启动先走引导：提升权限 → 登录（可跳过）→ 权限清单。
    // 标记存在 SharedPreferences，之后不再打扰。
    val onboardPrefs = remember { context.getSharedPreferences("demu_onboarding", android.content.Context.MODE_PRIVATE) }
    // 装的是新版本的包时，把「已完成引导」作废一次，测试期每次构建都能从头看。
    var onboarded by remember {
        val done = onboardPrefs.getBoolean("done", false)
        val seenVersion = onboardPrefs.getInt("version", 0)
        val stillCurrent = !ONBOARDING_RESET_PER_BUILD || seenVersion == BuildConfig.VERSION_CODE
        mutableStateOf(done && stillCurrent)
    }
    if (!onboarded) {
        OnboardingScreen(
            privilege = app.privilege,
            account = account,
            loggedIn = account.state.value.loggedIn,
            onFinish = { openLogin ->
                onboardPrefs.edit()
                    .putBoolean("done", true)
                    .putInt("version", BuildConfig.VERSION_CODE)
                    .apply()
                onboarded = true
                // 引导里点「去登录」必须真的打开登录页：账户页是 detail 二级页，
                // 只切 tab 是看不到它的（这是之前点了没反应的原因）。
                if (openLogin && !account.state.value.loggedIn) detail = "账户登录"
            },
        )
        return
    }

    LaunchedEffect(launchIntent) {
        val value = launchIntent ?: return@LaunchedEffect
        val peer = value.getStringExtra(com.handemu.connect.messages.FlowNotifier.EXTRA_MIRROR_PEER)
        val flowId = value.getStringExtra(com.handemu.connect.messages.FlowNotifier.EXTRA_OPEN_FLOW)
        val openApp = value.getStringExtra(com.handemu.connect.messages.FlowNotifier.EXTRA_OPEN_APP_PKG)
        val clickKey = value.getStringExtra(com.handemu.connect.messages.FlowNotifier.EXTRA_CLICK_KEY)
        when {
            !openApp.isNullOrBlank() && !peer.isNullOrBlank() -> {
                // 有通知 key 就走精确路径：让对方自己点开那条通知，直接进对应会话。
                if (!clickKey.isNullOrBlank()) {
                    app.system.notificationClickOn(peer, clickKey, openApp)
                    Toast.makeText(context, "已让对方点开那条通知", Toast.LENGTH_SHORT).show()
                } else {
                    app.system.appStartOn(peer, openApp)
                    Toast.makeText(context, "已让对方打开该应用", Toast.LENGTH_SHORT).show()
                }
            }
            !peer.isNullOrBlank() -> {
                // 通知上的「镜像对方」：直接进那台设备的屏幕控制页。
                tab = 1
                detail = SCREEN_PREFIX + peer
            }
            !flowId.isNullOrBlank() -> {
                tab = 0
                detail = null
                highlightFlowId = flowId
            }
        }
        onLaunchConsumed()
    }
    val localNetworkPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        DLog.i(context, "local network permission granted=$granted")
        if (granted) pairing.refreshAfterPermission()
    }
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> DLog.i(context, "notification permission granted=$granted") }
    var smsGranted by remember { mutableStateOf(app.smsSync.hasPermission()) }
    val smsPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        smsGranted = result[Manifest.permission.READ_SMS] == true
        if (smsGranted) app.smsSync.refresh()
    }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        // Android 16+ 的局域网权限：不请求时 UDP 广播/NSD 可能被系统拒绝。
        if (Build.VERSION.SDK_INT >= 36 &&
            context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            localNetworkPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }
    val accountState by account.state.collectAsState()
    val peers by pairing.peers.collectAsState()
    val remoteInfos by pairing.remoteInfo.collectAsState()
    val connectedPeers by pairing.connected.collectAsState()
    val linkModes by pairing.linkModes.collectAsState()
    val peerGrants by pairing.peerGrants.collectAsState()
    val sysControl by app.system.ui.collectAsState()
    val webConsole by app.web.state.collectAsState()
    val grants by pairing.grants.collectAsState()
    val relayOnline by pairing.relayReachable.collectAsState()
    val linkStatus by pairing.linkStatus.collectAsState()
    val selfRelay by pairing.selfRelay.collectAsState()
    val p2pInfo by pairing.p2pInfo.collectAsState()
    val diagnostics by pairing.diagnostics.collectAsState()
    val fileTransfers by app.transfers.transfers.collectAsState()
    val incomingFile by app.transfers.incoming.collectAsState()
    val smsMessages by app.smsSync.messages.collectAsState()
    val smsCodes by app.smsSync.codes.collectAsState()
    val smsEnabled by app.smsSync.enabled.collectAsState()
    val flowMessages by app.messageCenter.messages.collectAsState()
    // 通知流转的两个独立开关：上报（本机→对方）和提醒（对方→本机通知栏）。
    var notifyForward by remember {
        mutableStateOf(com.handemu.connect.messages.FlowNotifier.forwardEnabled(context))
    }
    var notifyBanner by remember {
        mutableStateOf(com.handemu.connect.messages.FlowNotifier.bannerEnabled(context))
    }
    val notifyAppList by app.notifyApps.apps.collectAsState()
    val messageState by app.messageCenter.state.collectAsState()
    val clipboardEnabled by app.clipboardSync.enabled.collectAsState()
    val shizukuEnabled by app.clipboardSync.shizukuEnabled.collectAsState()
    val shizukuAvailable by app.clipboardSync.shizukuAvailable.collectAsState()
    val shizukuAuthorized by app.clipboardSync.shizukuAuthorized.collectAsState()
    val privilegeState by app.privilege.state.collectAsState()
    val screenState by app.screen.state.collectAsState()
    LaunchedEffect(screenState.sharingMessage) {
        val text = screenState.sharingMessage
        if (text.isNotBlank()) {
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
            // 弹完就清空。以前消息一直留在状态里，重进页面 / 任意重组都会再弹一次，
            // 看起来就像“什么都没做却一直提示连接被关闭”。
            app.screen.clearSharingMessage()
        }
    }
    LaunchedEffect(Unit) {
        if (app.smsSync.hasPermission()) app.smsSync.refresh()
    }
    // Android 10 起后台读剪贴板受限，监听放在前台 Activity 的组合生命周期里。
    DisposableEffect(Unit) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            val text = runCatching {
                clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
            }.getOrNull().orEmpty()
            if (text.isNotBlank()) app.clipboardSync.onLocalClipboard(text)
        }
        clipboard.addPrimaryClipChangedListener(listener)
        onDispose { clipboard.removePrimaryClipChangedListener(listener) }
    }

    // 未登录也保留首页入口：首页 / 设备 / 设置。
    val tabs = bottomTabs
    val tabIndex = tab
    val appScope = rememberCoroutineScope()
    pairing.onPeerRemoved = { peerId ->
        if (accountState.loggedIn) {
            appScope.launch {
                // 两步彼此独立：旧接口失败也不能跳过消息成员撤销与密钥轮换。
                runCatching { account.removeCloudDevice(peerId) }
                    .onFailure { DLog.i(context, "cloud device delete failed: ${it.message}") }
                runCatching { app.messageCenter.revokeDevice(peerId) }
                    .onFailure { DLog.i(context, "message device revoke failed: ${it.message}") }
            }
        }
    }
    val visiblePeers = peers.filter { peer ->
        if (accountState.loggedIn) {
            peer.owner == accountState.accountId || peer.owner == "local"
        } else {
            peer.owner == "local"
        }
    }
    // 登录后默认就把这台机器挂到网页控制台上线，用户在网页端直接能看到，
    // 不需要再进「网页控制台」手动点一次上线。手动下线后本次运行不再自动拉起。
    LaunchedEffect(accountState.loggedIn, accountState.accountId) {
        if (accountState.loggedIn && accountState.accountId.isNotBlank()) {
            app.web.autoStart()
        }
    }
    LaunchedEffect(accountState.loggedIn, accountState.accountId) {
        if (accountState.loggedIn && accountState.accountId.isNotBlank()) {
            pairing.moveLocalTo(accountState.accountId)
            runCatching { pairing.mergeCloudDevices(account.listCloudDevices()) }
                .onFailure { DLog.i(context, "cloud devices pull failed: ${it.message}") }
        }
    }
    LaunchedEffect(accountState.loggedIn, accountState.accountId, visiblePeers) {
        if (accountState.loggedIn && visiblePeers.isNotEmpty()) {
            runCatching {
                account.syncCloudDevices(
                    listOf(app.pairing.selfCloudDevice()) + visiblePeers.map { peer ->
                        DemuCloudDevice(
                            id = peer.id,
                            name = peer.name,
                            publicKey = peer.publicKey,
                            lastIp = peer.lastIp,
                            lastPort = peer.lastPort,
                            pairedAt = peer.pairedAt,
                        )
                    }
                )
            }.onFailure { DLog.i(context, "cloud devices sync failed: ${it.message}") }
        }
    }
    val topBarScroll = MiuixScrollBehavior()
    // 顶栏在所有 tab 之间共用一个滚动行为：上一个页面滚到只剩小标题时，
    // 切到新页面会继承折叠位置（用户看到「设置」只有居中一行小字就是为了这个）。
    // 每次换页把偏移清零，大标题重新展开。
    LaunchedEffect(tab, detail) {
        topBarScroll.state.heightOffset = 0f
        topBarScroll.state.contentOffset = 0f
    }
    // 这里不再手动把折叠量清零：大标题高度是测量后才有的，测量前把 offset 归零会让
    // 折叠比例算成 0/0，Miuix 于是把「小标题 + 大标题」两张都以全不透明画出来，
    // 就是你看到的双标题。滚动状态交给 Miuix 自己维护即可。
    // 设备详情页的标题用设备名，不要再把内部路由串显示出来。
    val pageTitle = when {
        detail == null -> tabs[tabIndex].first
        detail!!.startsWith(DEVICE_DETAIL_PREFIX) || detail!!.startsWith(SCREEN_PREFIX) -> {
            val id = detail!!.removePrefix(DEVICE_DETAIL_PREFIX).removePrefix(SCREEN_PREFIX)
            visiblePeers.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() } ?: "设备详情"
        }
        else -> detail!!
    }
    var detailOrigin by remember { mutableStateOf<String?>(null) }
    val goBack: () -> Unit = {
        val current = detail
        detail = when {
            current != null && current.startsWith(SCREEN_PREFIX) -> {
                // 离开控制页只移除界面，连接在应用级继续运行；结束使用页内明确按钮。
                DEVICE_DETAIL_PREFIX + current.removePrefix(SCREEN_PREFIX)
            }
            // 从哪个页面进来的就回哪个页面，不能一律跳到「已配对设备」。
            current != null && current.startsWith(DEVICE_DETAIL_PREFIX) -> detailOrigin
            else -> null
        }
    }
    // 二级页系统返回：优先回上级页面，不再直接 finish 整个 Activity。
    val inScreenControl = detail?.startsWith(SCREEN_PREFIX) == true
    BackHandler(enabled = detail != null && !inScreenControl) { goBack() }

    Scaffold(
        containerColor = MiuixTheme.colorScheme.surface,
        topBar = {
            // 账户页使用共享 DemuAccountPage / DemuAccountScreen 自带的 TopAppBar，
            // 外层不再叠一层，避免双标题栏。
            if (detail != "账户登录" && detail?.startsWith(SCREEN_PREFIX) != true) {
                // 一级 tab 和二级页都用大标题顶栏：默认只显示大标题，
                // 内容往上滚动后收缩成顶部小标题（Miuix 标准行为）。
                TopAppBar(
                    title = pageTitle,
                    largeTitle = pageTitle,
                    color = MiuixTheme.colorScheme.surface,
                    titleColor = MiuixTheme.colorScheme.onSurface,
                    largeTitleColor = MiuixTheme.colorScheme.onSurface,
                    scrollBehavior = topBarScroll,
                    navigationIcon = {
                        if (detail != null) {
                            IconButton(onClick = goBack) {
                                Icon(
                                    imageVector = MiuixIcons.Back,
                                    contentDescription = "返回",
                                    tint = MiuixTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    },
                )
            }
        },
    ) { innerPadding ->
        // HyperFlow 结构：Scaffold 在外，页面内容录制层和胶囊是同一内容 Box 的兄弟节点。
        // 这样玻璃采样坐标正确；弹窗宿主在 Scaffold 的 popupHost 槽，不会被录进 backdrop。
        AppShell(
            barMode = barMode,
            selected = tabIndex,
            tabs = tabs,
            showBar = detail == null,
            onSelect = { index ->
                DLog.i(context, "tab click: index=$index current=$tab loggedIn=${accountState.loggedIn} detail=$detail")
                tab = index
                detail = null
            },
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    // 顶栏折叠按官方用法绑在内容容器上（而不是 Scaffold 本身），
                    // 页面里的 verticalScroll 会把滚动量派发到这里。
                    .nestedScroll(topBarScroll.nestedScrollConnection)
            ) {
                if (detail == "诊断") {
                    DiagnosticsScreen(
                        events = diagnostics,
                        localHint = pairing.localHint(),
                        onBack = { detail = "已配对设备" },
                    )
                } else if (detail == "账户登录") {
                    AccountScreen(account = account, onBack = { detail = null })
                } else if (detail == "添加设备") {
                    PairingScreen(manager = pairing, onBack = { detail = null })
                } else if (detail == "已配对设备") {
                    DevicesScreen(
                        peers = visiblePeers,
                        loggedIn = accountState.loggedIn,
                        infos = remoteInfos,
                        connected = connectedPeers,
                        linkModes = linkModes,
                        relayOnline = relayOnline,
                        statuses = linkStatus,
                        selfRelay = selfRelay,
                        p2p = p2pInfo,
                        transfers = fileTransfers,
                        onAdd = { detail = "添加设备" },
                        onOpenDetail = { peer -> detailOrigin = "已配对设备"; detail = "设备详情:${peer.id}" },
                        onOpenSms = { detail = "短信同步" },
                        onSendFile = { peer, uri -> app.transfers.sendFile(peer.id, uri) },
                        onOpenScreen = { peer -> detail = SCREEN_PREFIX + peer.id },
                        onPlanned = { name ->
                            val hint = if (privilegeState.anyReady) {
                                "「$name」正在开发中"
                            } else {
                                "「$name」需要先开启 Shizuku 或 Root（设置 · 高级权限）"
                            }
                            Toast.makeText(context, hint, Toast.LENGTH_SHORT).show()
                        },
                    )
                } else if (detail != null && detail!!.startsWith(SCREEN_PREFIX)) {
                    val peerId = detail!!.removePrefix(SCREEN_PREFIX)
                    val peerName = visiblePeers.firstOrNull { it.id == peerId }?.name ?: "Android 设备"
                    LaunchedEffect(peerId) { app.screen.openViewer(peerId, peerName) }
                    DisposableEffect(screenState.peerId) {
                        RemoteBackRouter.route = { isLong ->
                            if (isLong) goBack() else app.screen.sendKey(4)
                        }
                        onDispose { RemoteBackRouter.clear() }
                    }
                    ScreenControlScreen(
                        state = screenState,
                        onSurface = { app.screen.attachSurface(it) },
                        onTouch = { action, x, y, id -> app.screen.sendTouch(action, x, y, id) },
                        onKey = { app.screen.sendKey(it) },
                        onMute = { app.screen.setMuted(it) },
                        onRetry = { app.screen.reconnectViewer(peerId, peerName) },
                        onStop = { app.screen.stopViewer(); detail = DEVICE_DETAIL_PREFIX + peerId },
                        onUnlock = { app.screen.unlockWithPin(it) },
                        onWake = { app.screen.wakeScreen() },
                        onSwipeTest = { app.screen.swipeTest() },
                        onBack = { detail = DEVICE_DETAIL_PREFIX + peerId },
                        linkMode = linkModes[screenState.peerId],
                    )
                } else if (detail != null && detail!!.startsWith(DEVICE_DETAIL_PREFIX)) {
                    val peerId = detail!!.removePrefix(DEVICE_DETAIL_PREFIX)
                    val peer = visiblePeers.firstOrNull { it.id == peerId }
                    if (peer == null) {
                        LaunchedEffect(peerId) { detail = "已配对设备" }
                    } else {
                        DeviceDetailScreen(
                            peer = peer,
                            info = remoteInfos[peer.id],
                            connected = connectedPeers.contains(peer.id),
                            linkMode = linkModes[peer.id],
                            relayOnline = relayOnline.contains(peer.id),
                            transfer = fileTransfers.lastOrNull { it.peerId == peer.id },
                            onRequestInfo = { pairing.requestDeviceInfo(peer.id) },
                            onSendFile = { uri -> app.transfers.sendFile(peer.id, uri) },
                            onOpenSms = { detail = "短信同步" },
                            onOpenScreen = { detail = SCREEN_PREFIX + peer.id },
                            onOpenReceived = { path -> app.transfers.openSaved(path) },
                            onOpenDiagnostics = { detail = "诊断" },
                            onOpenSystemControl = { app.system.open(peer.id, peer.name) },
                            onOpenMore = { moreFor = peer },
                            onTestIroh = {
                                val node = peer.node
                                if (node.isBlank()) {
                                    Toast.makeText(context, "对方还没有上报 node id：等它连上一次再来测", Toast.LENGTH_LONG).show()
                                } else {
                                    Toast.makeText(context, "正在测 iroh 直连…", Toast.LENGTH_SHORT).show()
                                    Thread {
                                        val result = com.handemu.connect.pairing.IrohLink.ping(app, node)
                                        val err = com.handemu.connect.pairing.IrohLink.lastError()
                                        val kernel = com.handemu.connect.NativeLink.available
                                        val diag = com.handemu.connect.pairing.IrohLink.diagnose()
                                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                                            val text = when {
                                                result.first != null && result.second.isNotEmpty() ->
                                                    "iroh：${result.first}｜RTT ${result.second.joinToString("/") { "$it" }}ms"
                                                result.first != null -> "iroh：${result.first}（通道没回 PONG）"
                                                !kernel -> "iroh：内核没加载进来（这个 ABI 的 .so 缺失）"
                                                err.isNotBlank() -> "iroh 失败：$err\n$diag\n对方=$node"
                                                else -> "iroh：连不上\n$diag\n对方=$node"
                                            }
                                            Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                                        }
                                    }.start()
                                }
                            },
                            grants = grants[peer.id] ?: PeerPermission.defaults(),
                            peerGrants = peerGrants[peer.id] ?: PeerPermission.defaults(),
                            onGrantChange = { permission, allowed ->
                                pairing.setAllowed(peer.id, permission, allowed)
                            },
                            onDelete = {
                                pairing.removePeer(peer.id)
                                detail = "已配对设备"
                            },
                        )
                    }
                } else if (detail != null) {
                    SecondaryPage(
                        title = detail!!,
                        onBack = { detail = null },
                        smsMessages = smsMessages,
                        smsCodes = smsCodes,
                        smsEnabled = smsEnabled,
                        smsGranted = smsGranted,
                        onRequestSmsPermission = {
                            smsPermission.launch(arrayOf(Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS))
                        },
                        onRefreshSms = { app.smsSync.refresh() },
                        notifyApps = notifyAppList,
                        onToggleNotifyApp = { pkg, enabled -> app.notifyApps.setEnabled(pkg, enabled) },
                        onSetAllNotifyApps = { enabled -> app.notifyApps.setAll(enabled) },
                    )
                } else when (tab) {
                    0 -> com.handemu.connect.messages.MessageCenterScreen(
                        messages = flowMessages,
                        state = messageState,
                        highlightId = highlightFlowId,
                        devices = remember(visiblePeers, connectedPeers, linkStatus, linkModes,
                            accountState.accountId, remoteInfos) {
                            visiblePeers.map { peer ->
                                val remote = remoteInfos[peer.id]
                                com.handemu.connect.messages.DeviceBadge(
                                    id = peer.id,
                                    computer = com.handemu.connect.system.DeviceKind.isComputer(remote),
                                    name = peer.name.takeIf { it.isNotBlank() }?.let {
                                        if (it.length > 14) it.take(13) + "…" else it
                                    } ?: "设备",
                                    online = connectedPeers.contains(peer.id),
                                    // 链路标签只在真的连着时才有意义：
                                    // 断开状态下残留的“局域网/直连”会让人以为还通着。
                                    link = if (connectedPeers.contains(peer.id)) {
                                        linkStatus[peer.id].orEmpty().ifBlank {
                                            linkModes[peer.id]?.label.orEmpty()
                                        }
                                    } else "",
                                )
                            }
                        },
                        transfers = fileTransfers,
                        onLogin = { detail = "账户登录" },
                        onSend = app.messageCenter::sendText,
                        onSendFile = { peerId, uri -> app.transfers.sendFile(peerId, uri) },
                        onSendImage = { peerId, uri ->
                            // 缩略图随消息秒到，原图走同一个 transferId 在后台补
                            val transferId = java.util.UUID.randomUUID().toString()
                            app.messageCenter.sendImage(peerId, uri, transferId)
                            app.transfers.sendFile(peerId, uri, transferId)
                        },
                        onOpenFile = { path -> app.transfers.openSaved(path) },
                        onRefresh = app.messageCenter::refresh,
                    )
                    1 -> DevicesPage(
                        peers = visiblePeers,
                        loggedIn = accountState.loggedIn,
                        infos = remoteInfos,
                        connected = connectedPeers,
                        linkModes = linkModes,
                        relayOnline = relayOnline,
                        statuses = linkStatus,
                        selfRelay = selfRelay,
                        p2p = p2pInfo,
                        transfers = fileTransfers,
                        onAdd = { detail = "添加设备" },
                        onOpenDetail = { peer -> detailOrigin = null; detail = "设备详情:${peer.id}" },
                        onOpenSms = { detail = "短信同步" },
                        onSendFile = { peer, uri -> app.transfers.sendFile(peer.id, uri) },
                        onOpenReceived = { path -> app.transfers.openSaved(path) },
                        onOpenScreen = { peer -> detail = SCREEN_PREFIX + peer.id },
                        onPlanned = { name -> Toast.makeText(context, "「$name」正在开发中", Toast.LENGTH_SHORT).show() },
                        sharing = screenState.sharingPeerId.isNotBlank() || screenState.sharingActive,
                        sharingMessage = screenState.sharingMessage,
                        onStopSharing = { app.screen.stopSharing() },
                    )
                    else -> SettingsPage(
                        barMode = barMode,
                        onBarModeChange = { mode ->
                            DLog.i(context, "bar mode change: from=$barMode to=$mode sdk=${Build.VERSION.SDK_INT}")
                            barMode = mode
                        },
                        themeMode = themeMode,
                        onThemeModeChange = onThemeModeChange,
                        accountState = accountState,
                        peerCount = visiblePeers.size,
                        smsEnabled = smsEnabled,
                        onSmsEnabledChange = { app.smsSync.setEnabled(it); if (it) app.smsSync.refresh() },
                        clipboardEnabled = clipboardEnabled,
                        onClipboardEnabledChange = { app.clipboardSync.setEnabled(it) },
                        notifyForwardEnabled = notifyForward,
                        onNotifyForwardChange = { value ->
                            notifyForward = value
                            com.handemu.connect.messages.FlowNotifier.setForwardEnabled(context, value)
                        },
                        notifyBannerEnabled = notifyBanner,
                        notifyAppCount = notifyAppList.size,
                        onNotifyBannerChange = { value ->
                            notifyBanner = value
                            com.handemu.connect.messages.FlowNotifier.setBannerEnabled(context, value)
                            if (value && Build.VERSION.SDK_INT >= 33 &&
                                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                                PackageManager.PERMISSION_GRANTED
                            ) {
                                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        },
                        shizukuEnabled = shizukuEnabled,
                        shizukuAvailable = shizukuAvailable,
                        shizukuAuthorized = shizukuAuthorized,
                        onShizukuEnabledChange = { app.clipboardSync.setShizukuEnabled(it) },
                        onRequestShizukuPermission = { app.clipboardSync.requestShizukuPermission() },
                        smsGranted = smsGranted,
                        smsCount = smsMessages.size,
                        onRequestSmsPermission = {
                            smsPermission.launch(arrayOf(Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS))
                        },
                        privilege = privilegeState,
                        onPrivilegePrimary = { channel -> app.privilege.setPrimary(channel) },
                        onPrivilegeFallback = { enabled -> app.privilege.setFallback(enabled) },
                        onRequestShizuku = {
                            val message = when (app.privilege.requestShizuku()) {
                                ShizukuRequestResult.Authorized -> "Shizuku 已授权"
                                ShizukuRequestResult.Requested -> "请在 Shizuku 弹窗中允许授权"
                                ShizukuRequestResult.NeedsStart -> "Shizuku 已安装，请先启动服务，再返回这里"
                                ShizukuRequestResult.NotInstalled -> "未检测到 Shizuku 应用，请先安装"
                            }
                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                        },
                        onCheckRoot = { app.privilege.checkRoot(); Toast.makeText(context, "正在检测 Root 权限…", Toast.LENGTH_SHORT).show() },
                        onSelfTest = { app.privilege.selfTest() },
                        messageState = messageState,
                        onOpen = { detail = it },
                    )
                }
            }
        }
    }

    incomingFile?.let { offer ->
        IncomingFileDialog(
            offer = offer,
            onAccept = { app.transfers.accept(offer) },
            onReject = { app.transfers.reject(offer) },
        )
    }

    if (moreFor != null) {
        val target = moreFor!!
        DemuBottomSheet(onDismiss = { moreFor = null }) {
            Text(
                target.name.ifBlank { "这台设备" },
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(14.dp))
            MoreSheetRow("刷新设备信息") {
                moreFor = null
                pairing.requestDeviceInfo(target.id)
            }
            MoreSheetRow("网页控制台") {
                moreFor = null
                webConsoleOpen = true
            }
            MoreSheetRow("连接诊断") {
                moreFor = null
                detail = "诊断"
            }
            MoreSheetRow("iroh 直连测试") {
                moreFor = null
                val node = target.node
                if (node.isBlank()) {
                    Toast.makeText(context, "对方还没有上报 node id：等它连上一次再来测", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(context, "正在测 iroh 直连…", Toast.LENGTH_SHORT).show()
                    Thread {
                        val result = com.handemu.connect.pairing.IrohLink.ping(context, node)
                        val err = com.handemu.connect.pairing.IrohLink.lastError()
                        val diag = com.handemu.connect.pairing.IrohLink.diagnose()
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            val text = when {
                                result.first != null && result.second.isNotEmpty() ->
                                    "iroh：${result.first}｜RTT ${result.second.joinToString("/") { "$it" }}ms"
                                result.first != null -> "iroh：${result.first}（通道没回 PONG）"
                                err.isNotBlank() -> "iroh 失败：$err\n$diag\n对方=$node"
                                else -> "iroh：连不上\n$diag\n对方=$node"
                            }
                            Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                        }
                    }.start()
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }

    if (webConsoleOpen) {
        val loggedIn = accountState.loggedIn
        DemuBottomSheet(onDismiss = { webConsoleOpen = false }) {
            Text("网页控制台", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                if (loggedIn) {
                    "在电脑上打开 connect.handemu.com，用同一个账号登录，这台设备会直接出现在「在线设备」里，点一下就能看画面和操作。"
                } else {
                    "现在没登录账号，只能走 6 位配对码。登录后在网页端同一账号登录即可自动同步，不必每次输码。"
                },
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                lineHeight = 19.sp,
            )
            if (!loggedIn) {
                Spacer(Modifier.height(14.dp))
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        text = if (webConsole.code.isBlank()) "— — — — — —" else webConsole.code
                            .toCharArray().joinToString(" "),
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 2.sp,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                webConsole.message,
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
            Spacer(Modifier.height(14.dp))
            if (!webConsole.running) {
                MoreSheetRow(if (loggedIn) "上线（网页可见）" else "生成配对码并开始") {
                    app.web.manualOffline = false
                    app.web.start()
                }
            } else {
                MoreSheetRow("下线（网页端将看不到这台设备）") {
                    app.web.manualOffline = true
                    app.web.stop()
                }
                MoreSheetRow(if (loggedIn) "重新上线" else "换一个配对码") {
                    app.web.manualOffline = false
                    app.web.stop()
                    app.web.start()
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                if (loggedIn) {
                    "同一个账号下的设备会互相可见；网页端可以看画面、听声音、操作触摸和按键。"
                } else {
                    "配对码 3 分钟内有效，浏览器断开后服务会自动停。"
                },
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                lineHeight = 18.sp,
            )
        }
    }

    val sysPeer = sysControl.peerId
    if (sysPeer != null) {
        SystemControlSheet(
            state = sysControl,
            allowed = peerGrants[sysPeer]?.contains(PeerPermission.SystemControl) ?: false,
            onClose = { app.system.close() },
            onDnd = { app.system.setDnd(it) },
            onAutoRotate = { app.system.setAutoRotate(it) },
            onBrightness = { app.system.setBrightness(it) },
            onBrightnessAuto = { app.system.setBrightnessAuto(it) },
            onScreenTimeout = { app.system.setScreenTimeout(it) },
            onVolumeDown = { app.system.volumeDown() },
            onVolumeUp = { app.system.volumeUp() },
            onMute = { app.system.mute() },
            onWifi = { app.system.setWifi(it) },
            onMobileData = { app.system.setMobileData(it) },
            onBluetooth = { app.system.setBluetooth(it) },
            onAirplane = { app.system.setAirplane(it) },
            onLocation = { app.system.setLocation(it) },
            onDarkMode = { app.system.setDarkMode(it) },
            onPowerSave = { app.system.setPowerSave(it) },
            onStayAwake = { app.system.setStayAwake(it) },
            onNavBack = { app.system.navBack() },
            onNavHome = { app.system.navHome() },
            onNavRecents = { app.system.navRecents() },
            onLock = { app.system.lockScreen() },
            onWake = { app.system.wakeScreen() },
            onScreenshot = { app.system.screenshot() },
            onKillBackground = { app.system.killBackground() },
            onReboot = { app.system.reboot() },
            onShutdown = { app.system.shutdown() },
            onConnectWifi = { net, password -> app.system.connectWifi(net, password) },
            onForgetWifi = { net -> app.system.forgetWifi(net) },
            onRefresh = { app.system.refresh() },
            onRoaming = { app.system.setRoaming(it) },
            onRescan = { app.system.rescanWifi() },
            onRefreshRate = { app.system.setRefreshRate(it) },
            onRecord = { app.system.recordScreen() },
            onKillForeground = { app.system.killForeground() },
            onRebootRecovery = { app.system.rebootRecovery() },
            onRebootFastboot = { app.system.rebootFastboot() },
            onSendText = { app.system.sendText(it) },
            onGesture = { app.system.gesture(it) },
            onMedia = { app.system.media(it) },
            onDpi = { app.system.setDpi(it) },
            onResetDisplay = { app.system.resetDisplay() },
            onPing = { app.system.ping() },
            onA11y = { app.system.setA11y(it) },
            onLaterLock = { app.system.laterLock(it) },
            onLaterMute = { app.system.laterMute(it) },
            onLoadApps = { app.system.loadApps() },
            onAppStart = { app.system.appStart(it) },
            onAppStop = { app.system.appStop(it) },
            onAppUninstall = { app.system.appUninstall(it) },
            onTrimCaches = { app.system.trimCaches() },
        )
    }
}



@Composable
private fun IncomingFileDialog(
    offer: IncomingFileOffer,
    onAccept: () -> Unit,
    onReject: () -> Unit,
) {
    DemuBottomSheet(onDismiss = onReject) {
        Text("接收文件", fontSize = 18.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))
        Text(
            "「${offer.name}」 · ${formatSize(offer.size)}",
            fontSize = 13.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
        )
        Spacer(Modifier.height(18.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(text = "拒绝", onClick = onReject, modifier = Modifier.weight(1f))
            Button(onClick = onAccept, modifier = Modifier.weight(1f)) { Text("接收") }
        }
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.CHINA, "%.1f MB", bytes / 1024.0 / 1024.0)
    bytes >= 1024L -> String.format(Locale.CHINA, "%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}


@Composable
private fun HomePage(
    accountState: DemuAccountState,
    peerCount: Int,
    smsMessages: List<SyncedSms>,
    onOpen: (String) -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spacer(Modifier.height(4.dp))
        StatusCard(accountState, peerCount, onClick = { onOpen("账户登录") })
        QuickActions(smsMessages.size, onOpen)
        SectionTitle("最近转发")
        RecentForwarding(smsMessages, onOpen)
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun StatusCard(accountState: DemuAccountState, peerCount: Int, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(10.dp).background(
                        if (accountState.loggedIn) Color(0xFF34C759) else Color(0xFF9E9E9E),
                        CircleShape,
                    )
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (accountState.loggedIn) {
                        accountState.nickname.ifBlank { accountState.username }
                    } else {
                        "未登录"
                    },
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                if (accountState.loggedIn) {
                    "Demu 账户 · 互联分组 · $peerCount 台已配对设备"
                } else {
                    "无需登录也能局域网配对；登录后设备归入 Demu 账户的互联分组"
                },
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
            )
            Spacer(Modifier.height(14.dp))
        }
    }
}

@Composable
private fun PathChip(text: String) {
    Box(
        Modifier
            .background(
                MiuixTheme.colorScheme.primary.copy(alpha = 0.10f),
                RoundedCornerShape(8.dp)
            )
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(text, fontSize = 12.sp, color = MiuixTheme.colorScheme.primary)
    }
}

@Composable
private fun QuickActions(smsCount: Int, onOpen: (String) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        QuickAction("添加设备", "局域网配对", Icons.Filled.Add, Modifier.weight(1f), onClick = { onOpen("添加设备") })
        QuickAction(
            "短信同步",
            if (smsCount > 0) "$smsCount 条已同步" else "连接后自动同步",
            Icons.Filled.Smartphone,
            Modifier.weight(1f),
            onClick = { onOpen("短信同步") },
        )
        QuickAction("文件传输", "连接后可用", Icons.Filled.Devices, Modifier.weight(1f), onClick = { onOpen("文件传输") })
    }
}

@Composable
private fun QuickAction(
    title: String,
    subtitle: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    onClick: () -> Unit = {},
) {
    Card(modifier.clickable(onClick = onClick)) {
        Column(Modifier.padding(14.dp)) {
            Icon(icon, title, tint = MiuixTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
            Spacer(Modifier.height(10.dp))
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun RecentForwarding(smsMessages: List<SyncedSms>, onOpen: (String) -> Unit) {
    Card(Modifier.fillMaxWidth().clickable { onOpen("短信同步") }) {
        Column(Modifier.padding(vertical = 4.dp)) {
            if (smsMessages.isEmpty()) {
                EmptyRow("暂无同步记录", "连接设备并授权短信后，这里显示最近消息")
            } else {
                smsMessages.take(3).forEach { sms ->
                    RecentRow(
                        from = sms.sourceName.ifBlank { sms.address },
                        content = sms.body.replace("\n", " "),
                        target = sms.address,
                        status = "已同步",
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyRow(title: String, subtitle: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp)) {
        Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Text(subtitle, fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f))
    }
}

@Composable
private fun CodeRow(item: SyncedCode) {
    val ctx = LocalContext.current
    Column(
        Modifier.fillMaxWidth()
            .clickable {
                runCatching {
                    val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Demu 验证码", item.code))
                    Toast.makeText(ctx, "验证码已复制", Toast.LENGTH_SHORT).show()
                }
            }
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                item.code,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Text(
                item.sourceName.ifBlank { "本机验证码" },
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            )
        }
        Spacer(Modifier.height(3.dp))
        Text(
            item.source,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
        )
        Spacer(Modifier.height(3.dp))
        Text(
            java.text.SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(java.util.Date(item.date)),
            fontSize = 11.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.40f),
        )
    }
}

@Composable
private fun SmsRow(sms: SyncedSms) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                sms.address,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                sms.sourceName.ifBlank { "本机" },
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(sms.body, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(4.dp))
        Text(
            java.text.SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(java.util.Date(sms.date)),
            fontSize = 11.sp,
            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.40f),
        )
    }
}

@Composable
private fun RecentRow(from: String, content: String, target: String, status: String) {
    Row(
        Modifier.fillMaxWidth().clickable { }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(from, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(8.dp))
                Text(
                    content,
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(3.dp))
            Text(
                "→ $target",
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            )
        }
        Text(
            status,
            fontSize = 11.sp,
            color = if (status == "已送达") Color(0xFF34C759) else Color(0xFFFF9F0A),
        )
    }
}

@Composable
private fun DevicesPage(
    peers: List<com.handemu.connect.pairing.PairedPeer>,
    loggedIn: Boolean,
    infos: Map<String, com.handemu.connect.pairing.RemoteDeviceInfo>,
    connected: Set<String>,
    linkModes: Map<String, com.handemu.connect.pairing.LinkMode>,
    relayOnline: Set<String>,
    statuses: Map<String, String>,
    selfRelay: Boolean,
    p2p: Map<String, String>,
    transfers: List<FileTransferState>,
    onAdd: () -> Unit,
    onOpenDetail: (com.handemu.connect.pairing.PairedPeer) -> Unit,
    onOpenSms: (com.handemu.connect.pairing.PairedPeer) -> Unit,
    onSendFile: (com.handemu.connect.pairing.PairedPeer, android.net.Uri) -> Unit,
    onOpenReceived: (String) -> Unit,
    onPlanned: (String) -> Unit,
    onOpenScreen: (com.handemu.connect.pairing.PairedPeer) -> Unit,
    sharing: Boolean = false,
    sharingMessage: String = "",
    onStopSharing: () -> Unit = {},
) {
    DevicesScreen(
        peers = peers,
        loggedIn = loggedIn,
        infos = infos,
        connected = connected,
        linkModes = linkModes,
        relayOnline = relayOnline,
        statuses = statuses,
        selfRelay = selfRelay,
        p2p = p2p,
        transfers = transfers,
        onAdd = onAdd,
        onOpenDetail = onOpenDetail,
        onOpenSms = onOpenSms,
        onSendFile = onSendFile,
        onOpenScreen = onOpenScreen,
        onPlanned = onPlanned,
        sharing = sharing,
        sharingMessage = sharingMessage,
        onStopSharing = onStopSharing,
    )
}

private fun forgetLongName(name: String): String =
    if (name.length > 11) name.take(10) + "…" else name

private fun agoLabel(at: Long): String {
    if (at <= 0L) return "还没有"
    val diff = System.currentTimeMillis() - at
    return when {
        diff < 60_000 -> "刚刚"
        diff < 3_600_000 -> "${diff / 60_000} 分钟前"
        diff < 86_400_000 -> "${diff / 3_600_000} 小时前"
        else -> "${diff / 86_400_000} 天前"
    }
}

@Composable
private fun SettingsPage(
    barMode: Int,
    onBarModeChange: (Int) -> Unit,
    themeMode: String,
    onThemeModeChange: (String) -> Unit,
    accountState: DemuAccountState,
    peerCount: Int,
    smsEnabled: Boolean,
    onSmsEnabledChange: (Boolean) -> Unit,
    clipboardEnabled: Boolean,
    onClipboardEnabledChange: (Boolean) -> Unit,
    notifyForwardEnabled: Boolean,
    onNotifyForwardChange: (Boolean) -> Unit,
    notifyBannerEnabled: Boolean,
    onNotifyBannerChange: (Boolean) -> Unit,
    notifyAppCount: Int,
    shizukuEnabled: Boolean,
    shizukuAvailable: Boolean,
    shizukuAuthorized: Boolean,
    onShizukuEnabledChange: (Boolean) -> Unit,
    onRequestShizukuPermission: () -> Unit,
    smsGranted: Boolean,
    smsCount: Int,
    onRequestSmsPermission: () -> Unit,
    privilege: PrivilegeState,
    onPrivilegePrimary: (PrivilegeChannel) -> Unit,
    onPrivilegeFallback: (Boolean) -> Unit,
    onRequestShizuku: () -> Unit,
    onCheckRoot: () -> Unit,
    onSelfTest: () -> Unit,
    messageState: com.handemu.connect.messages.MessageCenterState,
    onOpen: (String) -> Unit,
) {
    val ctx = LocalContext.current
    var ignoringBattery by remember {
        mutableStateOf(
            runCatching {
                (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                    .isIgnoringBatteryOptimizations(ctx.packageName)
            }.getOrDefault(false)
        )
    }
    var nlEnabled by remember {
        mutableStateOf(
            runCatching {
                androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(ctx)
                    .contains(ctx.packageName)
            }.getOrDefault(false)
        )
    }
    var notificationsOn by remember {
        mutableStateOf(
            runCatching {
                androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled()
            }.getOrDefault(true)
        )
    }
    // 用户在系统设置里改完回来，设置页通常不会重建；轻量轮询保证状态是真实的。
    LaunchedEffect(Unit) {
        while (true) {
            ignoringBattery = runCatching {
                (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                    .isIgnoringBatteryOptimizations(ctx.packageName)
            }.getOrDefault(false)
            notificationsOn = runCatching {
                androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled()
            }.getOrDefault(true)
            nlEnabled = runCatching {
                androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(ctx)
                    .contains(ctx.packageName)
            }.getOrDefault(false)
            kotlinx.coroutines.delay(1500)
        }
    }

    val updateScope = rememberCoroutineScope()
    val uiHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    var updateInfo by remember { mutableStateOf<com.handemu.connect.updater.UpdateInfo?>(null) }
    var checkingUpdate by remember { mutableStateOf(false) }
    var showUpdateSheet by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var downloadPct by remember { mutableIntStateOf(0) }
    var updateReadyFile by remember { mutableStateOf<java.io.File?>(null) }

    // 进设置页静默查一次更新（30 分钟节流），失败不打扰；有新版在「版本」行提示。
    LaunchedEffect(Unit) {
        val prefs = ctx.getSharedPreferences("demu_update", Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - prefs.getLong("last_check", 0L) < 30L * 60L * 1000L) return@LaunchedEffect
        checkingUpdate = true
        runCatching { com.handemu.connect.updater.AppUpdater.check(BuildConfig.VERSION_CODE) }
            .getOrNull()
            ?.let { updateInfo = it }
        prefs.edit().putLong("last_check", System.currentTimeMillis()).apply()
        checkingUpdate = false
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp)
    ) {
        Spacer(Modifier.height(8.dp))
        GroupTitle("Demu账户")
        Card(Modifier.fillMaxWidth()) {
            ArrowPreference(
                title = if (accountState.loggedIn) {
                    accountState.nickname.ifBlank { accountState.username }
                } else {
                    "登录 / 注册 Demu 账户"
                },
                summary = if (accountState.loggedIn) {
                    "云端同步已开启 · 设备归入互联分组"
                } else {
                    "邮箱验证码注册，云端同步与会员功能"
                },
                onClick = { onOpen("账户登录") },
            )
        }

        GroupTitle("设备与授权")
        Card(Modifier.fillMaxWidth()) {
            ArrowPreference(
                title = "已配对设备",
                summary = if (accountState.loggedIn) {
                    "互联分组 · $peerCount 台"
                } else {
                    "本机 · $peerCount 台"
                },
                onClick = { onOpen("已配对设备") },
            )
        }
        Spacer(Modifier.height(8.dp))
        Card(Modifier.fillMaxWidth()) {
            ArrowPreference(
                title = "授权管理",
                summary = "本次会话 / 长期授权",
                onClick = { onOpen("授权管理") },
            )
        }
        Spacer(Modifier.height(8.dp))
        Card(Modifier.fillMaxWidth()) {
            ArrowPreference(
                title = "审计记录",
                summary = "配对、授权、敏感操作",
                onClick = { onOpen("审计记录") },
            )
        }

        GroupTitle("跨设备同步")
        Card(Modifier.fillMaxWidth()) {
            Column {
                SwitchPreference(
                    title = "剪贴板同步",
                    summary = "复制文本后加密同步到同账户设备；未授权后台权限时仅前台读取",
                    checked = clipboardEnabled,
                    onCheckedChange = onClipboardEnabledChange,
                )
                SwitchPreference(
                    title = "Shizuku 后台剪贴板",
                    summary = when {
                        !shizukuAvailable -> "未检测到 Shizuku，仅前台同步"
                        !shizukuAuthorized -> "已检测到 Shizuku，点击授权"
                        shizukuEnabled -> "已开启 · 后台轮询读取"
                        else -> "已授权 · 开启后后台也能同步"
                    },
                    checked = shizukuEnabled,
                    onCheckedChange = { value ->
                        if (value) {
                            onShizukuEnabledChange(true)
                            if (!shizukuAuthorized) onRequestShizukuPermission()
                        } else {
                            onShizukuEnabledChange(false)
                        }
                    },
                )
                SwitchPreference(
                    title = "短信同步",
                    summary = "收到短信后本机入库，并对账补传到同账户设备",
                    checked = smsEnabled,
                    onCheckedChange = onSmsEnabledChange,
                )
                SwitchPreference(
                    title = "通知流转",
                    summary = "把本机的应用通知加密发给同账户设备；关掉后对方收不到新通知",
                    checked = notifyForwardEnabled,
                    onCheckedChange = onNotifyForwardChange,
                )
                SwitchPreference(
                    title = "通知栏提醒",
                    summary = "对方通知流转过来时，直接在本机通知栏弹出；关掉后只在消息页可见",
                    checked = notifyBannerEnabled,
                    onCheckedChange = onNotifyBannerChange,
                )
                ArrowPreference(
                    title = "通知流转应用",
                    summary = if (notifyAppCount > 0) "$notifyAppCount 个应用发过通知，可逐个关闭" else "应用发过通知后会自动出现在这里",
                    onClick = { onOpen("通知流转应用") },
                )
                ArrowPreference(
                    title = "已同步短信",
                    summary = if (smsCount > 0) "$smsCount 条" else "暂无记录",
                    onClick = { onOpen("短信同步") },
                )
            }
        }

        GroupTitle("同步自检")
        Card(Modifier.fillMaxWidth()) {
            Column {
                ArrowPreference(
                    title = "消息通道",
                    summary = when {
                        messageState.authStale -> "本机凭证已作废，重新登录一次"
                        !messageState.loggedIn -> "未登录账户"
                        messageState.needsKey -> "等待另一台设备授权加密密钥"
                        else -> "${messageState.connection} · ${messageState.deviceCount} 台设备"
                    },
                    onClick = { onOpen("账户登录") },
                )
                ArrowPreference(
                    title = "待发送队列",
                    summary = if (messageState.pending > 0) {
                        "${messageState.pending} 条还没上传，检查网络或密钥"
                    } else "没有积压",
                    onClick = { },
                )
                ArrowPreference(
                    title = "最近采集",
                    summary = "短信 ${agoLabel(messageState.lastSmsAt)} · 通知 ${agoLabel(messageState.lastNotificationAt)}",
                    onClick = { },
                )
                ArrowPreference(
                    title = "最近上传成功",
                    summary = agoLabel(messageState.lastUploadAt) + if (messageState.error.isNotBlank()) " · 错误：${messageState.error}" else "",
                    onClick = { },
                )
            }
        }

        GroupTitle("权限")
        Card(Modifier.fillMaxWidth()) {
            Column {
                ArrowPreference(
                    title = "短信权限",
                    summary = if (smsGranted) "已授权 · 可读取收件箱" else "未授权 · 点击去授权",
                    onClick = { if (smsGranted) onOpen("短信同步") else onRequestSmsPermission() },
                )
                ArrowPreference(
                    title = "系统通知读取",
                    summary = if (nlEnabled) "已开启 · 通知按系统实际提供的内容同步" else "未开启 · 短信、微信等通知无法进入消息中心",
                    onClick = {
                        runCatching {
                            ctx.startActivity(android.content.Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
                        }.onFailure {
                            Toast.makeText(ctx, "请在系统设置中开启通知使用权", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
                ArrowPreference(
                    title = "通知权限",
                    summary = if (notificationsOn) "已开启 · 可收到同步提醒" else "未开启 · 点击去开启",
                    onClick = {
                        runCatching {
                            ctx.startActivity(
                                android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                            )
                        }.onFailure {
                            Toast.makeText(ctx, "请在系统设置中允许通知", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
                ArrowPreference(
                    title = "后台保活",
                    summary = "前台服务运行中 · 退出界面也保持连接",
                    onClick = {
                        runCatching {
                            ctx.startActivity(
                                android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                    .setData(android.net.Uri.parse("package:${ctx.packageName}"))
                            )
                        }.onFailure {
                            Toast.makeText(ctx, "请在系统设置中允许自启动与后台运行", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
                ArrowPreference(
                    title = "电池优化",
                    summary = if (ignoringBattery) "已加入白名单 · 后台更稳" else "未加入 · 可能被系统清理",
                    onClick = {
                        val request = android.content.Intent(
                            android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
                        ).setData(android.net.Uri.parse("package:${ctx.packageName}"))
                        val fallback = android.content.Intent(
                            android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                        )
                        val opened = runCatching { ctx.startActivity(request); true }
                            .getOrElse {
                                runCatching { ctx.startActivity(fallback); true }.getOrDefault(false)
                            }
                        if (!opened) {
                            Toast.makeText(ctx, "请在系统设置中允许后台运行", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            }
        }

        GroupTitle("高级权限（实验）")
        Card(Modifier.fillMaxWidth()) {
            Column {
                val privilegeChannels = listOf(PrivilegeChannel.Shizuku, PrivilegeChannel.Root)
                val primaryIndex = privilegeChannels.indexOf(privilege.primary).coerceAtLeast(0)
                OverlaySpinnerPreference(
                    title = "主授权通道",
                    summary = "屏幕控制、静默短信等需要提权的功能优先走这条",
                    items = privilegeChannels.mapIndexed { i, channel ->
                        DropdownItem(
                            text = channel.label,
                            selected = i == primaryIndex,
                            onClick = { onPrivilegePrimary(channel) },
                        )
                    },
                    selectedIndex = primaryIndex,
                    onSelectedIndexChange = { i -> onPrivilegePrimary(privilegeChannels[i]) },
                )
                SwitchPreference(
                    title = "失败自动兜底",
                    summary = if (privilege.fallback) "主通道不可用或执行失败时自动换另一条" else "只走主通道，失败直接报错",
                    checked = privilege.fallback,
                    onCheckedChange = onPrivilegeFallback,
                )
                ArrowPreference(
                    title = "Shizuku",
                    summary = when {
                        privilege.shizukuAvailable && privilege.shizukuAuthorized ->
                            "已授权（Shizuku 已记住，不再弹窗）· 可点权限自检实测"
                        privilege.shizukuAvailable -> "服务已连接 · 点击授权"
                        privilege.shizukuInstalled -> "已安装，服务未启动 · 点击打开 Shizuku"
                        else -> "未检测到 Shizuku 应用 · 点击查看"
                    },
                    onClick = onRequestShizuku,
                )
                ArrowPreference(
                    title = "Root",
                    summary = when {
                        privilege.rootAvailable -> "已获取 su · 可直接执行"
                        privilege.rootChecked -> "未获取 Root 权限 · 点击重新检测"
                        else -> "未检测 · 点击检测"
                    },
                    onClick = onCheckRoot,
                )
                // 生效通道并进自检行：不再单独做一个会误触的入口。
                ArrowPreference(
                    title = "权限自检",
                    summary = when {
                        privilege.testing -> "检测中…"
                        privilege.selfTestOutput.isNotBlank() ->
                            "${privilege.active?.label ?: "通道"} · ${privilege.selfTestOutput}"
                        privilege.active != null -> "最近通过 ${privilege.active?.label} 执行 · 点击实测"
                        else -> "点击用当前通道执行一次 id，确认提权真的可用"
                    },
                    onClick = onSelfTest,
                )
            }
        }

        GroupTitle("主题")
        Card(Modifier.fillMaxWidth()) {
            Column {
                // 外观：跟随系统 / 浅色 / 深色（页内 Overlay 气泡，Scaffold 默认宿主托管）
                val themeOptions = listOf("跟随系统", "浅色", "深色")
                val themeValues = listOf("system", "light", "dark")
                val themeIndex = themeValues.indexOf(themeMode).coerceAtLeast(0)
                OverlaySpinnerPreference(
                    title = "界面外观",
                    summary = "可单独设置App的界面外观",
                    items = themeOptions.mapIndexed { i, label ->
                        DropdownItem(
                            text = label,
                            selected = i == themeIndex,
                            onClick = { onThemeModeChange(themeValues[i]) },
                        )
                    },
                    selectedIndex = themeIndex,
                    onSelectedIndexChange = { i -> onThemeModeChange(themeValues[i]) },
                )

                // 底栏形态：默认 / 悬浮 / 液态玻璃（外观同款 OverlaySpinnerPreference 勾选式）
                val barOptions = if (Build.VERSION.SDK_INT >= 33) {
                    listOf("柔光玻璃", "悬浮", "默认")
                } else {
                    listOf("悬浮", "默认")
                }
                val barValues = if (Build.VERSION.SDK_INT >= 33) {
                    listOf(BAR_GLASS, BAR_FLOATING, BAR_DEFAULT)
                } else {
                    listOf(BAR_FLOATING, BAR_DEFAULT)
                }
                val barIndex = barValues.indexOf(barMode).coerceAtLeast(0)
                OverlaySpinnerPreference(
                    title = "底栏形态",
                    summary = if (Build.VERSION.SDK_INT >= 33) {
                        "柔光玻璃带模糊背景，悬浮为胶囊样式"
                    } else {
                        "悬浮导航栏为胶囊样式"
                    },
                    items = barOptions.mapIndexed { i, label ->
                        DropdownItem(
                            text = label,
                            selected = i == barIndex,
                            onClick = { onBarModeChange(barValues[i]) },
                        )
                    },
                    selectedIndex = barIndex,
                    onSelectedIndexChange = { i -> onBarModeChange(barValues[i]) },
                )
            }
        }

        GroupTitle("关于")
        Card(Modifier.fillMaxWidth()) {
            Column {
                ArrowPreference(
                    title = "版本",
                    summary = when {
                        checkingUpdate -> "正在检查更新…"
                        updateReadyFile != null -> "已下载 ${updateInfo?.versionName ?: ""} · 点击安装"
                        updateInfo != null -> "有新版本 ${updateInfo?.versionName} · 点击查看"
                        else -> "${BuildConfig.VERSION_NAME} · 已是最新"
                    },
                    onClick = checkUpdate@{
                        val ready = updateReadyFile
                        if (ready != null) {
                            val err = com.handemu.connect.updater.AppUpdater.install(ctx, ready)
                            if (err != null) Toast.makeText(ctx, err, Toast.LENGTH_LONG).show()
                            return@checkUpdate
                        }
                        val known = updateInfo
                        if (known != null) {
                            showUpdateSheet = true
                            return@checkUpdate
                        }
                        checkingUpdate = true
                        updateScope.launch {
                            val result = runCatching { com.handemu.connect.updater.AppUpdater.check(BuildConfig.VERSION_CODE) }
                            checkingUpdate = false
                            val info = result.getOrNull()
                            when {
                                result.isFailure -> Toast.makeText(ctx, "检查失败，请检查网络后重试", Toast.LENGTH_SHORT).show()
                                info == null -> Toast.makeText(ctx, "已是最新版本 ${BuildConfig.VERSION_NAME}", Toast.LENGTH_SHORT).show()
                                else -> {
                                    updateInfo = info
                                    showUpdateSheet = true
                                }
                            }
                        }
                    },
                )
                ArrowPreference(
                    title = "开源许可",
                    summary = "Miuix / Compose",
                    onClick = { onOpen("开源许可") },
                )
                ArrowPreference(
                    title = "诊断日志",
                    summary = "复制到剪贴板，可直接发给我",
                    onClick = {
                        val file = DLog.exportToClipboard(ctx)
                        Toast.makeText(ctx, "日志已复制：${file.absolutePath}", Toast.LENGTH_LONG).show()
                    },
                )
            }
        }

        Spacer(Modifier.height(16.dp))

    }

    val info = updateInfo
    if (showUpdateSheet && info != null) {
        DemuBottomSheet(onDismiss = { if (!downloading) showUpdateSheet = false }) {
            Text("发现新版本", fontSize = 18.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            Text(
                "${BuildConfig.VERSION_NAME} → ${info.versionName}" +
                    if (info.size > 0) " · ${formatSize(info.size)}" else "",
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
            )
            if (info.notes.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(info.notes, fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.8f))
            }
            if (downloading) {
                Spacer(Modifier.height(12.dp))
                Text("正在下载 $downloadPct%", fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f))
            }
            Spacer(Modifier.height(18.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(
                    text = "稍后",
                    enabled = !downloading,
                    onClick = { showUpdateSheet = false },
                    modifier = Modifier.weight(1f),
                )
                Button(
                    enabled = !downloading,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (updateReadyFile == null) {
                            downloading = true
                            downloadPct = 0
                            updateScope.launch {
                                val result = runCatching {
                                    com.handemu.connect.updater.AppUpdater.download(ctx, info) { pct ->
                                        uiHandler.post { downloadPct = pct }
                                    }
                                }
                                downloading = false
                                val file = result.getOrNull()
                                if (file == null) {
                                    Toast.makeText(
                                        ctx,
                                        "下载失败：${result.exceptionOrNull()?.message ?: "网络异常"}",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                    return@launch
                                }
                                updateReadyFile = file
                                val err = com.handemu.connect.updater.AppUpdater.install(ctx, file)
                                if (err != null) Toast.makeText(ctx, err, Toast.LENGTH_LONG).show()
                                showUpdateSheet = false
                            }
                        } else {
                            val err = com.handemu.connect.updater.AppUpdater.install(ctx, updateReadyFile!!)
                            if (err != null) Toast.makeText(ctx, err, Toast.LENGTH_LONG).show()
                        }
                    },
                ) {
                    Text(
                        when {
                            downloading -> "下载中 $downloadPct%"
                            updateReadyFile != null -> "安装"
                            else -> "下载并安装"
                        }
                    )
                }
            }
        }
    }

}

@Composable
private fun MoreSheetRow(label: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        Text("›", fontSize = 17.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f))
    }
}

@Composable
private fun AccountRow(accountState: DemuAccountState, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(48.dp)
                .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.14f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.Smartphone,
                null,
                tint = MiuixTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                if (accountState.loggedIn) {
                    accountState.nickname.ifBlank { accountState.username }
                } else {
                    "未登录"
                },
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                if (accountState.loggedIn) {
                    "Demu 账户 · 互联分组"
                } else {
                    "点击登录 Demu 账户"
                },
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
            )
        }
        Icon(
            Icons.Filled.KeyboardArrowRight,
            null,
            tint = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f),
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun GroupTitle(text: String) {
    Text(
        text,
        style = MiuixTheme.textStyles.body2,
        color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.5f),
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp),
    )
}

private const val DEVICE_DETAIL_PREFIX = "设备详情:"

@Composable
private fun SecondaryPage(
    title: String,
    onBack: () -> Unit,
    smsMessages: List<SyncedSms>,
    smsCodes: List<SyncedCode>,
    smsEnabled: Boolean,
    smsGranted: Boolean,
    onRequestSmsPermission: () -> Unit,
    onRefreshSms: () -> Unit,
    notifyApps: List<com.handemu.connect.messages.NotifyApp> = emptyList(),
    onToggleNotifyApp: (String, Boolean) -> Unit = { _, _ -> },
    onSetAllNotifyApps: (Boolean) -> Unit = {},
) {
    val ctx = LocalContext.current
    LaunchedEffect(title, smsGranted) {
        if (title == "短信同步" && !smsGranted) onRequestSmsPermission()
    }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp)
            .padding(bottom = 24.dp)
    ) {
        Spacer(Modifier.height(12.dp))
        Card(Modifier.fillMaxWidth()) {
            Column {
                when (title) {
                    "短信同步" -> {
                        if (smsCodes.isNotEmpty()) {
                            Text(
                                "最近验证码",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 4.dp),
                            )
                            smsCodes.take(5).forEach { CodeRow(it) }
                        }
                        if (!smsGranted) {
                            Text(
                                "需要短信读取权限，才能把本机收件箱同步到已配对设备。",
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.62f),
                                modifier = Modifier.padding(16.dp),
                            )
                            Button(
                                onClick = onRequestSmsPermission,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            ) { Text("授权短信权限") }
                            Spacer(Modifier.height(14.dp))
                        } else {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    if (smsMessages.isEmpty()) "暂无短信记录" else "已同步 ${smsMessages.size} 条",
                                    fontSize = 13.sp,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(text = "刷新", onClick = onRefreshSms)
                            }
                            if (smsMessages.isEmpty()) {
                                EmptyRow("还没有短信", if (smsEnabled) "连接设备后会自动同步最近短信" else "先打开短信同步总开关")
                            } else {
                                smsMessages.take(100).forEach { SmsRow(it) }
                            }
                        }
                    }
                    "通知流转应用" -> {
                        if (notifyApps.isEmpty()) {
                            EmptyRow("还没有应用发过通知", "收到通知后应用会自动出现在这里，再逐个开关")
                        } else {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "${notifyApps.count { it.enabled }}/${notifyApps.size} 个开",
                                    fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                )
                                Spacer(Modifier.weight(1f))
                                TextButton(text = "全开", onClick = { onSetAllNotifyApps(true) })
                                TextButton(text = "全关", onClick = { onSetAllNotifyApps(false) })
                            }
                            notifyApps.forEach { entry ->
                                SwitchPreference(
                                    title = entry.label,
                                    summary = if (entry.enabled) entry.packageName else "已关闭 · ${entry.packageName}",
                                    checked = entry.enabled,
                                    onCheckedChange = { onToggleNotifyApp(entry.packageName, it) },
                                )
                            }
                        }
                    }
                    "已配对设备", "授权管理", "审计记录" -> {
                        ArrowPreference(title = "当前状态", summary = "暂无数据", onClick = { Toast.makeText(ctx, "暂无数据，请先登录并配对", Toast.LENGTH_SHORT).show() })
                        Text(
                            "登录并完成设备配对后，这里会显示对应记录。",
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        )
                    }
                    "权限" -> {
                        ArrowPreference(title = "短信权限", summary = "未授权", onClick = {
                            Toast.makeText(ctx, "请在系统设置中授予短信权限", Toast.LENGTH_SHORT).show()
                        })
                        ArrowPreference(title = "通知权限", summary = "未授权", onClick = {
                            Toast.makeText(ctx, "请在系统设置中授予通知权限", Toast.LENGTH_SHORT).show()
                        })
                        ArrowPreference(title = "电池优化", summary = "建议加入白名单", onClick = {
                            Toast.makeText(ctx, "请在系统设置中将本应用设为不受限制", Toast.LENGTH_SHORT).show()
                        })
                    }
                    "文件传输" -> {
                        ArrowPreference(title = "当前状态", summary = "暂未连接设备", onClick = { Toast.makeText(ctx, "请先在设备页添加并连接设备", Toast.LENGTH_SHORT).show() })
                        ArrowPreference(title = "传输方式", summary = "局域网 / IPv6 / 中继", onClick = { Toast.makeText(ctx, "连接后按局域网、IPv6、P2P、中继顺序选路", Toast.LENGTH_SHORT).show() })
                    }
                    "开源许可" -> {
                        ArrowPreference(title = "Miuix", summary = "HyperOS 风格 Compose 组件库", onClick = { Toast.makeText(ctx, "Miuix：HyperOS 风格 Compose 组件库", Toast.LENGTH_SHORT).show() })
                        ArrowPreference(title = "Compose", summary = "Android UI 工具包", onClick = { Toast.makeText(ctx, "Compose：Android UI 工具包", Toast.LENGTH_SHORT).show() })
                        ArrowPreference(title = "scrcpy", summary = "Apache-2.0（后续接入）", onClick = { Toast.makeText(ctx, "scrcpy：Apache-2.0，后续接入", Toast.LENGTH_SHORT).show() })
                    }
                    else -> {
                        ArrowPreference(title = "当前状态", summary = "尚未接入", onClick = { Toast.makeText(ctx, "该功能尚未接入", Toast.LENGTH_SHORT).show() })
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SectionTitle(
    text: String,
    modifier: Modifier = Modifier,
    spacer: Boolean = true,
) {
    if (spacer) Spacer(Modifier.height(2.dp))
    Text(
        text,
        modifier = modifier.padding(horizontal = 2.dp),
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
    )
}
