package core

import org.json.JSONObject

/**
 * 桌面端的系统控制总线。
 *
 * 键名不是自己定的，是照着安卓 `SystemControlManager` 的 when 分支一条条核过来的——
 * 之前这里写过 `vol_mute`、`media_play`、`screen_off` 这类"看起来对"的名字，
 * 手机上根本没有对应分支，发了也没反应，等于死代码。以手机端为准。
 */
object SysKeys {
    const val DND = "dnd"
    const val ROTATE = "rotate"
    const val BRIGHTNESS = "brightness"
    const val BRIGHTNESS_AUTO = "brightness_auto"
    const val TIMEOUT = "timeout"
    const val WIFI = "wifi"
    const val DATA = "data"
    const val BLUETOOTH = "bt"
    const val AIRPLANE = "airplane"
    const val LOCATION = "location"
    const val REFRESH_RATE = "rr"

    /** 音量：设置绝对值用 vol_set，相对调整用 vol_up / vol_down，静音键叫 mute。 */
    const val VOLUME = "vol_set"
    const val VOLUME_UP = "vol_up"
    const val VOLUME_DOWN = "vol_down"
    const val VOLUME_MUTE = "mute"

    const val LOCK = "lock"
    const val WAKE = "wake"
    const val SCREENSHOT = "screenshot"
    const val DENSITY = "dpi"
    const val RESET_DISPLAY = "display_reset"

    /** 媒体键不是独立 key：key 固定是 media，动作放 arg（play/pause/next/prev）。 */
    const val MEDIA = "media"

    const val NAV_BACK = "nav_back"
    const val NAV_HOME = "nav_home"
    const val NAV_RECENTS = "nav_recents"
}

/** 手机扫到的一个 Wi-Fi。 */
data class WifiNet(val ssid: String, val saved: Boolean, val secured: Boolean)

/** 手机回报的一份状态快照。字段缺失就是这台机不支持/读不到。 */
data class SysState(
    val brightness: Int? = null,
    val brightnessAuto: Boolean? = null,
    val volume: Int? = null,
    val volumeMax: Int? = null,
    val autoRotate: Boolean? = null,
    val dnd: Boolean? = null,
    val wifi: Boolean? = null,
    val bluetooth: Boolean? = null,
    val airplane: Boolean? = null,
    val ssid: String? = null,
    val ip: String? = null,
    val refreshRate: Int? = null,
    val screenW: Int? = null,
    val screenH: Int? = null,
    val foreground: String? = null,
    val denied: Boolean = false,
    val error: String? = null,
) {
    companion object {
        fun from(json: JSONObject): SysState = SysState(
            brightness = json.optIntOrNull("brightness"),
            brightnessAuto = json.optBoolOrNull("brmode"),
            volume = json.optIntOrNull("volume"),
            volumeMax = json.optIntOrNull("volumeMax"),
            autoRotate = json.optBoolOrNull("rotate"),
            dnd = json.optBoolOrNull("dnd"),
            wifi = json.optBoolOrNull("wifi"),
            bluetooth = json.optBoolOrNull("bt"),
            airplane = json.optBoolOrNull("airplane"),
            ssid = json.optString("ssid").takeIf { it.isNotBlank() && it != "null" },
            ip = json.optString("ip").takeIf { it.isNotBlank() && it != "null" },
            refreshRate = json.optIntOrNull("rr"),
            screenW = json.optIntOrNull("sizeW"),
            screenH = json.optIntOrNull("sizeH"),
            foreground = json.optString("fg").takeIf { it.isNotBlank() && it != "null" },
            denied = json.optBoolean("denied", false),
            error = json.optString("error").takeIf { it.isNotBlank() },
        )
    }
}

private fun JSONObject.optIntOrNull(key: String): Int? =
    if (!has(key) || isNull(key)) null else optInt(key)

private fun JSONObject.optBoolOrNull(key: String): Boolean? =
    if (!has(key) || isNull(key)) null else optBoolean(key)