package com.handemu.connect.system

import android.content.Context
import com.handemu.connect.DLog
import com.handemu.connect.pairing.PairingManager
import com.handemu.connect.pairing.PeerPermission
import com.handemu.connect.privilege.PrivilegeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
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
        /** Wi-Fi 开关（cmd wifi status 读，不依赖 settings）。 */
        val wifiEnabled: Boolean? = null,
        /** 蜂窝数据是否真的连着（telephony 状态，不是用户偏好）。 */
        val dataActive: Boolean? = null,
        val wifiList: List<WifiNet> = emptyList(),
        /** 移动数据的原始读数，只用来排查 ROM 差异。 */
        val dataDebug: String = "",
        /** 数据漫游开关。 */
        val roaming: Boolean? = null,
        /** 当前峰值刷新率，单位 Hz；读不到就是 null。 */
        val refreshRate: Float? = null,
        /** 前台应用的包名，用来精确强停，避免误杀。 */
        val fgPkg: String? = null,
        /** 物理分辨率，遥控手势要按比例换算成像素。 */
        val screenW: Int = 0,
        val screenH: Int = 0,
        /** 当前显示密度，改 DPI 后用来回显。 */
        val dpi: Int? = null,
        /** 蜂窝信号原始描述，例如「-95dBm 4/5」。 */
        val signal: String? = null,
        val operatorName: String? = null,
        /** 最近一次 ping 的往返毫秒。 */
        val latencyMs: Int? = null,
        /** 无障碍总开关。 */
        val a11y: Boolean? = null,
        /** 已安装的第三方应用，只在「应用」页需要时拉取。 */
        val apps: List<AppInfo> = emptyList(),
        /** 对方设备当前真正用的提权通道（Root / Shizuku），决定哪些项能用。 */
        val channel: String = "",
        /** 对方是否有 Root：只有 Root 才能做移动数据、飞行模式这类被 shell 拦住的操作。 */
        val rootReady: Boolean = false,
    )

    /** 第三方应用条目。只带包名，界面按包名显示，不猜中文名。 */
    data class AppInfo(val pkg: String = "")

    /** 一条可连的 Wi-Fi。saved 表示对方已保存过（可免密直连）。 */
    data class WifiNet(
        val ssid: String = "",
        val saved: Boolean = false,
        val secured: Boolean = true,
    )

    data class UiState(
        val peerId: String? = null,
        val peerName: String = "",
        val state: SysState? = null,
        val busy: Boolean = false,
        val message: String = "",
        /** Wi-Fi 扫描进行中。 */
        val scanning: Boolean = false,
        /** 上次拿到真实状态的时间戳，界面用来显示「更新于」。 */
        val updatedAt: Long = 0L,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** 面板开着的时候持续对表，避免「点了没反应」和状态停留在旧值。 */
    private var pollJob: Job? = null
    private val _ui = MutableStateFlow(UiState())
    val ui = _ui.asStateFlow()

    init {
        pairing.addLinkMessageHandler { peerId, message ->
            when (message.optString("type")) {
                "SYS_REQ" -> scope.launch { replyState(peerId) }
                "SYS_SET" -> scope.launch { applyRemote(peerId, message) }
                "SYS_SCAN" -> scope.launch { replyWifi(peerId) }
                "SYS_APPS" -> scope.launch { replyApps(peerId) }
                "SYS_APPS_RES" -> {
                    if (peerId == _ui.value.peerId) {
                        val list = ArrayList<AppInfo>()
                        val array = message.optJSONArray("list")
                        if (array != null) {
                            for (i in 0 until array.length()) {
                                val pkg = array.optString(i)
                                if (pkg.isNotBlank()) list += AppInfo(pkg)
                            }
                        }
                        _ui.update { it.copy(state = it.state?.copy(apps = list)) }
                    }
                }
                "SYS_WIFI" -> {
                    if (peerId == _ui.value.peerId) {
                        val list = parseWifiList(message.optJSONArray("list"))
                        _ui.update {
                            it.copy(
                                state = it.state?.copy(wifiList = list),
                                scanning = false,
                                message = if (list.isEmpty()) "没扫到网络：对方 Wi-Fi 可能关着，或系统拒绝扫描" else "",
                            )
                        }
                    }
                }
                "SYS_STATE" -> {
                    if (peerId == _ui.value.peerId) {
                        val echoKey = message.optString("echo")
                        if (echoKey.isNotBlank()) {
                            // 对方已把命令执行完，先按请求值落定，界面立刻响应；
                            // 真实状态随后由完整回报覆盖，避免为了「读准」卡住手感。
                            _ui.update {
                                it.copy(
                                    state = optimistic(it.state, echoKey, message.optBoolean("echoOn")),
                                    busy = false,
                                    message = message.optString("note"),
                                )
                            }
                        } else {
                            val parsed = parseState(message)
                            _ui.update {
                                // 完整状态不带 Wi-Fi 列表，别把刚扫到的结果冲掉。
                                val merged = if (parsed.wifiList.isEmpty()) {
                                    parsed.copy(wifiList = it.state?.wifiList ?: emptyList())
                                } else {
                                    parsed
                                }
                                it.copy(
                                    state = merged,
                                    busy = false,
                                    updatedAt = System.currentTimeMillis(),
                                    message = message.optString("note"),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fun open(peerId: String, peerName: String) {
        _ui.value = UiState(
            peerId = peerId,
            peerName = peerName,
            busy = true,
            message = "正在读取对方状态…",
            scanning = true,
        )
        request(peerId)
        rescanWifi()
        startPolling(peerId)
    }

    fun close() {
        pollJob?.cancel()
        pollJob = null
        _ui.value = UiState()
    }

    private fun request(peerId: String) {
        scope.launch {
            if (!pairing.sendToPeer(peerId, JSONObject().put("type", "SYS_REQ"))) {
                _ui.update { it.copy(busy = false, message = "对方不在线，读不到当前状态") }
            }
        }
    }

    private fun startPolling(peerId: String) {
        pollJob?.cancel()
        pollJob = scope.launch {
            var tick = 0
            while (true) {
                // 1.5 秒一次全量对表，比原来 3 秒明显跟手；执行命令期间跳过，避免闪回旧值。
                delay(1_500)
                if (_ui.value.peerId != peerId) return@launch
                if (!_ui.value.busy) {
                    pairing.sendToPeer(peerId, JSONObject().put("type", "SYS_REQ"))
                }
                // Wi-Fi 扫描结果变化慢，6 秒补一次就够，太频繁会被系统限流。
                tick++
                if (tick % 4 == 0 && !_ui.value.busy) {
                    pairing.sendToPeer(peerId, JSONObject().put("type", "SYS_SCAN"))
                }
            }
        }
    }

    /** 拉取对方已安装的第三方应用（只在「应用」页需要时调）。 */
    fun loadApps() {
        val peerId = _ui.value.peerId ?: return
        scope.launch { pairing.sendToPeer(peerId, JSONObject().put("type", "SYS_APPS")) }
    }

    /** 主动重扫 Wi-Fi：对方执行 `cmd wifi start-scan` 后再取扫描结果。 */
    fun rescanWifi() {
        val peerId = _ui.value.peerId ?: return
        _ui.update { it.copy(scanning = true, message = "") }
        scope.launch {
            if (!pairing.sendToPeer(peerId, JSONObject().put("type", "SYS_SCAN"))) {
                _ui.update { it.copy(scanning = false, message = "对方不在线") }
                return@launch
            }
            // 对方不回应时不要永远转圈。
            delay(8_000)
            if (_ui.value.scanning) _ui.update { it.copy(scanning = false) }
        }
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
    fun setRoaming(value: Boolean) = send("roam", if (value) 1 else 0)

    /** 峰值刷新率，单位 Hz；部分机型还要求同时设 min_refresh_rate 才真的锁住。 */
    fun setRefreshRate(hz: Int) = send("rr", hz)

    /** 往对方当前聚焦的输入框注入文字（仅 ASCII，中文走剪贴板）。 */
    fun sendText(text: String) = sendArg("text", text.replace("\n", " "))

    /** 手势遥控：按屏幕比例换算，不依赖本机分辨率。 */
    fun gesture(kind: String) = send(kind, 1)

    /** 媒体控制：play / pause / next / prev。 */
    fun media(action: String) = sendArg("media", action, "已发送媒体指令")

    /** 显示密度。 */
    fun setDpi(dpi: Int) = send("dpi", dpi)

    /** 恢复默认分辨率与密度。 */
    fun resetDisplay() = send("display_reset", 1)

    /** 让对方 ping 一次公共 DNS，测链路往返。 */
    fun ping() = send("diag_ping", 1)

    /** 无障碍总开关。 */
    fun setA11y(on: Boolean) = send("a11y", if (on) 1 else 0)

    /** N 分钟后锁屏 / 静音。 */
    fun laterLock(minutes: Int) = sendArg("later_lock", minutes.toString(), "$minutes 分钟后锁屏")
    fun laterMute(minutes: Int) = sendArg("later_mute", minutes.toString(), "$minutes 分钟后静音")

    fun appStart(pkg: String) = sendArg("app_start", pkg, "正在启动 $pkg")

    /**
     * 让对方执行一次「点击那条通知」。
     * 点击动作只存在对方内存里，这里只回传 key；对方查不到就退回打开应用首页。
     */
    fun notificationClickOn(peerId: String, notificationKey: String, packageName: String) {
        if (peerId.isBlank() || notificationKey.isBlank()) return
        scope.launch {
            val ok = pairing.sendToPeer(
                peerId,
                JSONObject().put("type", "SYS_SET")
                    .put("key", "notification_click")
                    .put("arg", notificationKey)
                    .put("pkg", packageName)
                    .put("value", 1),
            )
            if (!ok) DLog.i(context, "notification_click 下发失败：对方不在线 peer=$peerId")
        }
    }

    /**
     * 让指定设备打开某个应用，不要求先打开控制面板。
     * 通知上的「打开对方 App」走这里：用户点一下，对方屏幕直接切到那个应用。
     */
    fun appStartOn(peerId: String, pkg: String) {
        if (peerId.isBlank() || pkg.isBlank()) return
        scope.launch {
            val ok = pairing.sendToPeer(
                peerId,
                JSONObject().put("type", "SYS_SET")
                    .put("key", "app_start")
                    .put("arg", pkg)
                    .put("value", 1),
            )
            if (!ok) DLog.i(context, "app_start 下发失败：对方不在线 peer=$peerId")
        }
    }
    fun appStop(pkg: String) = sendArg("app_stop", pkg, "已强停 $pkg")
    fun appUninstall(pkg: String) = sendArg("app_uninstall", pkg, "已卸载 $pkg")
    fun trimCaches() = send("app_trim", 1)

    /** 录 15 秒屏幕，存对方相册。 */
    fun recordScreen() = send("cap15", 1)

    /** 强停对方当前前台应用（按包名，不猜）。 */
    fun killForeground() = send("killfg", 1)

    fun rebootRecovery() = send("reboot_recovery", 1)
    fun rebootFastboot() = send("reboot_fastboot", 1)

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

    /** 连接某个 Wi-Fi：开放网络直接连，加密网络必须带密码。 */
    fun connectWifi(net: WifiNet, password: String = "") {
        val arg = JSONObject()
            .put("ssid", net.ssid)
            .put("sec", if (net.secured) "wpa2" else "open")
            .put("pass", password)
        sendArg("wifi_connect", arg.toString(), note = "正在连接「${net.ssid}」…")
    }

    fun forgetWifi(net: WifiNet) = sendArg("wifi_forget", net.ssid, note = "正在移除「${net.ssid}」…")

    fun screenshot() = send("screenshot", 1)
    fun killBackground() = send("kill_bg", 1)

    /** 危险动作单独走，界面上必须二次确认。 */
    fun reboot() = send("reboot", 1)
    fun shutdown() = send("shutdown", 1)

    private fun send(key: String, value: Int) {
        val peerId = _ui.value.peerId ?: return
        // 点下去先按期望值更新界面，不让开关「点了不动」；真实值随对方回报覆盖。
        _ui.update {
            it.copy(busy = true, message = "已下发，等对方确认…", state = optimistic(it.state, key, value != 0))
        }
        scope.launch {
            val ok = pairing.sendToPeer(
                peerId,
                JSONObject().put("type", "SYS_SET").put("key", key).put("value", value),
            )
            if (!ok) _ui.update { it.copy(busy = false, message = "对方不在线") }
            if (ok) {
                // 回包丢了也不能让「同步中」永久挂着。
                delay(6_000)
                if (_ui.value.busy) _ui.update { it.copy(busy = false, message = "对方没有回应，稍后自动重读") }
            }
        }
    }

    private fun sendArg(key: String, arg: String, note: String = "") {
        val peerId = _ui.value.peerId ?: return
        _ui.update { it.copy(busy = true, message = note.ifBlank { "已下发，等对方确认…" }) }
        scope.launch {
            val ok = pairing.sendToPeer(
                peerId,
                JSONObject().put("type", "SYS_SET").put("key", key).put("arg", arg).put("value", 1),
            )
            if (!ok) _ui.update { it.copy(busy = false, message = "对方不在线") }
        }
    }

    /** 本地先把开关拨到期望值，只影响显示，不参与任何判断。 */
    private fun optimistic(state: SysState?, key: String, on: Boolean): SysState? {
        state ?: return null
        return when (key) {
            "wifi" -> state.copy(wifi = on)
            "data" -> state.copy(mobileData = on, dataActive = if (on) state.dataActive else false)
            "bt" -> state.copy(bluetooth = on)
            "airplane" -> state.copy(airplane = on)
            "location" -> state.copy(location = on)
            "night" -> state.copy(darkMode = on)
            "powersave" -> state.copy(powerSave = on)
            "rotate" -> state.copy(autoRotate = on)
            else -> state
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
            // 双卡/定制 ROM 的键名五花八门，索性把 mobile_data 系列全量抓回来自己判断。
            "echo '#msettings'; settings list global 2>/dev/null | grep -i 'mobile_data' | paste -sd, - || echo -",
            "echo '#bt'; settings get global bluetooth_on",
            "echo '#air'; settings get global airplane_mode_on",
            "echo '#night'; cmd uimode night 2>/dev/null || echo unknown",
            "echo '#lowpower'; settings get global low_power",
            "echo '#location'; settings get secure location_mode",
            "echo '#roam'; settings get global data_roaming",
            "echo '#rr'; settings get system peak_refresh_rate",
            "echo '#fgpkg'; dumpsys window 2>/dev/null | grep -m1 -o 'u0 [a-zA-Z0-9_.]*/' | head -1",
            "echo '#size'; wm size 2>/dev/null | tail -1",
            "echo '#dpi'; wm density 2>/dev/null | tail -1",
            "echo '#sig'; dumpsys telephony.registry 2>/dev/null | grep -m1 -o 'mSignalStrength=SignalStrength:[^,]*'",
            "echo '#op'; getprop gsm.sim.operator.alpha",
            "echo '#a11y'; settings get secure accessibility_enabled",
            "echo '#volume'; cmd media_session volume --stream 3 --get 2>/dev/null || echo unknown",
            "echo '#ssid'; cmd wifi status 2>/dev/null | grep -m1 -o 'SSID: .*' || echo -",
            "echo '#ip'; ip -4 addr show wlan0 2>/dev/null | grep -m1 'inet ' || echo -",
            "echo '#fg'; dumpsys activity activities 2>/dev/null | grep -m1 -E 'mResumedActivity|topResumedActivity' || echo -",
            // Wi-Fi 开关与蜂窝实连状态都不在 settings 里：前者要问 wifi 服务，后者要问 telephony。
            "echo '#wifien'; cmd wifi status 2>/dev/null | grep -m1 -o -E 'Wi-Fi is [a-z]+' || echo unknown",
            "echo '#mdata1'; settings get global mobile_data1",
            "echo '#mdata2'; settings get global mobile_data2",
            "echo '#tele'; dumpsys telephony.registry 2>/dev/null | grep -m1 -o 'mDataConnectionState=[0-9-]*' || echo -",
            "echo '#ipdata'; ip -4 addr 2>/dev/null | grep -m1 -E 'inet [0-9.]+/[0-9]+ .*(rmnet|ccmni|pdp|wwan)' || echo -",
            "echo '#conn'; dumpsys connectivity 2>/dev/null | grep -m1 -o 'MOBILE' || echo -",
            "echo '#end'",
        ).joinToString("; ")

        val result = privilege.exec(script, 12_000, preferRoot = true)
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

        // 双卡/定制 ROM：mobile_data、mobile_data1、mobile_data2 … 谁是 1 都算开着。
        val dataPairs = section("msettings")
            ?.split(",")
            ?.mapNotNull { item ->
                val key = item.substringBefore("=").trim()
                val value = item.substringAfter("=", "").trim().toIntOrNull()
                if (key.isBlank() || value == null) null else key to value
            }
            .orEmpty()
        val prefKnown = dataPairs.isNotEmpty()
        val prefOn = dataPairs.any { it.second == 1 }

        val teleOn = section("tele")?.substringAfter("=", "")?.trim()?.toIntOrNull()?.let { it in 1..3 }
            ?: false
        val ipData = section("ipdata")
        val mobileConnected = teleOn || ipData != null || section("conn") != null

        // 偏好值优先；读不到偏好时退一步按「是否真有蜂窝连接」判断，绝不再硬报关闭。
        val mobileData = when {
            prefKnown -> prefOn
            mobileConnected -> true
            else -> null
        }
        val dataDebug = buildString {
            if (prefKnown) append(dataPairs.joinToString(" ") { "${it.first}=${it.second}" }) else append("settings 无记录")
            append(" · tele=").append(section("tele") ?: "—")
            append(" · ip=").append(if (ipData != null) "有" else "无")
        }

        val wifiEnabled = when (val line = section("wifien")?.lowercase()) {
            null -> null
            else -> line.contains("enabled") && !line.contains("disabled") && !line.contains("unknown")
        }

        val dataActive = mobileConnected
        val sizeMatch = Regex("(\\d+)x(\\d+)").find(section("size").orEmpty())

        return SysState(
            dnd = flag("dnd") ?: false,
            autoRotate = flag("rotate") ?: true,
            brightness = brightness.coerceIn(0, 255),
            brightnessAuto = flag("brmode") ?: false,
            screenTimeout = section("timeout")?.toIntOrNull() ?: 30_000,
            // 开关值优先问 wifi 服务，settings 里的 wifi_on 在部分 ROM 上常年不动。
            wifi = wifiEnabled ?: flag("wifi"),
            mobileData = mobileData,
            bluetooth = flag("bt"),
            airplane = flag("air"),
            darkMode = when {
                nightLine == null -> null
                nightLine.contains("yes") -> true
                nightLine.contains("no") -> false
                else -> null
            },
            powerSave = flag("lowpower"),
            wifiEnabled = wifiEnabled,
            dataActive = dataActive,
            wifiList = emptyList(),
            dataDebug = dataDebug,
            roaming = flag("roam"),
            refreshRate = section("rr")?.toFloatOrNull(),
            fgPkg = section("fgpkg")?.substringAfter(" ", "")?.trimEnd('/')?.takeIf { it.isNotBlank() },
            screenW = sizeMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0,
            screenH = sizeMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0,
            dpi = Regex("(\\d+)").find(section("dpi").orEmpty())?.value?.toIntOrNull(),
            signal = section("sig")?.replace("mSignalStrength=SignalStrength:", "")?.trim()?.takeIf { it.isNotBlank() },
            operatorName = section("op")?.takeIf { it.isNotBlank() },
            a11y = flag("a11y"),
            location = section("location")?.toIntOrNull()?.let { it != 0 },
            volume = volumeMatch?.groupValues?.get(1)?.toIntOrNull(),
            volumeMax = volumeMatch?.groupValues?.get(3)?.toIntOrNull(),
            ssid = ssid,
            ip = ip,
            foreground = fg,
        )
    }

    /** 被控端：先让系统真的扫一次，再回传扫描结果，避免只读到几十分钟前的缓存。 */
    private suspend fun replyWifi(peerId: String) {
        if (!pairing.isAllowed(peerId, PeerPermission.SystemControl)) return
        val list = readWifiList()
        val array = org.json.JSONArray()
        list.forEach {
            array.put(
                JSONObject().put("ssid", it.ssid).put("saved", it.saved).put("secured", it.secured),
            )
        }
        pairing.sendToPeer(peerId, JSONObject().put("type", "SYS_WIFI").put("list", array))
    }

    /** 被控端：列出第三方应用，最多 80 个，够用又不至于把消息撑爆。 */
    private suspend fun replyApps(peerId: String) {
        if (!pairing.isAllowed(peerId, PeerPermission.SystemControl)) return
        val result = privilege.exec(
            "pm list packages -3 2>/dev/null | sed 's/package://' | sort | head -80",
            10_000,
            preferRoot = true,
        )
        val array = org.json.JSONArray()
        result.output.lines().map { it.trim() }.filter { it.isNotBlank() }
            .forEach { array.put(it) }
        pairing.sendToPeer(peerId, JSONObject().put("type", "SYS_APPS_RES").put("list", array))
    }

    /** 扫描结果 + 已保存网络。列表只用来点选，不参与任何自动连接。 */
    private suspend fun readWifiList(): List<WifiNet> {
        val result = privilege.exec(
            "cmd wifi start-scan >/dev/null 2>&1 ; sleep 1.2 ; " +
                "cmd wifi list-scan-results 2>/dev/null | grep -m 20 'SSID:' ; " +
                "echo '##saved' ; " +
                "cmd wifi list-networks 2>/dev/null | grep -m 20 'SSID:'",
            8_000,
            preferRoot = true,
        )
        if (!result.ok) return emptyList()
        val lines = result.output.lines()
        val split = lines.indexOfFirst { it.trim() == "##saved" }
        val scan = if (split >= 0) lines.take(split) else lines
        val savedLines = if (split >= 0) lines.drop(split + 1) else emptyList()

        fun ssidOf(line: String): String? {
            val start = line.indexOf("SSID:")
            if (start < 0) return null
            val rest = line.substring(start + 5).trim()
            val end = listOf(rest.indexOf(", "), rest.indexOf("\""), rest.indexOf(" BSSID"))
                .filter { it > 0 }
                .minOrNull() ?: rest.length
            return rest.substring(0, end).trim().trim('"').takeIf { it.isNotBlank() }
        }

        val saved = savedLines.mapNotNull { ssidOf(it) }.toSet()
        val seen = LinkedHashSet<String>()
        val list = ArrayList<WifiNet>()
        scan.forEach { line ->
            val ssid = ssidOf(line) ?: return@forEach
            if (!seen.add(ssid)) return@forEach
            val secured = listOf("WPA", "WEP", "SAE", "EAP", "PSK").any { line.contains(it, true) }
            list += WifiNet(ssid = ssid, saved = ssid in saved, secured = secured)
        }
        return list.sortedByDescending { if (it.saved) 1 else 0 }.take(12)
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
            wifiEnabled = optFlag("wifien"),
            dataActive = optFlag("dataActive"),
            dataDebug = message.optString("dataDebug"),
            roaming = optFlag("roam"),
            refreshRate = if (message.has("rr") && !message.isNull("rr")) message.optDouble("rr").toFloat() else null,
            fgPkg = optText("fgpkg"),
            screenW = message.optInt("sizeW", 0),
            screenH = message.optInt("sizeH", 0),
            dpi = if (message.has("dpi") && !message.isNull("dpi")) message.optInt("dpi") else null,
            signal = optText("sig"),
            operatorName = optText("op"),
            a11y = optFlag("a11y"),
            channel = message.optString("channel"),
            rootReady = message.optBoolean("root"),
            wifiList = parseWifiList(message.optJSONArray("wifiList")),
            ip = optText("ip"),
            foreground = optText("fg"),
        )
    }

    private fun parseWifiList(array: org.json.JSONArray?): List<WifiNet> {
        if (array == null) return emptyList()
        val list = ArrayList<WifiNet>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val ssid = item.optString("ssid")
            if (ssid.isBlank()) continue
            list += WifiNet(ssid = ssid, saved = item.optBoolean("saved"), secured = item.optBoolean("secured", true))
        }
        return list
    }

    private suspend fun replyState(peerId: String, note: String = "", preRead: SysState? = null) {
        if (!pairing.isAllowed(peerId, PeerPermission.SystemControl)) {
            DLog.i(context, "sys control denied peer=$peerId")
            pairing.sendToPeer(peerId, JSONObject().put("type", "SYS_STATE").put("denied", true))
            return
        }
        val state = preRead ?: readState()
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
                .put("wifien", state.wifiEnabled ?: JSONObject.NULL)
                .put("dataActive", state.dataActive ?: JSONObject.NULL)
                .put("dataDebug", state.dataDebug)
                .put("roam", state.roaming ?: JSONObject.NULL)
                .put("rr", state.refreshRate ?: JSONObject.NULL)
                .put("fgpkg", state.fgPkg ?: JSONObject.NULL)
                .put("sizeW", state.screenW)
                .put("sizeH", state.screenH)
                .put("dpi", state.dpi ?: JSONObject.NULL)
                .put("sig", state.signal ?: JSONObject.NULL)
                .put("op", state.operatorName ?: JSONObject.NULL)
                .put("a11y", state.a11y ?: JSONObject.NULL)
                .put("channel", privilege.state.value.active?.label ?: "未提权")
                .put("root", privilege.state.value.rootAvailable)
                .put("wifiList", org.json.JSONArray().also { array ->
                    state.wifiList.forEach { net ->
                        array.put(
                            JSONObject()
                                .put("ssid", net.ssid)
                                .put("saved", net.saved)
                                .put("secured", net.secured),
                        )
                    }
                })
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

        fun pkgArg(msg: JSONObject): String? = msg.optString("arg")
            .filter { it.isLetterOrDigit() || it == '.' || it == '_' }
            .takeIf { it.isNotBlank() }

        /**
         * 在被控机前台启动一个应用。
         *
         * 不用 monkey：它拉完 Activity 还会随机注入 1 个事件，可能点到别的按钮、
         * 滑走页面甚至直接退出，看起来就像"打开后画面不对"；对没有
         * CATEGORY_LAUNCHER 的应用还会直接找不到入口。
         * 这里先用系统 Launcher 同一套解析拿到真正的入口组件，再 am start 精确拉起；
         * 屏幕熄灭时镜像是全黑的，所以先唤醒并划掉锁屏。
         */
        fun launch(pkg: String): String =
            "input keyevent 224 >/dev/null 2>&1; " +
                "wm dismiss-keyguard >/dev/null 2>&1; " +
                "C=\$(cmd package resolve-activity --brief --user 0 $pkg 2>/dev/null | tail -n 1); " +
                "ok=0; " +
                "case \"\$C\" in */*) am start -n \"\$C\" -f 0x10000000 >/dev/null 2>&1 && ok=1;; esac; " +
                "if [ \"\$ok\" = 0 ]; then " +
                "monkey -p $pkg -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; fi"

        // 点通知不是 shell 能干的活：要在本机把那条通知自己的 PendingIntent 发出去，
        // 系统才会带着原始参数打开对应会话页。缓存里没有（进程重启/通知已撤销）就退回开首页。
        if (key == "notification_click") {
            val clickKey = message.optString("arg")
            val fallbackPkg = message.optString("pkg")
                .filter { it.isLetterOrDigit() || it == '.' || it == '_' }
            val clicked = com.handemu.connect.messages.NotificationClickBridge.click(clickKey)
            var done = clicked
            var note = if (clicked) "已在对方设备点开该通知" else "通知入口已失效"

            // send() 只是把 PendingIntent 递出去，不代表界面真的动了：Android 12 起
            // 后台启动 Activity 会被拦，典型表现是「回执成功、手机画面没变」。
            // 所以隔一秒看一眼前台到底是谁，没切过去就补一次精确启动。
            if (clicked && fallbackPkg.isNotBlank()) {
                delay(1200)
                val top = runCatching {
                    privilege.exec(
                        "dumpsys activity activities 2>/dev/null | grep -m1 -E 'topResumedActivity|mResumedActivity'",
                        6_000,
                    )
                }.getOrNull()?.output.orEmpty()
                if (top.isNotBlank() && !top.contains("$fallbackPkg/")) {
                    done = false
                    note = "通知点击被系统拦下"
                }
            }

            if (!done && fallbackPkg.isNotBlank() && privilege.state.value.anyReady) {
                privilege.exec(launch(fallbackPkg), 12_000)
                done = true
                note = if (clicked) "已改为直接拉起应用" else "通知入口已失效，已改为打开应用首页"
            } else if (!done) {
                // 没有提权兜底时唯一的路是让本机能从后台拉起 Activity：
                // 系统给持有「显示在其他应用上层」的应用开了这个口子。
                val overlay = runCatching {
                    android.provider.Settings.canDrawOverlays(context)
                }.getOrDefault(false)
                if (!overlay) {
                    note = "点通知被系统拦下：请在本机授予「显示在其他应用上层」"
                }
            }
            DLog.i(context, "notification_click key=${clickKey.take(40)} ok=$clicked done=$done")
            pairing.sendToPeer(
                peerId,
                JSONObject().put("type", "SYS_STATE")
                    .put("echo", key)
                    .put("echoOn", 1)
                    .put("note", note),
            )
            replyState(peerId, note, readState())
            return
        }

        var note = ""
        // 手势要按对方当前分辨率换算，这条前缀在每次命令执行时现场取一次尺寸。
        val sizePrefix =
            "S=\$(wm size 2>/dev/null | tail -1 | sed 's/.*: //'); W=\${S%x*}; H=\${S#*x}; "
        val command = when (key) {
            "dnd" -> "settings put global zen_mode $value"
            "rotate" -> "settings put system accelerometer_rotation $value"
            "brightness" -> "settings put system screen_brightness ${value.coerceIn(0, 255)}"
            "brightness_auto" -> "settings put system screen_brightness_mode $value"
            "timeout" -> "settings put system screen_off_timeout ${value.coerceAtLeast(5_000)}"
            // 网络：先 svc，老 ROM 不支持再退回 cmd / settings，避免一改就整片失效。
            "wifi" -> "svc wifi ${if (on) "enable" else "disable"} || " +
                "cmd wifi set-wifi-enabled ${if (on) "enabled" else "disabled"}"
            // 双卡机型 svc data 只切默认卡，补一层 cmd phone 兜底，然后再按实际状态回报。
            "data" -> "svc data ${if (on) "enable" else "disable"} || " +
                "cmd phone data ${if (on) "enable" else "disable"}"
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
            "roam" -> "settings put global data_roaming $value"
            "rr" -> "settings put system min_refresh_rate $value; settings put system peak_refresh_rate $value"
            "cap15" -> "mkdir -p /sdcard/Pictures/Demu; " +
                "shot=/sdcard/Pictures/Demu/\$(date +%Y%m%d_%H%M%S).mp4; " +
                "(screenrecord --time-limit 15 \"\$shot\" >/dev/null 2>&1 &) ; " +
                "(sleep 16; am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d \"file://\$shot\" >/dev/null 2>&1 &)"
            "killfg" -> "pkg=\$(dumpsys window 2>/dev/null | grep -m1 -o 'u0 [a-zA-Z0-9_.]*/' | sed 's/^u0 //; s#/\$##'); " +
                "[ -n \"\$pkg\" ] && am force-stop \"\$pkg\""
            // 小米/多数 OEM 的 bootloader 只读 misc 里的 BCB，不认 cmdline 的 reason：
            // 先写 boot-recovery 标记再重启，才真能进 Recovery；找不到 misc 才退回 svc。
            "reboot_recovery" -> "M=\$(readlink -f /dev/block/by-name/misc 2>/dev/null); " +
                "[ -z \"\$M\" ] && M=\$(readlink -f /dev/block/bootdevice/by-name/misc 2>/dev/null); " +
                "if [ -n \"\$M\" ]; then printf 'boot-recovery' | dd of=\"\$M\" bs=1 count=13 conv=notrunc 2>/dev/null; sync; sleep 1; fi; " +
                "svc power reboot recovery || reboot"
            "reboot_fastboot" -> "svc power reboot bootloader || reboot bootloader"
            "text" -> message.optString("arg")
                .replace("\"", " ").replace("`", " ").replace("\$", " ").replace("\n", " ")
                .trim().takeIf { it.isNotBlank() }?.let { "input text \"$it\"" }
            // 手势按比例换算，本机不需要知道对方分辨率。
            "tap_c" -> sizePrefix + "input tap \$((W/2)) \$((H/2))"
            "long_c" -> sizePrefix + "input swipe \$((W/2)) \$((H/2)) \$((W/2)) \$((H/2)) 900"
            "swipe_up" -> sizePrefix + "input swipe \$((W/2)) \$((H*8/10)) \$((W/2)) \$((H*2/10)) 280"
            "swipe_down" -> sizePrefix + "input swipe \$((W/2)) \$((H*2/10)) \$((W/2)) \$((H*8/10)) 280"
            "swipe_left" -> sizePrefix + "input swipe \$((W*8/10)) \$((H/2)) \$((W*2/10)) \$((H/2)) 280"
            "swipe_right" -> sizePrefix + "input swipe \$((W*2/10)) \$((H/2)) \$((W*8/10)) \$((H/2)) 280"
            "media" -> when (message.optString("arg")) {
                "play" -> "cmd media_session dispatch play"
                "pause" -> "cmd media_session dispatch pause"
                "next" -> "cmd media_session dispatch next"
                "prev" -> "cmd media_session dispatch previous"
                else -> null
            }
            "dpi" -> "wm density ${value.coerceIn(200, 640)}"
            "display_reset" -> "wm size reset; wm density reset"
            "diag_ping" -> "ping -c 3 -W 1 223.5.5.5 2>&1 | tail -3"
            "a11y" -> "settings put secure accessibility_enabled $value"
            "later_lock" -> message.optString("arg").toIntOrNull()?.takeIf { it in 1..600 }
                ?.let { "(sleep ${it * 60}; input keyevent 223 &)" }
            "later_mute" -> message.optString("arg").toIntOrNull()?.takeIf { it in 1..600 }
                ?.let { "(sleep ${it * 60}; input keyevent 164 &)" }
            "app_start" -> pkgArg(message)?.let { launch(it) }
            "app_stop" -> pkgArg(message)?.let { "am force-stop $it" }
            "app_uninstall" -> pkgArg(message)?.let { "pm uninstall --user 0 $it" }
            "app_trim" -> "pm trim-caches 999G"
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
            // 通知点开要用：把对应 App 精确拉到前台，镜像再跟上去。复用上面的 launch()，
            // 它先 resolve-activity 再 am start，不会像 monkey 那样顺手注入一下点击。
            "open_app" -> launch(pkgArg(message) ?: "")
            "wifi_connect" -> {
                val json = runCatching { JSONObject(message.optString("arg")) }.getOrNull()
                val ssid = json?.optString("ssid").orEmpty().replace("\"", "")
                val sec = json?.optString("sec").orEmpty().ifBlank { "open" }
                val pass = json?.optString("pass").orEmpty().replace("\"", "")
                when {
                    ssid.isBlank() -> null
                    sec == "open" -> "cmd wifi connect-network \"$ssid\" open"
                    pass.isBlank() -> null
                    else -> "cmd wifi connect-network \"$ssid\" $sec \"$pass\""
                }.also { if (it != null) note = "正在连接「$ssid」…" }
            }
            "wifi_forget" -> "cmd wifi forget-network \"${message.optString("arg").replace("\"", "")}\""
            // 危险动作：只能由已被授权的一方触发，控制端有二次确认。
            "reboot" -> "svc power reboot || reboot"
            "shutdown" -> "svc power shutdown || reboot -p"
            else -> null
        }
        if (command == null) return

        val netKey = key in setOf("wifi", "data", "wifi_connect", "airplane", "bt")
        when (key) {
            "screenshot" -> note = "已在对方相册保存截图"
            "cap15" -> note = "正在录 15 秒，结束后存进对方相册"
            "killfg" -> note = "已强停对方前台应用"
            "reboot_recovery" -> note = "正在写入 Recovery 标记并重启"
            "reboot_fastboot" -> note = "已重启到 Fastboot"
            "text" -> note = "已输入到对方焦点输入框"
            "app_trim" -> note = "已清理各应用缓存"
            "kill_bg" -> note = "已清理对方后台进程"
            "reboot" -> note = "已发送重启指令"
            "shutdown" -> note = "已发送关机指令"
        }

        val result = privilege.exec(command, 12_000, preferRoot = true)
        DLog.i(context, "sys set $key=$value ok=${result.ok} out=${result.output.take(80)}")
        if (!result.ok && key == "screenshot") note = "截图失败：${result.output.take(60)}"
        if (key == "reboot_recovery") {
            note = if (result.ok) {
                "已写入 boot-recovery 并重启；若还是回到系统，说明这台机器的 bootloader 不读 misc 标记"
            } else "写标记失败：${result.output.take(40)}"
        }
        when (key) {
            "diag_ping" -> note = "延迟：" + (
                result.output.lines().lastOrNull { it.contains("time=") || it.contains("rtt") }?.trim()
                    ?: result.output.take(40).trim()
                )
            "app_uninstall" -> note = if (result.ok) "已卸载" else "卸载失败（系统应用或已卸载）"
        }

        // 命令已经落地，先秒回一个「按请求值生效」，控制端开关立刻对齐。
        if (!result.ok || key != "screenshot") {
            pairing.sendToPeer(
                peerId,
                JSONObject().put("type", "SYS_STATE")
                    .put("echo", key)
                    .put("echoOn", on)
                    .put("note", note.ifBlank { "已生效" }),
            )
        }

        // 网络类开关系统落地有延迟，先等一小会儿再读，但绝不为了「读准」拖住整条回包。
        if (netKey) delay(if (key == "wifi_connect") 1_200 else 500)

        val fresh = readState()
        if (key == "data") {
            // 双卡机型 svc data 只切默认卡，切完必须核对，没变就说清楚而不是假装成功。
            val now = fresh?.mobileData
            if (now != null && now != on) {
                note = "开关没有变化：这张卡可能被运营商或系统策略锁定了数据开关"
            }
        }
        replyState(peerId, note, fresh)

        // 系统真正生效通常比命令返回晚 1~3 秒，补一次校正，界面自己纠回来。
        if (netKey) {
            delay(2_500)
            replyState(peerId, note)
        }
    }
}
