package com.handemu.connect.privilege

import android.content.Context

/**
 * 「权限待办清单」。
 *
 * 设计原则：
 * 1. 能替用户改的绝不让他自己点 —— 有 Shizuku / Root 时每条都是一条 shell 命令；
 * 2. 能开也要能关 —— [Item.disableCommand] 非空就支持一键关闭；
 * 3. 命令退出码为 0 不代表真的生效（有些 ROM 会静默拒绝），所以执行完一律重新回读校验；
 * 4. 回读不到、或本来就没有命令的（省电策略、自启动这类系统不让第三方改），
 *    就把手动路径写进 [Item.manualHint]，让人自己去设置里点。
 */
object PermissionWizard {

    data class Item(
        val id: String,
        val title: String,
        /** 这项权限到底管什么（界面小字第一行）。 */
        val desc: String,
        /** 自动改不动时，用户自己该去哪儿点（界面小字第二行）。 */
        val manualHint: String,
        /** 有 shell 身份时执行的开启命令；为空表示只能手动。 */
        val command: String,
        /** 关闭命令；为空表示系统不允许第三方关，只能手动。 */
        val disableCommand: String,
        /** 用于回读校验，输出包含该串即视为已开启。 */
        val probe: String,
        /** 回读输出里出现这串就是被关掉了（优先于 [probe] 判断）。 */
        val denyProbe: String = "",
        val probeCommand: String,
    ) {
        val canDisable: Boolean get() = disableCommand.isNotBlank()
    }

    fun items(context: Context): List<Item> {
        val pkg = context.packageName
        return listOf(
            Item(
                id = "notification_listener",
                title = "通知使用权",
                desc = "读取通知内容后转发到另一台设备，短信、来电、App 通知都靠它",
                manualHint = "手动：设置 → 通知与控制中心 → 通知使用权 → 打开「Demu 互联」",
                command = "cmd notification allow_listener $pkg/.SmsNotificationListener",
                disableCommand = "cmd notification disallow_listener $pkg/.SmsNotificationListener",
                probe = "SmsNotificationListener",
                probeCommand = "settings get secure enabled_notification_listeners",
            ),
            Item(
                id = "post_notification",
                title = "通知权限",
                desc = "让本应用能弹出连接状态、传输进度这类提示",
                manualHint = "手动：设置 → 应用管理 → Demu 互联 → 通知 → 允许通知",
                command = "pm grant $pkg android.permission.POST_NOTIFICATIONS",
                // 绝对不能 pm revoke 自己的运行时权限：系统会为生效而杀掉本进程，表现就是点了闪退。
                // 用 appops 屏蔽通知效果一样，但不动权限、不重启。
                disableCommand = "appops set $pkg POST_NOTIFICATION ignore",
                probe = "POST_NOTIFICATIONS: granted=true",
                denyProbe = "POST_NOTIFICATION: ignore",
                probeCommand = "dumpsys package $pkg | grep -m1 \"POST_NOTIFICATIONS: granted\"; appops get $pkg POST_NOTIFICATION",
            ),
            Item(
                id = "overlay",
                title = "显示在其他应用上层",
                desc = "悬浮控制条、投屏时的状态提示要能浮在别的应用上面",
                manualHint = "手动：设置 → 应用管理 → Demu 互联 → 显示在其他应用上层",
                command = "appops set $pkg SYSTEM_ALERT_WINDOW allow",
                disableCommand = "appops set $pkg SYSTEM_ALERT_WINDOW deny",
                probe = "SYSTEM_ALERT_WINDOW: allow",
                denyProbe = "SYSTEM_ALERT_WINDOW: deny",
                probeCommand = "appops get $pkg SYSTEM_ALERT_WINDOW",
            ),
            Item(
                id = "battery",
                title = "忽略电池优化",
                desc = "别让系统在后台把它杀掉，否则设备会莫名其妙掉线",
                manualHint = "手动：设置 → 应用管理 → Demu 互联 → 省电策略 → 无限制",
                command = "dumpsys deviceidle whitelist +$pkg",
                disableCommand = "dumpsys deviceidle whitelist -$pkg",
                probe = pkg,
                probeCommand = "dumpsys deviceidle whitelist",
            ),
        )
    }

    /** 跑一条命令，返回是否被系统接受（退出码 0）。是否真生效要另外回读。 */
    suspend fun apply(privilege: PrivilegeManager, item: Item): ExecResult =
        privilege.exec(item.command, preferRoot = true)

    suspend fun applyDisable(privilege: PrivilegeManager, item: Item): ExecResult =
        privilege.exec(item.disableCommand, preferRoot = true)

    /** 回读真实状态：命令成功但被 ROM 静默拒绝时，只有这里能发现。 */
    suspend fun readState(privilege: PrivilegeManager, item: Item): Boolean =
        runCatching {
            val r = privilege.exec(item.probeCommand, preferRoot = true)
            val out = r.output
            // 先看「已关闭」标记：appops 明确 deny/ignore 时就不算开着，
            // 哪怕运行时权限本身还是 granted（那是权限，不等于功能能用）。
            when {
                item.denyProbe.isNotBlank() && out.contains(item.denyProbe) -> false
                else -> out.contains(item.probe)
            }
        }.getOrDefault(false)
}
