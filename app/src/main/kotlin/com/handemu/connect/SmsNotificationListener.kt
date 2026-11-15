package com.handemu.connect

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * HyperOS 的「验证码安全保护」会让第三方 App 从短信数据库读不到验证码正文。
 * 系统短信通知通常仍显示验证码，这里作为兜底提取，交给 SmsSyncManager 同步。
 *
 * 需要用户在系统「通知使用权」里手动开启本服务，未开启不影响原有短信读取。
 */
class SmsNotificationListener : NotificationListenerService() {
    private val smsPackages = setOf(
        "com.android.mms",
        "com.miui.smsextra",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
    )

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        if (text.isBlank() && title.isBlank()) return

        val looksLikeSms = sbn.packageName in smsPackages ||
            title.contains("短信") ||
            title.contains("信息") ||
            text.contains("验证码") ||
            text.contains("verification", ignoreCase = true)
        if (!looksLikeSms) return

        val combined = "$title $text"
        val code = Regex("(?<!\\d)(\\d{4,8})(?!\\d)").find(combined)?.groupValues?.get(1) ?: return
        val app = applicationContext as? DemuApp ?: return
        app.smsSync.onVerificationCode(
            source = title.ifBlank { "短信验证码" },
            text = text.ifBlank { title },
            code = code,
            date = sbn.postTime,
        )
    }
}
