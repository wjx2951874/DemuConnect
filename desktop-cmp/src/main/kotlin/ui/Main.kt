package ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import core.Account
import core.Engine
import core.Store
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.lightColorScheme
import top.yukonga.miuix.kmp.window.MiuixWindow
import top.yukonga.miuix.kmp.window.MiuixWindowBackgroundType
import top.yukonga.miuix.kmp.window.MiuixWindowProperties
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import kotlin.concurrent.thread

fun main(args: Array<String>) {
    maybeScreenshotAndExit()
    // 已有实例在跑：把它的窗口叫到前台，本进程直接退，避免多套引擎/多个托盘图标
    if (!SingleInstance.becomePrimary()) {
        kotlin.system.exitProcess(0)
    }
    // 安装时勾了「开机自启」，注册表里带 --tray：开机直接进托盘，不弹主窗口
    runApp(startInTray = args.any { it.trimStart('-') == "tray" })
}

/** 剪贴板没有跨平台变更事件，只能轮询；800ms 一次，开销可忽略。 */
private fun startClipboardSync(engine: Engine) {
    engine.onClipboardReceived = { text ->
        runCatching {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        }
    }
    thread(isDaemon = true, name = "demu-clipboard") {
        val clipboard = runCatching { Toolkit.getDefaultToolkit().systemClipboard }.getOrNull() ?: return@thread
        var last = runCatching {
            clipboard.getData(DataFlavor.stringFlavor) as? String
        }.getOrNull().orEmpty()
        while (true) {
            Thread.sleep(800)
            val current = runCatching { clipboard.getData(DataFlavor.stringFlavor) as? String }.getOrNull() ?: continue
            if (current.isNotBlank() && current != last) {
                last = current
                engine.sendClipboard(current)
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
private fun runApp(startInTray: Boolean = false) = application {
    // 验收截图时把窗口拉高，长页面能一屏看完；正常运行不受影响
    val shotTall = System.getenv("DEMU_SHOT_TALL") == "1"
    val state = rememberWindowState(
        size = if (shotTall) DpSize(1100.dp, 2050.dp) else DpSize(1080.dp, 720.dp),
        position = WindowPosition.Aligned(Alignment.Center),
    )

    val store = remember { Store() }
    val holder = remember { arrayOfNulls<AppUiState>(1) }
    val engine = remember { Engine(store) { holder[0]?.bump() } }
    val account = remember { Account(store) { holder[0]?.bump() } }
    val messages = remember { core.MessageCenter(store, account) { holder[0]?.bump() } }
    val notices = remember { core.NoticeCenter(store) { holder[0]?.bump() } }
    // 设备"还活着吗"要分两条腿看：直连有没有通，账号通道最近有没有动静。
    engine.accountSeenAt = { id -> notices.lastSeenAt(id) }
    val updater = remember { core.Updater(store) { holder[0]?.bump() } }

    // 登录态下把同账号设备拉下来并入本地（云端有公钥，进来就能直接连，不用再配对）
    fun pullAccountDevices() {
        if (!account.loggedIn) return
        thread(isDaemon = true, name = "demu-cloud-pull") {
            val list = account.listDevices()
            if (list.isNotEmpty()) engine.importCloud(list)
            holder[0]?.bump()
        }
    }
    account.onLoggedIn = { pullAccountDevices(); messages.refresh() }
    val ui = remember {
        AppUiState(engine, account, messages, notices, updater, store.name, store.id).also {
            holder[0] = it
            System.getenv("DEMU_SHOT_PAGE")?.toIntOrNull()?.let { p -> it.page = p }
            System.getenv("DEMU_SHOT_TAB")?.toIntOrNull()?.let { t -> it.flowTab = t }
            if (System.getenv("DEMU_SHOT_NEARBY") == "1") it.showNearby = true
        }
    }

    DisposableEffect(Unit) {
        // 配对完成就把设备推到账号下，换电脑登录同一账号即可看到
        engine.onPaired = { peer ->
            if (account.loggedIn) {
                thread(isDaemon = true, name = "demu-sync-pair") {
                    account.syncDevices(store.peers(), engine.selfCloudDevice())
                }
            }
            holder[0]?.bump()
        }
        engine.start()
        // 屏幕会话的 SCREEN_READY / SCREEN_STOP 走这条拦截器，不再落到通用消息分支。
        engine.messageTap = { _, message -> ui.screen?.onMessage(message) ?: false }
        startClipboardSync(engine)
        // 已登录（读到了本地 token）就直接开消息同步，不必等用户再点一次。
        if (account.loggedIn) messages.start()
        pullAccountDevices()
        // 启动 8 秒后静默查一次更新：不打扰开机，也不用用户自己去点。
        val updateCheck = thread(isDaemon = true, name = "demu-update-check") {
            try {
                Thread.sleep(8_000)
                updater.check()
            } catch (_: Throwable) {
            }
        }
        updater.onQuit = {
            runCatching { messages.stop() }
            runCatching { engine.stop() }
            exitApplication()
        }
        onDispose {
            updateCheck.interrupt()
            messages.stop()
            engine.stop()
        }
    }

    // 托盘：关窗只隐藏，程序继续在后台听手机；真退出走托盘菜单。
    val windowRef = remember { arrayOfNulls<androidx.compose.ui.awt.ComposeWindow>(1) }
    val trayIcon = remember {
        TraySupport.install(
            onShow = {
                windowRef[0]?.let {
                    it.isVisible = true
                    it.toFront()
                }
            },
            onExit = { exitApplication() },
        )
    }
    // CI 里要验托盘菜单的中文，靠环境变量把菜单在截图前弹出来。
    if (System.getenv("DEMU_SHOT_TRAY") == "1") {
        preShot = { TraySupport.showMenuForShot() }
    }
    // 通知双向接线：手机来的落进通知中心并弹系统气泡，电脑这边的事件按开关推回手机。
    DisposableEffect(trayIcon) {
        messages.onMessageReceived = { message -> notices.ingestPhone(message) }
        notices.onPushToPhone = { notice ->
            thread(isDaemon = true, name = "demu-notice-push") {
                messages.sendNotification(notice.app, notice.title, notice.body)
            }
        }
        notices.onBalloon = { notice ->
            val title = listOf(notice.app, notice.deviceName).filter { it.isNotBlank() }.joinToString(" · ")
            val body = listOf(notice.title, notice.body).filter { it.isNotBlank() }.joinToString("\n")
            TraySupport.balloon(trayIcon, title.ifBlank { "Demu 互联" }, body) { notices.open(notice) }
        }
        notices.onOpen = { notice -> holder[0]?.openNotice(notice) }
        holder[0]?.showWindow = {
            windowRef[0]?.let {
                it.isVisible = true
                it.toFront()
                it.requestFocus()
            }
        }
        // 文件传完也回到通知中心：接收方尤其需要知道东西落在哪。
        engine.files.onFinished = { transfer ->
            notices.notifyDesktop(
                "Demu 互联",
                if (transfer.direction == core.LocalTransfer.Direction.RECEIVE) "收到文件" else "文件已送达",
                transfer.name,
            )
        }
        onDispose { }
    }

    DisposableEffect(Unit) {
        // 只负责在退出时摘掉托盘图标，否则任务栏会留一个幽灵图标
        onDispose {
            TraySupport.remove(trayIcon)
            windowRef[0]?.isVisible = false
        }
    }

    // 窗口级拖拽：AWT 的 DropTarget 比 Compose 更早拿到文件路径，跨平台都认。
    DisposableEffect(Unit) {
        val listener = object : java.awt.dnd.DropTargetAdapter() {
            override fun dragEnter(event: java.awt.dnd.DropTargetDragEvent) {
                event.acceptDrag(java.awt.dnd.DnDConstants.ACTION_COPY)
            }

            override fun dragOver(event: java.awt.dnd.DropTargetDragEvent) {
                event.acceptDrag(java.awt.dnd.DnDConstants.ACTION_COPY)
            }

            override fun drop(event: java.awt.dnd.DropTargetDropEvent) {
                runCatching {
                    event.acceptDrop(java.awt.dnd.DnDConstants.ACTION_COPY)
                    @Suppress("UNCHECKED_CAST")
                    val files = event.transferable
                        .getTransferData(java.awt.datatransfer.DataFlavor.javaFileListFlavor) as? List<java.io.File>
                    event.dropComplete(true)
                    if (!files.isNullOrEmpty()) holder[0]?.sendFiles(files)
                }.onFailure { event.dropComplete(false) }
            }
        }
        val worker = kotlin.concurrent.thread(isDaemon = true, name = "demu-drop") {
            repeat(60) {
                val window = windowRef[0]
                if (window != null) {
                    javax.swing.SwingUtilities.invokeLater {
                        runCatching {
                            window.dropTarget = java.awt.dnd.DropTarget(
                                window,
                                java.awt.dnd.DnDConstants.ACTION_COPY,
                                listener,
                                true,
                            )
                        }
                    }
                    return@thread
                }
                Thread.sleep(100)
            }
        }
        onDispose {
            runCatching { windowRef[0]?.dropTarget = null }
            worker.interrupt()
        }
    }

    MiuixWindow(
        state = state,
        onCloseRequest = {
            // 有托盘就最小化到托盘，没有托盘（无桌面环境）才真退出
            if (trayIcon != null) windowRef[0]?.isVisible = false else exitApplication()
        },
        title = "Demu 互联",
        // 静态玻璃：Windows 11 走系统 Mica/Acrylic 材质，不做逐帧模糊，避免持续占用 CPU
        properties = MiuixWindowProperties.default(
            minSize = DpSize(880.dp, 560.dp),
            backgroundType = when {
                MiuixWindowBackgroundType.Acrylic.isSupported() -> MiuixWindowBackgroundType.Acrylic
                MiuixWindowBackgroundType.Mica.isSupported() -> MiuixWindowBackgroundType.Mica
                else -> MiuixWindowBackgroundType.None
            },
        ),
    ) {
        windowRef[0] = window
        SingleInstance.onActivate = {
            window.isVisible = true
            if (window.extendedState == java.awt.Frame.ICONIFIED) window.extendedState = java.awt.Frame.NORMAL
            window.toFront()
        }
        LaunchedEffect(Unit) {
            if (startInTray) window.isVisible = false
        }
        MiuixTheme(colors = lightColorScheme()) {
            Box(modifier = Modifier.fillMaxSize().background(MiuixTheme.colorScheme.surface)) {
                App(ui)
            }
        }
    }
}