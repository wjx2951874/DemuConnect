package com.handemu.connect.system

import android.content.Context
import com.handemu.connect.DLog
import com.handemu.connect.pairing.PairingManager
import com.handemu.connect.pairing.PeerPermission
import com.handemu.connect.privilege.PrivilegeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 控制面板：在一台设备上改另一台设备的系统开关与网络状态。
 *
 * 所有命令都在「被控设备」上执行，通过高级权限（Shizuku / Root）落地，
 * 控制端只发意图、显示对方回报的真实状态，不在本地假装改成功。
 */
class SystemControlManager(
    private val context: Context,
    private val pairing: PairingManager,
    private val privilege: PrivilegeManager,
) {
    /** 被控设备的真实状态，null 表示还没读到。 */
    data class SysState(
        val dnd: Boolean = false,
        val autoRotate: Boolean = true,
        val brightness: Int = 128,
        /** 网络三项读不到时是 null（部分 ROM 不写这几条 settings），界面显示「—」但仍可操作。 */
        val wifi: Boolean? = null,
        val mobileData: Boolean? = null,
        val bluetooth: Boolean? = null,
        val airplane: Boolean? = null,
    )

    data class UiState(
        val peerId: String? = null,
        val peerName: String = "",
        val state: SysState? = null,
        val busy: Boolean = false,
        val message: String = "",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _ui = MutableStateFlow(UiState())
    val ui = _ui.asStateFlow()

    init {
        pairing.addLinkMessageHandler { peerId, message ->
            when (message.optString("type")) {
                "SYS_REQ" -> scope.launch { replyState(peerId) }
                "SYS_SET" -> scope.launch { applyRemote(peerId, message) }
                "SYS_STATE" -> {
                    if (peerId == _ui.value.peerId) {
                        _ui.update {
                            it.copy(
                                state = parseState(message),
                                busy = false,
                                message = "",
                            )
                        }
                    }
                }
            }
        }
    }

    fun open(peerId: String, peerName: String) {
        _ui.value = UiState(peerId = peerId, peerName = peerName, busy = true, message = "正在读取对方状态…")
        scope.launch {
            if (!pairing.sendToPeer(peerId, JSONObject().put("type", "SYS_REQ"))) {
                _ui.update { it.copy(busy = false, message = "对方不在线，读不到当前状态") }
            }
        }
    }

    fun close() {
        _ui.value = UiState()
    }

    fun refresh() {
        val peerId = _ui.value.peerId ?: return
        open(peerId, _ui.value.peerName)
    }

    fun setDnd(value: Boolean) = send("dnd", if (value) 1 else 0)
    fun setAutoRotate(value: Boolean) = send("rotate", if (value) 1 else 0)
    fun setBrightness(value: Int) = send("brightness", value.coerceIn(0, 255))
    fun volumeUp() = send("vol_up", 1)
    fun volumeDown() = send("vol_down", 1)
    fun mute() = send("mute", 1)

    fun setWifi(value: Boolean) = send("wifi", if (value) 1 else 0)
    fun setMobileData(value: Boolean) = send("data", if (value) 1 else 0)
    fun setBluetooth(value: Boolean) = send("bt", if (value) 1 else 0)
    fun setAirplane(value: Boolean) = send("airplane", if (value) 1 else 0)

    /** 导航键：被控端前台应用里的返回 / 主页 / 最近任务。 */
    fun navBack() = send("nav_back", 1)
    fun navHome() = send("nav_home", 1)
    fun navRecents() = send("nav_recents", 1)

    fun lockScreen() = send("lock", 1)
    fun wakeScreen() = send("wake", 1)

    private fun send(key: String, value: Int) {
        val peerId = _ui.value.peerId ?: return
        _ui.update { it.copy(busy = true, message = "") }
        scope.launch {
            val ok = pairing.sendToPeer(
                peerId,
                JSONObject().put("type", "SYS_SET").put("key", key).put("value", value),
            )
            if (!ok) _ui.update { it.copy(busy = false, message = "对方不在线") }
        }
    }

    // ---------------- 被控端 ----------------

    private suspend fun readState(): SysState? {
        val result = privilege.exec(
            "settings get global zen_mode; " +
                "settings get system screen_brightness; " +
                "settings get system accelerometer_rotation; " +
                "settings get global wifi_on; " +
                "settings get global mobile_data; " +
                "settings get global bluetooth_on; " +
                "settings get global airplane_mode_on",
            8_000,
        )
        if (!result.ok) return null
        val lines = result.output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size < 3) return null
        fun flag(index: Int): Boolean? = lines.getOrNull(index)?.toIntOrNull()?.let { it != 0 }
        return SysState(
            dnd = flag(0) ?: false,
            brightness = (lines[1].toIntOrNull() ?: 128).coerceIn(0, 255),
            autoRotate = flag(2) ?: true,
            wifi = flag(3),
            mobileData = flag(4),
            bluetooth = flag(5),
            airplane = flag(6),
        )
    }

    private fun parseState(message: JSONObject): SysState {
        fun optFlag(key: String): Boolean? =
            if (message.has(key) && !message.isNull(key)) message.optBoolean(key) else null
        return SysState(
            dnd = message.optBoolean("dnd", false),
            autoRotate = message.optBoolean("rotate", true),
            brightness = message.optInt("brightness", 128).coerceIn(0, 255),
            wifi = optFlag("wifi"),
            mobileData = optFlag("data"),
            bluetooth = optFlag("bt"),
            airplane = optFlag("airplane"),
        )
    }

    private suspend fun replyState(peerId: String) {
        if (!pairing.isAllowed(peerId, PeerPermission.SystemControl)) {
            DLog.i(context, "sys control denied peer=$peerId")
            pairing.sendToPeer(
                peerId,
                JSONObject().put("type", "SYS_STATE").put("denied", true),
            )
            return
        }
        val state = readState()
        if (state == null) {
            pairing.sendToPeer(peerId, JSONObject().put("type", "SYS_STATE").put("error", "读不到状态，请检查高级权限"))
            return
        }
        pairing.sendToPeer(
            peerId,
            JSONObject().put("type", "SYS_STATE")
                .put("dnd", state.dnd)
                .put("rotate", state.autoRotate)
                .put("brightness", state.brightness)
                .put("wifi", state.wifi ?: JSONObject.NULL)
                .put("data", state.mobileData ?: JSONObject.NULL)
                .put("bt", state.bluetooth ?: JSONObject.NULL)
                .put("airplane", state.airplane ?: JSONObject.NULL),
        )
    }

    private suspend fun applyRemote(peerId: String, message: JSONObject) {
        if (!pairing.isAllowed(peerId, PeerPermission.SystemControl)) {
            DLog.i(context, "sys set denied peer=$peerId")
            pairing.sendToPeer(peerId, JSONObject().put("type", "SYS_STATE").put("denied", true))
            return
        }
        val key = message.optString("key")
        val value = message.optInt("value")
        val on = value != 0
        val command = when (key) {
            "dnd" -> "settings put global zen_mode $value"
            "rotate" -> "settings put system accelerometer_rotation $value"
            "brightness" -> "settings put system screen_brightness ${value.coerceIn(0, 255)}"
            // 音量没有稳定的读回接口，用按键事件做相对调整，绝不猜一个绝对值写进去。
            "vol_up" -> "input keyevent 24"
            "vol_down" -> "input keyevent 25"
            "mute" -> "input keyevent 164"
            // 网络：先走 svc，老 ROM 上 svc 不支持再退回 cmd / settings，避免一改就整片失效。
            "wifi" -> "svc wifi ${if (on) "enable" else "disable"}"
            "data" -> "svc data ${if (on) "enable" else "disable"}"
            "bt" -> "svc bluetooth ${if (on) "enable" else "disable"} || " +
                "cmd bluetooth_manager ${if (on) "enable" else "disable"}"
            "airplane" -> "cmd connectivity airplane-mode ${if (on) "enable" else "disable"} || " +
                "(settings put global airplane_mode_on ${if (on) 1 else 0}; " +
                "am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $on)"
            "nav_back" -> "input keyevent 4"
            "nav_home" -> "input keyevent 3"
            "nav_recents" -> "input keyevent 187"
            "lock" -> "input keyevent 223"
            "wake" -> "input keyevent 224"
            else -> null
        }
        if (command == null) return
        val result = privilege.exec(command, 6_000)
        DLog.i(context, "sys set $key=$value ok=${result.ok} out=${result.output.take(60)}")
        replyState(peerId)
    }
}
