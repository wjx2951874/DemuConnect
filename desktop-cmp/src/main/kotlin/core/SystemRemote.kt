package core

import org.json.JSONObject

/**
 * 桌面端的系统控制总线。
 *
 * 手机端本来就有这套（`SystemControlManager`），消息类型是 SYS_REQ / SYS_SET / SYS_SCAN / SYS_APPS，
 * 桌面端以前根本没发过。这里不发明新协议，只是照着同样的 key 发过去——
 * 所以音量、亮度、截图、锁屏、Wi-Fi、应用管理全都复用同一条控制流，一条新流都不开。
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
    const val VOLUME = "volume"
    const val VOLUME_UP = "vol_up"
    const val VOLUME_DOWN = "vol_down"
    const val VOLUME_MUTE = "vol_mute"
    const val LOCK = "lock"
    const val SCREENSHOT = "screenshot"
    const val DENSITY = "density"
    const val SCREEN_OFF = "screen_off"
    const val SCREEN_ON = "screen_on"
    const val MEDIA_PLAY = "media_play"
    const val MEDIA_NEXT = "media_next"
    const val MEDIA_PREV = "media_prev"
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