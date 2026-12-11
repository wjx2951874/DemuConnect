package ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
    val localName: String,
    val localId: String,
) {
    var page by mutableStateOf(0)
    var revision by mutableStateOf(0)
        private set

    var autoAccept by mutableStateOf(engine.autoAccept)
    var clipboardSync by mutableStateOf(engine.clipboardSync)
    var relayEnabled by mutableStateOf(false)
    var startOnBoot by mutableStateOf(false)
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

    fun bump() { revision++ }

    val transfers = mutableStateListOf(
        TransferItem("demo1", "MIUI 相机原片_20261210.zip", 486_539_264, true, 0.62f, TransferState.Running, 24_800_000),
        TransferItem("demo2", "宿舍记录本_12月.pdf", 2_310_144, false, 1f, TransferState.Done),
    )
}