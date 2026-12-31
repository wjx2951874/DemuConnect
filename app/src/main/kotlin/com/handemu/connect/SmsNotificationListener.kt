package com.handemu.connect

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * 通知采集：读取系统实际提供的通知内容，不绕过应用的隐藏正文设置。
 * 只做通知转发，不读短信、不申请短信权限；短信 App 的通知和其它通知同等对待。
 */
class SmsNotificationListener : NotificationListenerService() {
    /**
     * 当前还挂在通知栏上的通知 → 它自己的点击入口。
     * 对端说「点第 X 条」时如果内存缓存里没有（应用被回收过），就地按 key 现查。
     */
    private val active = java.util.concurrent.ConcurrentHashMap<String, android.app.PendingIntent>()

    override fun onCreate() {
        super.onCreate()
        com.handemu.connect.messages.NotificationClickBridge.setLiveLookup { key -> active[key] }
    }

    override fun onDestroy() {
        com.handemu.connect.messages.NotificationClickBridge.setLiveLookup(null)
        super.onDestroy()
    }

    /** 短信、信息类应用：只用于识别「这是消息而不是状态」，不读取短信数据库。 */
    private val KNOWN_SMS_PACKAGES = setOf(
        "com.android.mms", "com.miui.smsextra", "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
    )

    /**
     * 不值得流转的通知来源。
     * Shizuku 的「权限管理服务」、系统 UI、安装器这类通知只有一句状态提示，没有正文，
     * 流转过去只会在对方通知栏里占一行，属于噪音。
     */
    private val ignoredPackages = setOf(
        "moe.shizuku.privileged.api",
        "com.android.systemui",
        "com.android.packageinstaller",
        "com.miui.packageinstaller",
    )

    /**
     * 不流转的通知类别。
     * 媒体播放、传输控制、前台服务、下载进度、系统提示、导航这类都是「状态」，不是「消息」：
     * 复制过去既不能读也不能回，只会把对方通知栏刷满。
     */
    private val blockedCategories = setOf(
        // 媒体播放走 TRANSPORT，系统没有 CATEGORY_MEDIA 这个常量。
        Notification.CATEGORY_TRANSPORT,
        Notification.CATEGORY_SERVICE,
        Notification.CATEGORY_PROGRESS,
        Notification.CATEGORY_SYSTEM,
        Notification.CATEGORY_NAVIGATION,
        Notification.CATEGORY_RECOMMENDATION,
    )

    /**
     * 通知被划掉/自动消失：让对端也撤掉那条系统通知。
     * 自己的通知（packageName == 本应用）直接跳过，否则会和自己发的流转通知来回打架。
     */
    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val current = sbn ?: return
        if (current.packageName == packageName) return
        com.handemu.connect.messages.NotificationClickBridge.forget(current.key)
        active.remove(current.key)
        if (!com.handemu.connect.messages.FlowNotifier.forwardEnabled(applicationContext)) return
        val app = applicationContext as? DemuApp ?: return
        app.messageCenter.publishNotificationRemoved(current.key)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val current = sbn ?: return
        if (current.packageName == packageName) return
        if (current.packageName in ignoredPackages) return
        val notification = current.notification ?: return
        // 只流转「用户能划掉的一次性消息」。常驻通知（音乐播放器、剪贴板服务、
        // 「XX 正在运行」）和前台服务通知全部排除，它们是状态不是消息。
        if (!current.isClearable) return
        val flags = notification.flags
        if (flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (flags and Notification.FLAG_ONGOING_EVENT != 0) return
        if (flags and Notification.FLAG_NO_CLEAR != 0) return
        if (flags and Notification.FLAG_FOREGROUND_SERVICE != 0) return
        notification.category?.let { if (it in blockedCategories) return }
        val extras = notification.extras ?: return
        val title = sequenceOf(
            extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE),
            extras.getCharSequence(Notification.EXTRA_TITLE),
        ).firstOrNull { !it.isNullOrBlank() }?.toString().orEmpty()
        val baseText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString() }?.filter { it.isNotBlank() }.orEmpty()
        val messaging = runCatching {
            androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
        }.getOrNull()
        val conversation = messaging?.messages.orEmpty().takeLast(6).mapNotNull { message ->
            val text = message.text?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val sender = message.sender?.toString()?.takeIf { it.isNotBlank() }
            if (sender != null && sender != title) "$sender：$text" else text
        }
        val text = when {
            conversation.isNotEmpty() -> conversation.joinToString("\n")
            lines.isNotEmpty() -> lines.joinToString("\n")
            else -> baseText
        }
        if (text.isBlank() && title.isBlank()) return
        val app = applicationContext as? DemuApp ?: return
        // 短信不再单独走「短信通道」：本应用不读取短信、不申请短信权限，
        // 短信 App 的通知和其它通知一样走下面的通知流转。
        val appName = runCatching {
            packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(current.packageName, 0),
            ).toString()
        }.getOrDefault(current.packageName)
        // 只有标题没有正文的通知，多半是「正在运行」「已连接」这类状态提示，不流转。
        // 但短信类通知在部分系统上正文不对通知监听开放，正文为空却有标题，
        // 这类必须放过：否则验证码短信永远到不了对方，看起来像被系统拦了。
        val looksLikeMessaging = current.packageName in KNOWN_SMS_PACKAGES ||
            title.contains("短信") || title.contains("信息") || title.contains("Messages")
        val body = when {
            text.isNotBlank() -> text
            looksLikeMessaging && title.isNotBlank() -> "（正文未向通知监听开放，请在手机查看）"
            else -> return
        }
        // 通知流转总开关：关掉后本机通知不再上报给同账户设备，短信通道不受影响。
        if (!com.handemu.connect.messages.FlowNotifier.forwardEnabled(applicationContext)) return
        // 先登记再判断开关：被用户关掉的应用也要留在列表里，否则关一次就再也找不回来了。
        app.notifyApps.record(current.packageName, appName)
        if (!app.notifyApps.isEnabled(current.packageName)) return
        // 扣住这条通知自己的点击动作：对方点「打开对方 App」时 aim 到这里，
        // 才能在对方手机上精确进到那条消息的会话页，而不是只开个应用首页。
        com.handemu.connect.messages.NotificationClickBridge.remember(
            current.key,
            notification.contentIntent,
        )
        notification.contentIntent?.let { active[current.key] = it }
        // 图标优先用通知自带的大图（不经过包管理器，可见性受限时也能取到）；
        // 没有再按包名取应用图标。
        val extraLarge = runCatching {
            notification.extras?.getParcelable(Notification.EXTRA_LARGE_ICON) as? android.graphics.Bitmap
        }.getOrNull()
        val icon = when {
            extraLarge != null -> com.handemu.connect.messages.AppIcons.transferableFromBitmap(extraLarge)
            else -> com.handemu.connect.messages.AppIcons.transferable(applicationContext, current.packageName)
        }
        app.messageCenter.publishNotification(
            notificationKey = current.key,
            packageName = current.packageName,
            appName = appName,
            title = title.ifBlank { appName },
            text = body,
            occurredAt = current.postTime,
            icon = icon,
        )
    }
}
