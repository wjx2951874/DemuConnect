package com.handemu.connect.messages

import android.app.PendingIntent

/**
 * 暂存每条通知的「点击动作」。
 *
 * 通知被点开时系统执行的是它自己的 PendingIntent，里面带着目标 Activity、会话 id 之类的参数，
 * 这些参数没法跨设备重建，也没有对外接口能读出来。所以只能把 PendingIntent 本身扣在内存里，
 * 收端说「点第 X 条」时由被控设备自己 send —— 这才是真的等于在那台手机上点了那条通知。
 *
 * KDE Connect 的做法完全一样（notification_click → PendingIntent.send）。
 * 进程被杀后这张表会空，这时收端退回「打开应用首页」。
 */
object NotificationClickBridge {
    private const val LIMIT = 200
    private val cache = object : LinkedHashMap<String, PendingIntent>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PendingIntent>?): Boolean =
            size > LIMIT
    }

    fun remember(notificationKey: String, pending: PendingIntent?) {
        if (notificationKey.isBlank() || pending == null) return
        synchronized(cache) { cache[notificationKey] = pending }
    }

    fun forget(notificationKey: String) {
        if (notificationKey.isBlank()) return
        synchronized(cache) { cache.remove(notificationKey) }
    }

    /**
     * 现场查询入口：由通知监听服务注册，直接从它为「当前还挂在通知栏的通知」里取。
     *
     * 只靠上面那张内存表不够——应用在后台被回收、通知监听服务重连后，表就空了，
     * 这时候对方点「打开对方 App」会一路退化成开首页。监听服务本身持有这些通知，
     * 按 key 现查基本都在。
     */
    @Volatile
    private var live: ((String) -> PendingIntent?)? = null

    fun setLiveLookup(lookup: ((String) -> PendingIntent?)?) {
        live = lookup
    }

    /** 执行一次点击。返回 false 表示这条通知的入口已经没了（进程重启或通知已撤销）。 */
    fun click(notificationKey: String): Boolean {
        if (notificationKey.isBlank()) return false
        val pending = synchronized(cache) { cache[notificationKey] }
            ?: live?.invoke(notificationKey)
            ?: return false
        return runCatching { pending.send(); true }.getOrDefault(false)
    }
}
