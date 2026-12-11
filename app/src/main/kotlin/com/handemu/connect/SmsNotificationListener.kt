package com.handemu.connect

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/** 手环式通知采集：读取系统实际提供的通知内容，不绕过应用的隐藏正文设置。 */
class SmsNotificationListener : NotificationListenerService() {
    private val smsPackages = setOf(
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

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val current = sbn ?: return
        if (current.packageName == packageName) return
        if (current.packageName in ignoredPackages) return
        // 系统“某某共 3 条新消息”这类汇总条目没有正文，跳过避免占位。
        if (current.notification?.flags?.and(Notification.FLAG_GROUP_SUMMARY) != 0) return
        val notification = current.notification ?: return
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
        // 只有短信应用的通知才进短信通道。以前只要正文带“验证码”就抢走，
        // 结果微信、支付宝、淘宝的验证码通知全被吞进「短信」页签，通知流里看不到。
        val looksLikeSms = current.packageName in smsPackages || title == "短信" || title == "信息"
        if (looksLikeSms) {
            val address = title.ifBlank { "短信" }
            app.smsSync.onSmsReceived(address, text.ifBlank { title }, current.postTime)
            val combined = "$title $text"
            val code = Regex("(?<!\\d)(\\d{4,8})(?!\\d)").find(combined)?.groupValues?.get(1)
            if (code != null) app.smsSync.onVerificationCode(address, text.ifBlank { title }, code, current.postTime)
            return
        }
        val appName = runCatching {
            packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(current.packageName, 0),
            ).toString()
        }.getOrDefault(current.packageName)
        // 只有标题没有正文的通知不流转：多半是「正在运行」「已连接」这类状态提示，
        // 对方收到也没法据此做任何事，只会把通知栏刷满。
        if (text.isBlank()) return
        // 通知流转总开关：关掉后本机通知不再上报给同账户设备，短信通道不受影响。
        if (!com.handemu.connect.messages.FlowNotifier.forwardEnabled(applicationContext)) return
        app.messageCenter.publishNotification(
            notificationKey = current.key,
            packageName = current.packageName,
            appName = appName,
            title = title.ifBlank { appName },
            text = text,
            occurredAt = current.postTime,
            icon = com.handemu.connect.messages.AppIcons.transferable(applicationContext, current.packageName),
        )
    }
}
