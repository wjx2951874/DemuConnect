package com.handemu.connect.privilege

import android.content.Context

/**
 * 首次使用时的「权限待办清单」。
 *
 * 设计原则：能替用户改的绝不让他自己点。
 * 有 Shizuku 或 Root 时，这里的每一条都是一条 shell 命令，批量跑完直接生效；
 * 没有提权通道时，[privilegeCommand] 为空，界面只提供跳转到对应系统页面的入口。
 */
object PermissionWizard {

    data class Item(
        val id: String,
        val title: String,
        val desc: String,
        /** 有 shell 身份时执行的命令；为空表示只能手动开。 */
        val command: String,
        /** 用于回读校验，包含该串即视为已开启。 */
        val probe: String,
        val probeCommand: String,
    )

    fun items(context: Context): List<Item> {
        val pkg = context.packageName
        return listOf(
            Item(
                id = "notification_listener",
                title = "通知使用权",
                desc = "读取通知内容并同步到另一台设备，需要这一项",
                command = "cmd notification allow_listener $pkg/.SmsNotificationListener",
                probe = "SmsNotificationListener",
                probeCommand = "settings get secure enabled_notification_listeners",
            ),
            Item(
                id = "post_notification",
                title = "通知权限",
                desc = "让本应用能弹出连接状态、传输进度等提示",
                command = "pm grant $pkg android.permission.POST_NOTIFICATIONS",
                probe = "POST_NOTIFICATIONS",
                probeCommand = "dumpsys package $pkg",
            ),
            Item(
                id = "overlay",
                title = "显示在其他应用上层",
                desc = "悬浮控制条、投屏时的状态提示会用到",
                command = "appops set $pkg SYSTEM_ALERT_WINDOW allow",
                probe = "SYSTEM_ALERT_WINDOW: allow",
                probeCommand = "appops get $pkg SYSTEM_ALERT_WINDOW",
            ),
            Item(
                id = "battery",
                title = "忽略电池优化",
                desc = "避免后台被系统杀掉导致设备掉线",
                command = "dumpsys deviceidle whitelist +$pkg",
                probe = pkg,
                probeCommand = "dumpsys deviceidle whitelist",
            ),
        )
    }

    /** 跑一条命令，返回是否成功（命令退出码为 0 即认为被系统接受）。 */
    suspend fun apply(privilege: PrivilegeManager, item: Item): ExecResult =
        privilege.exec(item.command, preferRoot = true)
}