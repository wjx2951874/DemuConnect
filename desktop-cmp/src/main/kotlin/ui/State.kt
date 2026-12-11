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
    val localName: String,
    val localId: String,
) {
    var page by mutableStateOf(0)
    /** 流转页的页签：0 文件，1 消息。 */
    var flowTab by mutableStateOf(0)

    /** 流转页顶部的一句提示（没有在线设备、拖了文件夹之类）。 */
    var flowNotice by mutableStateOf("")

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

    /** 拖文件时如果没有显式选设备，就发给第一个在线的。 */
    fun targetPeerId(): String? =
        engine.peers.firstOrNull { it.id == selectedPeerId && it.online }?.id
            ?: engine.peers.firstOrNull { it.online }?.id

    /** 文件真正落地：直连优先（局域网 → iroh 打洞），中继只是打不通时的兜底。 */
    fun sendFiles(files: List<File>) {
        val usable = files.filter { it.isFile && !it.isDirectory }
        if (usable.isEmpty()) {
            flowNotice = "只支持文件，暂不支持整个文件夹"
            return
        }
        val peerId = targetPeerId()
        if (peerId == null) {
            flowNotice = "没有在线的设备，先把手机连上"
            return
        }
        flowNotice = ""
        usable.forEach { engine.files.offer(peerId, it) }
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
}