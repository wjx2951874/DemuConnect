package core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 通知中心里的一条。手机来的和电脑自己产生的混在一起排时间。 */
data class DeskNotice(
    val id: String,
    val app: String,
    val title: String,
    val body: String,
    val packageName: String = "",
    /** 应用图标 base64 PNG，空则渲染首字母占位。 */
    val appIcon: String = "",
    val notificationKey: String = "",
    val deviceId: String = "",
    val deviceName: String = "",
    val at: Long = System.currentTimeMillis(),
    val fromPhone: Boolean = true,
)

/**
 * 桌面通知中心：收手机通知、把电脑事件推给手机、记住用户开关。
 *
 * 三个开关都影响行为，不是装饰：
 * - [phoneToPc] 关掉后手机通知只留在手机上，桌面不再收；
 * - [pcToPhone] 关掉后电脑这边的事件不再往手机推；
 * - [autoMirror] 关掉后点通知只把窗口调出来，不自动拉镜像。
 */
class NoticeCenter(
    private val store: Store,
    private val onChange: () -> Unit,
) {
    @Volatile
    var items: List<DeskNotice> = emptyList()
        private set

    @Volatile
    var phoneToPc: Boolean = true
        private set

    @Volatile
    var pcToPhone: Boolean = true
        private set

    @Volatile
    var autoMirror: Boolean = true
        private set

    /** 托盘气泡 / 系统通知弹出来的钩子，由 UI 层挂上。 */
    @Volatile
    var onBalloon: ((DeskNotice) -> Unit)? = null

    /** 电脑事件要发给手机时用的回调，由 UI 层接到 MessageCenter。 */
    @Volatile
    var onPushToPhone: ((DeskNotice) -> Unit)? = null

    /** 点开一条通知时的动作，由 UI 层接管（开窗口、开应用、拉镜像）。 */
    @Volatile
    var onOpen: ((DeskNotice) -> Unit)? = null

    private val file = File(store.home, "notices.json")
    private val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 每台设备最后一次通过账号通道"说话"的时间。
     * 通知能进来说明手机活着、账号通道通着，只是 P2P 没握上手 —— 这两件事必须分开判断，
     * 否则设备会一律显示离线，连点通知都被挡。
     */
    private val lastSeen = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 这台设备最近一次账号活动时间，0 表示没见过。 */
    fun lastSeenAt(deviceId: String): Long = lastSeen[deviceId] ?: 0L

    val unread: Int get() = items.count { it.at > lastReadAt }

    @Volatile
    private var lastReadAt: Long = 0

    init {
        load()
    }

    // ---------------- 开关 ----------------

    fun setPhoneToPc(value: Boolean) {
        phoneToPc = value
        persist()
        onChange()
    }

    fun setPcToPhone(value: Boolean) {
        pcToPhone = value
        persist()
        onChange()
    }

    fun setAutoMirror(value: Boolean) {
        autoMirror = value
        persist()
        onChange()
    }

    // ---------------- 收手机通知 ----------------

    /**
     * 手机端一条通知到了。短信也一起进来：在桌面看来两者都是「谁在什么事上找过我」。
     * 返回是否真的收下了，便于调用方决定要不要弹气泡。
     */
    fun ingestPhone(message: FlowMessage): Boolean {
        if (!phoneToPc) return false
        if (message.kind != FlowKind.APP_NOTIFICATION && message.kind != FlowKind.SMS) return false
        if (!seen.add(message.id)) return false
        lastSeen[message.sourceDeviceId] = maxOf(lastSeen[message.sourceDeviceId] ?: 0L, message.occurredAt)
        val notice = DeskNotice(
            id = message.id,
            app = message.appName.ifBlank { message.appPackage }
                .ifBlank { if (message.kind == FlowKind.SMS) "短信" else "应用" },
            title = message.title.ifBlank { message.sourceName.ifBlank { "通知" } },
            body = message.body,
            packageName = message.appPackage,
            appIcon = message.appIcon,
            notificationKey = message.notificationKey,
            deviceId = message.sourceDeviceId,
            deviceName = message.sourceName,
            at = message.occurredAt,
            fromPhone = true,
        )
        push(notice)
        return true
    }

    /** 电脑这边自己的事件：传输完成、设备上线、登录失效这些。 */
    fun notifyDesktop(app: String, title: String, body: String) {
        val notice = DeskNotice(
            id = java.util.UUID.randomUUID().toString(),
            app = app,
            title = title,
            body = body,
            fromPhone = false,
        )
        push(notice)
    }

    private fun push(notice: DeskNotice) {
        // 同一条通知被更新（比如「正在下载 30%」改成「已保存」）时替换而不是堆两条。
        items = (items.filterNot { it.id == notice.id } + notice)
            .sortedByDescending { it.at }
            .take(200)
        persist()
        onChange()
        onBalloon?.invoke(notice)
        if (pcToPhone && !notice.fromPhone) onPushToPhone?.invoke(notice)
    }

    // ---------------- 读 ----------------

    fun markAllRead() {
        lastReadAt = System.currentTimeMillis()
        persist()
        onChange()
    }

    fun open(notice: DeskNotice) {
        lastReadAt = maxOf(lastReadAt, System.currentTimeMillis())
        persist()
        onOpen?.invoke(notice)
        onChange()
    }

    fun clear() {
        items = emptyList()
        seen.clear()
        lastReadAt = System.currentTimeMillis()
        persist()
        onChange()
    }

    fun filtered(packageName: String): List<DeskNotice> =
        if (packageName.isBlank()) items else items.filter { it.packageName == packageName }

    // ---------------- 持久化 ----------------

    private fun load() {
        val json = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return
        phoneToPc = json.optBoolean("phoneToPc", true)
        pcToPhone = json.optBoolean("pcToPhone", true)
        autoMirror = json.optBoolean("autoMirror", true)
        lastReadAt = json.optLong("lastReadAt", 0)
        val array = json.optJSONArray("items") ?: JSONArray()
        items = buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                seen.add(id)
                add(
                    DeskNotice(
                        id = id,
                        app = item.optString("app"),
                        title = item.optString("title"),
                        body = item.optString("body"),
                        packageName = item.optString("packageName"),
                        notificationKey = item.optString("notificationKey"),
                        deviceId = item.optString("deviceId"),
                        deviceName = item.optString("deviceName"),
                        at = item.optLong("at"),
                        fromPhone = item.optBoolean("fromPhone", true),
                    ),
                )
            }
        }
    }

    private fun persist() {
        runCatching {
            file.parentFile?.mkdirs()
            val array = JSONArray()
            items.take(200).forEach { item ->
                array.put(
                    JSONObject()
                        .put("id", item.id)
                        .put("app", item.app)
                        .put("title", item.title)
                        .put("body", item.body)
                        .put("packageName", item.packageName)
                        .put("notificationKey", item.notificationKey)
                        .put("deviceId", item.deviceId)
                        .put("deviceName", item.deviceName)
                        .put("at", item.at)
                        .put("fromPhone", item.fromPhone),
                )
            }
            file.writeText(
                JSONObject()
                    .put("phoneToPc", phoneToPc)
                    .put("pcToPhone", pcToPhone)
                    .put("autoMirror", autoMirror)
                    .put("lastReadAt", lastReadAt)
                    .put("items", array)
                    .toString(),
            )
        }
    }
}