package ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import core.Account
import core.Engine
import core.PeerView
import java.io.File


/**
 * 界面状态。真正的链路数据都在 Engine 里，这里只保留页面状态和一份「变更计数」，
 * 引擎一旦有变化就把计数加一，Compose 据此重组。
 */
class AppUiState(
    val engine: Engine,
    val account: Account,
    val messages: core.MessageCenter,
    val notices: core.NoticeCenter,
    val updater: core.Updater,
    val localName: String,
    val localId: String,
) {
    // 无头截图验收时用 DEMU_START_PAGE 指定初始页（例如 6 = 自检页）
    var page by mutableStateOf(System.getenv("DEMU_START_PAGE")?.toIntOrNull() ?: 0)
    /** 流转页的页签：0 文件，1 消息。 */
    var flowTab by mutableStateOf(0)

    /** 流转页顶部的一句提示（没有在线设备、拖了文件夹之类）。 */
    var flowNotice by mutableStateOf("")

    /** 由窗口层挂上：把主界面从托盘叫回来。 */
    var showWindow: (() -> Unit)? = null

    var revision by mutableStateOf(0)
        private set

    /** 设备页右栏详情当前选中的设备。 */
    var selectedPeerId by mutableStateOf("")

    val selectedPeer: PeerView? get() = peers.firstOrNull { it.id == selectedPeerId }

    var autoAccept by mutableStateOf(engine.autoAccept)
    var clipboardSync by mutableStateOf(engine.clipboardSync)
    var relayEnabled by mutableStateOf(false)
    var startOnBoot by mutableStateOf(Startup.isEnabled())
    var receiveDir by mutableStateOf("")
    var showNearby by mutableStateOf(false)


    val peers: List<PeerView> get() = engine.peers
    val nearby get() = engine.nearby
    val pairing get() = engine.pairing
    val pairCode get() = engine.pairCode
    val pairPeerName get() = engine.pairPeerName
    val pairError get() = engine.pairError

    /**
     * 手动连一台设备：拨一次，最多等 8 秒，成功就直接把画面拉起来。
     * 设备列表里的"离线"是上一轮探测的结论，用户点进来就是想知道"现在到底能不能连"。
     */
    fun tryWake(peerId: String) {
        val peer = peers.firstOrNull { it.id == peerId } ?: return
        if (peer.online) {
            startScreen(peer)
            return
        }
        flowNotice = "正在连接 ${peer.name}…"
        bump()
        kotlin.concurrent.thread(name = "demu-wake", isDaemon = true) {
            engine.connect(peerId)
            val deadline = System.currentTimeMillis() + 8_000
            var live: PeerView? = null
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(250)
                val fresh = engine.peers.firstOrNull { it.id == peerId }
                if (fresh?.online == true) { live = fresh; break }
            }
            if (live != null) {
                flowNotice = ""
                startScreen(live)
            } else {
                flowNotice = "连不上 ${peer.name}：局域网/USB/iroh 都没握手成功，检查手机端 Demu 是否还在运行"
                bump()
            }
        }
    }

    val onlineCount: Int get() = peers.count { it.online }
    val loggedIn get() = account.loggedIn

    // ---------------- 屏幕控制 ----------------
    var screenPeerId by mutableStateOf("")
        private set
    var screenPeerName by mutableStateOf("")
        private set
    var screenFrame by mutableStateOf<ImageBitmap?>(null)
    var screenAspect by mutableStateOf(0f)
    var screenMessage by mutableStateOf("")
    var screenError by mutableStateOf("")
    var screenCanControl by mutableStateOf(false)
    /** 正在控制的会话，非空才允许进控制页。 */
    var screen by mutableStateOf<core.ScreenSession?>(null)

    fun openScreen(peerId: String, name: String, session: core.ScreenSession) {
        screenPeerId = peerId
        screenPeerName = name
        screen = session
        screenFrame = null
        screenMessage = "正在连接画面…"
        screenError = ""
        page = 4
    }

    fun closeScreen() {
        screen?.stop()
        screen = null
        screenFrame = null
        screenMessage = ""
        screenError = ""
    }

    /** 把当前设备同步到账号（换电脑登录后能直接看到）。 */
    fun syncSelected() {
        if (!account.loggedIn) return
        kotlin.concurrent.thread(isDaemon = true, name = "demu-sync-one") {
            account.syncDevices(engine.store.peers(), engine.selfCloudDevice())
        }
    }

    /** 点「控制」：开一个屏幕会话，把解码帧直接喂给界面。 */
    fun startScreen(peer: PeerView) {
        if (screen?.peerId == peer.id && screen?.running == true) {
            page = 4
            return
        }
        closeScreen()
        val session = core.ScreenSession(engine, peer.id, peer.name)
        session.onStatus = { text, isError ->
            screenMessage = text
            screenError = if (isError) text else ""
            bump()
        }
        session.onSize = { w, h ->
            if (h > 0) screenAspect = w.toFloat() / h.toFloat()
        }
        session.onFrame = { image ->
            runCatching { image.toComposeImageBitmap() }.getOrNull()?.let { screenFrame = it }
        }
        openScreen(peer.id, peer.name, session)
        session.start()
    }

    fun bump() { revision++ }

    /**
     * 点一条通知：先把窗口调出来，再让手机自己点开那条通知（系统带着原始参数跳到对应会话页），
     * 最后把画面拉过来。关掉「自动镜像」时就只定位到设备，不动手机。
     */
    fun openNotice(notice: core.DeskNotice) {
        showWindow?.invoke()
        val target = engine.peers.firstOrNull { it.id == notice.deviceId }
            ?: engine.peers.firstOrNull { it.online }
        if (target == null) {
            page = 0
            flowNotice = "这条通知来自 ${notice.deviceName.ifBlank { "手机" }}，但还没同步到设备列表"
            return
        }
        if (target.online) {
            followNotice(notice, target)
            return
        }
        // 直连没通。只要账号通道最近说过话，就值得主动拨一次——用户点通知的意图是"我要去处理它"，
        // 不该因为我们内部还没握手就直接拒绝。
        if (!target.accountOnline) {
            page = 0
            selectedPeerId = target.id
            flowNotice = "${target.name} 当前不可达：直连没建立，账号通道近期也没有活动"
            return
        }
        page = 0
        selectedPeerId = target.id
        flowNotice = "正在唤醒 ${target.name}…"
        bump()
        kotlin.concurrent.thread(name = "demu-notice-wake", isDaemon = true) {
            engine.connect(target.id)
            val deadline = System.currentTimeMillis() + 8_000
            var live: core.PeerView? = null
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(250)
                val fresh = engine.peers.firstOrNull { it.id == target.id }
                if (fresh?.online == true) { live = fresh; break }
            }
            if (live != null) {
                followNotice(notice, live)
            } else {
                flowNotice = "${target.name} 账号在线，但直连没打通；已尝试唤醒，可在设备页点「重新连接」查看原因"
                bump()
            }
        }
    }

    /** 真正按通知去定位：让手机自己点开那条，或按包名拉起，然后把画面接过来。 */
    private fun followNotice(notice: core.DeskNotice, peer: core.PeerView) {
        if (!notices.autoMirror) {
            page = 0
            selectedPeerId = peer.id
            return
        }
        when {
            // 优先让手机自己点：PendingIntent 里带着原会话参数，比我们猜一个包名准得多。
            notice.notificationKey.isNotBlank() ->
                engine.sendSysArg(peer.id, "notification_click", notice.notificationKey, notice.packageName)
            notice.packageName.isNotBlank() ->
                engine.sendSysArg(peer.id, "open_app", notice.packageName)
        }
        selectedPeerId = peer.id
        startScreen(peer)
    }

    /** 拖文件时如果没有显式选设备，就发给第一个在线的。 */
    fun targetPeerId(): String? =
        engine.peers.firstOrNull { it.id == selectedPeerId && it.online }?.id
            ?: engine.peers.firstOrNull { it.online }?.id

    /**
     * 文件真正落地：直连优先（局域网 → iroh 打洞），中继只是打不通时的兜底。
     *
     * 混着拖进来也行：文件夹会递归展开成一个个文件串行发，对端按原结构还原目录。
     */
    fun sendFiles(files: List<File>) {
        val usable = files.filter { it.exists() }
        if (usable.isEmpty()) {
            flowNotice = "没有可发送的内容"
            return
        }
        val peerId = targetPeerId()
        if (peerId == null) {
            flowNotice = "没有在线的设备，先把手机连上"
            return
        }
        var count = 0
        var folders = 0
        usable.forEach { file ->
            if (file.isDirectory) {
                val queued = engine.files.offerTree(peerId, file)
                if (queued > 0) {
                    count += queued
                    folders++
                }
            } else if (file.isFile) {
                engine.files.offer(peerId, file)
                count++
            }
        }
        flowNotice = when {
            count == 0 -> "这些内容读不到，或者文件夹是空的"
            folders > 0 -> "已排入 $count 个文件（含 $folders 个文件夹），按顺序一个个发"
            else -> ""
        }
        page = 1
        flowTab = 0
    }

    /** 挑文件对话框：拖拽之外的第二条路。 */
    fun pickFiles(): List<File> {
        val chooser = javax.swing.JFileChooser().apply {
            isMultiSelectionEnabled = true
            dialogTitle = "选择要发送的文件"
        }
        return if (chooser.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) {
            chooser.selectedFiles?.toList().orEmpty()
        } else {
            emptyList()
        }
    }

    /** 挑文件夹：整个目录发过去，手机上会得到一个同名文件夹。 */
    fun pickFolder(): File? {
        val chooser = javax.swing.JFileChooser().apply {
            fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
            dialogTitle = "选择要发送的文件夹"
        }
        return if (chooser.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) {
            chooser.selectedFile
        } else {
            null
        }
    }
}