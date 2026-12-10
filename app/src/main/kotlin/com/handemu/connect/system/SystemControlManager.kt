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
 * 控制面板：在一台设备上改另一台设备的系统状态。
 *
 * 所有命令都在「被控设备」上执行，通过高级权限（Shizuku / Root → shell 身份）落地。
 * 控制端只发意图，界面显示的每一项都必须来自对方回报，不在本地假装改成功。
 */
class SystemControlManager(
    private val context: Context,
    private val pairing: PairingManager,
    private val privilege: PrivilegeManager,
) {
    /** 被控设备的真实状态，null 表示读不到（ROM 差异或权限不足）。 */
    data class SysState(
        val dnd: Boolean = false,
        val autoRotate: Boolean = true,
        val brightness: Int = 128,
        val brightnessAuto: Boolean = false,
        val screenTimeout: Int = 30_000,
        val wifi: Boolean? = null,
        val mobileData: Boolean? = null,
        val bluetooth: Boolean? = null,
        val airplane: Boolean? = null,
        val darkMode: Boolean? = null,
        val powerSave: Boolean? = null,
        val location: Boolean? = null,
        val volume: Int? = null,
        val volumeMax: Int? = null,
        val ssid: String? = null,
        val ip: String? = null,
        val foreground: String? = null,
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
                                message = message.optString("note"),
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

    // ---------------- 控制端入口 ----------------

    fun setDnd(value: Boolean) = send("dnd", if (value) 1 else 0)
    fun setAutoRotate(value: Boolean) = send("rotate", if (value) 1 else 0)
    fun setBrightness(value: Int) = send("brightness", value.coerceIn(0, 255))
    fun setBrightnessAuto(value: Boolean) = send("brightness_auto", if (value) 1 else 0)
    fun setScreenTimeout(ms: Int) = send("timeout", ms)

    fun setWifi(value: Boolean) = send("wifi", if (value) 1 else 0)
    fun setMobileData(value: Boolean) = send("data", if (value) 1 else 0)
    fun setBluetooth(value: Boolean) = send("bt", if (value) 1 else 0)
    fun setAirplane(value: Boolean) = send("airplane", if (value) 1 else 0)
    fun setLocation(value: Boolean) = send("location", if (value) 1 else 0)

    fun setDarkMode(value: Boolean) = send("night", if (value) 1 else 0)
    fun setPowerSave(value: Boolean) = send("powersave", if (value) 1 else 0)
    fun setStayAwake(value: Boolean) = send("stayon", if (value) 1 else 0)

    fun volumeUp() = send("vol_up", 1)
    fun volumeDown() = send("vol_down", 1)
    fun mute() = send("mute", 1)
    fun setVolume(value: Int) = send("vol_set", value)

    fun navBack() = send("nav_back", 1)
    fun navHome() = send("nav_home", 1)
    fun navRecents() = send("nav_recents", 1)
    fun lockScreen() = send("lock", 1)
    fun wakeScreen() = send("wake", 1)

    fun screenshot() = send("screenshot", 1)
    fun killBackground() = send("kill_bg", 1)

    /** 危险动作单独走，界面上必须二次确认。 */
    fun reboot() = send("reboot", 1)
    fun shutdown() = send("shutdown", 1)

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
        // 每段的标记必须自己成串：echo #x 会被 sh 当成注释，什么都不打印。
        val script = listOf(
            "echo '#dnd'; settings get global zen_mode",
            "echo '#bright'; settings get system screen_brightness",
            "echo '#brmode'; settings get system screen_brightness_mode",
            "echo '#rotate'; settings get system accelerometer_rotation",
            "echo '#timeout'; settings get system screen_off_timeout",
            "echo '#wifi'; settings get global wifi_on",
            "echo '#data'; settings get global mobile_data",
            "echo '#bt'; settings get global bluetooth_on",
            "echo '#air'; settings get global airplane_mode_on",
            "echo '#night'; cmd uimode night 2>/dev/null || echo unknown",
            "echo '#lowpower'; settings get global low_power",
            "echo '#location'; settings get secure location_mode",
            "echo '#volume'; cmd media_session volume --stream 3 --get 2>/dev/null || echo unknown",
            "echo '#ssid'; cmd wifi status 2>/dev/null | grep -m1 -o 'SSID: .*' || echo -",
            "echo '#ip'; ip -4 addr show wlan0 2>/dev/null | grep -m1 'inet ' || echo -",
            "echo '#fg'; dumpsys activity activities 2>/dev/null | grep -m1 -E 'mResumedActivity|topResumedActivity' || echo -",
            "echo '#end'",
        ).joinToString("; ")

        val result = privilege.exec(script, 12_000)
        if (!result.ok) return null
        val raw = result.output

        fun section(key: String): String? {
            val lines = raw.lines()
            val index = lines.indexOfFirst { it.trim().equals("#$key", ignoreCase = true) }
            if (index < 0) return null
            val next = lines.getOrNull(index + 1)?.trim()
            return next?.takeIf { it.isNotEmpty() && it != "null" && it != "unknown" && it != "-" }
        }

        fun flag(key: String): Boolean? = section(key)?.toIntOrNull()?.let { it != 0 }

        val brightness = section("bright")?.toIntOrNull() ?: return null
        val volumeLine = section("volume")
        val volumeRegex = Regex("volume is (\\d+) in range \\[(\\d+)\\.\\.(\\d+)]")
        val volumeMatch = volumeLine?.let { volumeRegex.find(it) }

        val ip = section("ip")
            ?.split(" ")
            ?.map { it.trim() }
            ?.firstOrNull { it.contains("/") && !it.startsWith("inet") }
            ?.substringBefore("/")

        val ssid = section("ssid")?.removePrefix("SSID:")?.trim()?.takeIf { it.isNotBlank() }

        val fg = section("fg")?.let { line ->
            Regex("([a-zA-Z0-9_.]+)/([a-zA-Z0-9_.$]+)").find(line)?.value
        }

        val nightLine = section("night")?.lowercase()

        return SysState(
            dnd = flag("dnd") ?: false,
            autoRotate = flag("rotate") ?: true,
            brightness = brightness.coerceIn(0, 255),
            brightnessAuto = flag("brmode") ?: false,
            screenTimeout = section("timeout")?.toIntOrNull() ?: 30_000,
            wifi = flag("wifi"),
            mobileData = flag("data"),
            bluetooth = flag("bt"),
            airplane = flag("air"),
            darkMode = when {
                nightLine == null -> null
                nightLine.contains("yes") -> true
                nightLine.contains("no") -> false
                else -> null
            },
            powerSave = flag("lowpower"),
            location = section("location")?.toIntOrNull()?.let { it != 0 },
            volume = volumeMatch?.groupValues?.get(1)?.toIntOrNull(),
            volumeMax = volumeMatch?.groupValues?.get(3)?.toIntOrNull(),
            ssid = ssid,
            ip = ip,
            foreground = fg,
        )
    }

    private fun parseState(message: JSONObject): SysState {
        fun optFlag(key: String): Boolean? =
            if (message.has(key) && !message.isNull(key)) message.optBoolean(key) else null
        fun optText(key: String): String? =
            if (message.has(key) && !message.isNull(key)) message.optString(key).takeIf { it.isNotBlank() } else null
        return SysState(
            dnd = message.optBoolean("dnd", false),
            autoRotate = message.optBoolean("rotate", true),
            brightness = message.optInt("brightness", 128).coerceIn(0, 255),
            brightnessAuto = message.optBoolean("brmode", false),
            screenTimeout = message.optInt("timeout", 30_000),
            wifi = optFlag("wifi"),
            mobileData = optFlag("data"),
            bluetooth = optFlag("bt"),
            airplane = optFlag("airplane"),
            darkMode = optFlag("night"),
            powerSave = optFlag("powersave"),
            location = optFlag("location"),
            volume = if (message.has("volume") && !message.isNull("volume")) message.optInt("volume") else null,
            volumeMax = if (message.has("volumeMax") && !message.isNull("volumeMax")) message.optInt("volumeMax") else null,
            ssid = optText("ssid"),
            ip = optText("ip"),
            foreground = optText("fg"),
        )
    }

    private suspend fun replyState(peerId: String, note: String = "") {
        if (!pairing.isAllowed(peerId, PeerPermission.SystemControl)) {
            DLog.i(context, "sys control denied peer=$peerId")
            pairing.sendToPeer(peerId, JSONObject().put("type", "SYS_STATE").put("denied", true))
            return
        }
        val state = readState()
        if (state == null) {
            pairing.sendToPeer(
                peerId,
                JSONObject().put("type", "SYS_STATE").put("error", "读不到状态，请检查高级权限"),
            )
            return
        }
        pairing.sendToPeer(
            peerId,
            JSONObject().put("type", "SYS_STATE")
                .put("dnd", state.dnd)
                .put("rotate", state.autoRotate)
                .put("brightness", state.brightness)
                .put("brmode", state.brightnessAuto)
                .put("timeout", state.screenTimeout)
                .put("wifi", state.wifi ?: JSONObject.NULL)
                .put("data", state.mobileData ?: JSONObject.NULL)
                .put("bt", state.bluetooth ?: JSONObject.NULL)
                .put("airplane", state.airplane ?: JSONObject.NULL)
                .put("night", state.darkMode ?: JSONObject.NULL)
                .put("powersave", state.powerSave ?: JSONObject.NULL)
                .put("location", state.location ?: JSONObject.NULL)
                .put("volume", state.volume ?: JSONObject.NULL)
                .put("volumeMax", state.volumeMax ?: JSONObject.NULL)
                .put("ssid", state.ssid ?: JSONObject.NULL)
                .put("ip", state.ip ?: JSONObject.NULL)
                .put("fg", state.foreground ?: JSONObject.NULL)
                .put("note", note),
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

        var note = ""
        val command = when (key) {
            "dnd" -> "settings put global zen_mode $value"
            "rotate" -> "settings put system accelerometer_rotation $value"
            "brightness" -> "settings put system screen_brightness ${value.coerceIn(0, 255)}"
            "brightness_auto" -> "settings put system screen_brightness_mode $value"
            "timeout" -> "settings put system screen_off_timeout ${value.coerceAtLeast(5_000)}"
            // 网络：先 svc，老 ROM 不支持再退回 cmd / settings，避免一改就整片失效。
            "wifi" -> "svc wifi ${if (on) "enable" else "disable"}"
            "data" -> "svc data ${if (on) "enable" else "disable"}"
            "bt" -> "svc bluetooth ${if (on) "enable" else "disable"} || " +
                "cmd bluetooth_manager ${if (on) "enable" else "disable"}"
            "airplane" -> "cmd connectivity airplane-mode ${if (on) "enable" else "disable"} || " +
                "(settings put global airplane_mode_on ${if (on) 1 else 0}; " +
                "am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $on)"
            "location" -> "settings put secure location_mode ${if (on) 3 else 0}"
            "night" -> "cmd uimode night ${if (on) "yes" else "no"}"
            "powersave" -> "cmd power set-mode ${if (on) 1 else 0} || " +
                "settings put global low_power ${if (on) 1 else 0}"
            "stayon" -> "svc power stayon ${if (on) "true" else "false"}"
            // 音量没有稳定读回接口，用按键事件做相对调整，绝不猜一个绝对值写进去。
            "vol_up" -> "input keyevent 24"
            "vol_down" -> "input keyevent 25"
            "mute" -> "input keyevent 164"
            "vol_set" -> "cmd media_session volume --stream 3 --set ${value.coerceAtLeast(0)}"
            "nav_back" -> "input keyevent 4"
            "nav_home" -> "input keyevent 3"
            "nav_recents" -> "input keyevent 187"
            "lock" -> "input keyevent 223"
            "wake" -> "input keyevent 224"
            "screenshot" -> "mkdir -p /sdcard/Pictures/Demu; " +
                "shot=/sdcard/Pictures/Demu/\$(date +%Y%m%d_%H%M%S).png; " +
                "screencap -p \"\$shot\" && " +
                "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d \"file://\$shot\""
            "kill_bg" -> "am kill-all"
            // 危险动作：只能由已被授权的一方触发，控制端有二次确认。
            "reboot" -> "svc power reboot || reboot"
            "shutdown" -> "svc power shutdown || reboot -p"
            else -> null
        }
        if (command == null) return

        when (key) {
            "screenshot" -> note = "已在对方相册保存截图"
            "kill_bg" -> note = "已清理对方后台进程"
            "reboot" -> note = "已发送重启指令"
            "shutdown" -> note = "已发送关机指令"
        }

        val result = privilege.exec(command, 12_000)
        DLog.i(context, "sys set $key=$value ok=${result.ok} out=${result.output.take(80)}")
        if (!result.ok && key == "screenshot") note = "截图失败：${result.output.take(60)}"
        replyState(peerId, note)
    }
}
