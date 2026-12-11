package ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** 已配对设备。later 由协议层填充真实数据。 */
data class PeerDevice(
    val id: String,
    val name: String,
    val model: String = "",
    val online: Boolean = false,
    val battery: Int = -1,
    val charging: Boolean = false,
    val ip: String = "",
    val link: String = "局域网",
)

/** 一条传输记录。 */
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

/** 界面状态。目前用演示数据，接上协议层后由 Engine 推送替换。 */
class AppUiState {
    var localName by mutableStateOf("翰德姆 的电脑")
    var localId by mutableStateOf("a3f1c9d2e4b70561")
    var autoAccept by mutableStateOf(true)
    var clipboardSync by mutableStateOf(true)
    var relayEnabled by mutableStateOf(true)
    var startOnBoot by mutableStateOf(false)
    var receiveDir by mutableStateOf("D:\\Demu\\接收")
    var page by mutableStateOf(0)

    val peers = mutableStateListOf(
        PeerDevice("9c2a7f31d8b04e55", "小米 15", "Xiaomi 15", online = true, battery = 82, ip = "192.168.1.23", link = "局域网"),
        PeerDevice("5e81b3c07a6d2f94", "Redmi Note 12 Turbo", "Redmi Note 12 Turbo", online = false, link = "上次 2 小时前"),
        PeerDevice("71d0af62c3b8e45a", "小米平板 6", "Xiaomi Pad 6", online = true, battery = 64, charging = true, ip = "192.168.1.41"),
    )

    val transfers = mutableStateListOf(
        TransferItem("t1", "MIUI 相机原片_20261210.zip", 486_539_264, incoming = true, progress = 0.62f, state = TransferState.Running, speed = 24_800_000),
        TransferItem("t2", "宿舍记录本_12月.pdf", 2_310_144, incoming = false, progress = 1f, state = TransferState.Done),
        TransferItem("t3", "毕业照_原图.zip", 1_248_000_000, incoming = true, progress = 1f, state = TransferState.Done),
    )

    // 配对弹窗
    var pairing by mutableStateOf(false)
    var pairCode by mutableStateOf("")
    var pairPeerName by mutableStateOf("")
    var pairWaiting by mutableStateOf(false)

    val onlineCount: Int get() = peers.count { it.online }
}