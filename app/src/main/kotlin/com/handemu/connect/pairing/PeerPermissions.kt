package com.handemu.connect.pairing

import android.content.Context
import org.json.JSONArray

/**
 * 每台已配对设备可以拥有的权限位。
 *
 * 语义统一为「**对方可以对我做什么**」：A 设备上勾选「屏幕共享」，表示允许 B 查看 A 的屏幕。
 * 这样判断权限时只需要一个方向，不会出现「我允许他」和「他允许我」两套状态互相打架。
 */
enum class PeerPermission(
    val key: String,
    val title: String,
    val hint: String,
    val defaultGranted: Boolean,
    /** 前置权限：前置没开时这一项既不能生效，也不能单独打开。 */
    val dependsOn: PeerPermission? = null,
) {
    Clipboard("clipboard", "剪贴板同步", "该设备复制的内容会写入本机剪贴板", true),
    Messages("messages", "消息", "该设备可以读取本机的消息与验证码", true),
    Files("files", "文件接收", "该设备可以把文件传到本机", true),
    Mirror("mirror", "屏幕共享", "该设备可以查看本机屏幕画面", true),
    // 不让他看，却允许他控制是没有意义的：控制必须先能看。
    Control("control", "远程控制", "该设备可以在本机屏幕上点击、滑动、输入文字", false, dependsOn = Mirror),
    SystemControl("system", "控制面板", "该设备可以改本机网络与定位开关、显示与声音、导航键，甚至重启本机", false),
    ;

    companion object {
        fun of(key: String): PeerPermission? = values().firstOrNull { it.key == key }

        /** 新配对设备的初始权限：只有会被人碰到屏幕的「远程控制」默认关。 */
        fun defaults(): Set<PeerPermission> = values().filter { it.defaultGranted }.toSet()

        fun parse(array: JSONArray?): Set<PeerPermission> {
            if (array == null) return emptySet()
            val result = LinkedHashSet<PeerPermission>()
            for (index in 0 until array.length()) {
                of(array.optString(index))?.let { result += it }
            }
            return result
        }

        fun toArray(granted: Set<PeerPermission>): JSONArray {
            val array = JSONArray()
            granted.sortedBy { it.ordinal }.forEach { array.put(it.key) }
            return array
        }
    }
}

/** 权限落盘。按 peerId 单独一个键，删除设备时一起清掉。 */
class PeerPermissionStore(context: Context) {
    private val prefs = context.getSharedPreferences("demu_permissions", Context.MODE_PRIVATE)

    fun load(peerId: String): Set<PeerPermission> {
        val raw = prefs.getString(peerId, null) ?: return PeerPermission.defaults()
        return runCatching { PeerPermission.parse(JSONArray(raw)) }
            .getOrElse { PeerPermission.defaults() }
    }

    fun loadAll(): Map<String, Set<PeerPermission>> {
        val result = HashMap<String, Set<PeerPermission>>()
        runCatching {
            prefs.all.forEach { (peerId, value) ->
                if (value is String) {
                    result[peerId] = PeerPermission.parse(JSONArray(value))
                }
            }
        }
        return result
    }

    fun save(peerId: String, granted: Set<PeerPermission>) {
        prefs.edit().putString(peerId, PeerPermission.toArray(granted).toString()).apply()
    }

    fun clear(peerId: String) {
        prefs.edit().remove(peerId).apply()
    }
}
