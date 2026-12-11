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

/** 一条传输记录。文件通道本周接，先用占位数据撑住版式。 */
data class TransferItem(
    val id: String,
    val name: String,
    val size: Long,
    val incoming: Boolean,
    val progress: Float,
    val state: TransferState,
    val speed: Long = 0,
)

enum class TransferState { Running, Done, Failed }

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

    /** 系统控制面板（开关、刷新率、文字输入、Wi-Fi、应用列表）。 */
    var showSystemPanel by mutableStateOf(false)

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

    val transfers = mutableStateListOf(
        TransferItem("demo1", "MIUI 相机原片_20261210.zip", 486_539_264, true, 0.62f, TransferState.Running, 24_800_000),
        TransferItem("demo2", "宿舍记录本_12月.pdf", 2_310_144, false, 1f, TransferState.Done),
    )
}