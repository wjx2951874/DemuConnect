package com.handemu.connect.messages

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** 一个出现过的通知来源应用。只有真发过通知的才会进这张表，避免列出整机几百个应用。 */
data class NotifyApp(
    val packageName: String,
    val label: String,
    val lastAt: Long,
    val enabled: Boolean = true,
)

/**
 * 通知流转的应用级开关。
 *
 * 对照 KDE Connect 的「勾全部再取消」和 Windows 连接手机的「只列出已发过通知的应用」：
 * 系统级过滤（常驻、媒体、服务）挡掉噪音后，剩下的按应用给用户自己决定。
 * 新出现的应用默认放行，因为系统过滤已经在前面把关了。
 */
class NotificationAppRegistry(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("demu_notify_apps", Context.MODE_PRIVATE)
    private val _apps = MutableStateFlow(load())
    val apps: StateFlow<List<NotifyApp>> = _apps.asStateFlow()

    fun isEnabled(packageName: String): Boolean =
        _apps.value.firstOrNull { it.packageName == packageName }?.enabled ?: true

    /** 采集到通知时登记一次。标签和时间都没变就不写盘，避免每条通知都 fsync。 */
    fun record(packageName: String, label: String) {
        if (packageName.isBlank()) return
        val now = System.currentTimeMillis()
        val current = _apps.value
        val existing = current.firstOrNull { it.packageName == packageName }
        if (existing != null && existing.label == label && now - existing.lastAt < 60_000) return
        val updated = if (existing == null) {
            current + NotifyApp(packageName, label, now, true)
        } else {
            current.map {
                if (it.packageName == packageName) it.copy(label = label, lastAt = now) else it
            }
        }
        publish(updated)
    }

    fun setEnabled(packageName: String, enabled: Boolean) {
        publish(_apps.value.map { if (it.packageName == packageName) it.copy(enabled = enabled) else it })
    }

    /** 「全部」总开关：一次性把当前列表全开或全关。 */
    fun setAll(enabled: Boolean) {
        publish(_apps.value.map { it.copy(enabled = enabled) })
    }

    private fun publish(list: List<NotifyApp>) {
        val trimmed = list.sortedByDescending { it.lastAt }.take(200)
        _apps.value = trimmed
        save(trimmed)
    }

    private fun load(): List<NotifyApp> {
        val raw = prefs.getString("apps", null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val json = array.optJSONObject(index) ?: return@mapNotNull null
                val pkg = json.optString("packageName")
                if (pkg.isBlank()) return@mapNotNull null
                NotifyApp(
                    packageName = pkg,
                    label = json.optString("label").ifBlank { pkg },
                    lastAt = json.optLong("lastAt"),
                    enabled = json.optBoolean("enabled", true),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun save(list: List<NotifyApp>) {
        val array = JSONArray()
        list.forEach { app ->
            array.put(
                JSONObject()
                    .put("packageName", app.packageName)
                    .put("label", app.label)
                    .put("lastAt", app.lastAt)
                    .put("enabled", app.enabled),
            )
        }
        prefs.edit().putString("apps", array.toString()).apply()
    }
}
