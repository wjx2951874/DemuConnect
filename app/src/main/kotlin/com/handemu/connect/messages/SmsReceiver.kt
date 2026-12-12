package com.handemu.connect.messages

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.handemu.connect.DemuApp

/**
 * 广播通道：系统发来新短信时直接唤醒。
 *
 * 这条比 ContentObserver 可靠——进程被杀后系统仍会拉起静态接收器，不会漏；
 * observer 只有在进程活着时才触发。两者同时开，靠事件 id 去重。
 *
 * 注意：验证码类短信能不能通过广播到达，取决于 READ_RESTRICTED_MESSAGES
 * （小米叫「通知类短信」），没开的话广播里根本没有这一条。
 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val app = context.applicationContext as? DemuApp ?: return
        val watcher = app.smsWatcher
        if (!watcher.enabled) return
        val parts = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }
            .getOrNull() ?: return
        if (parts.isEmpty()) return

        // 一条长短信会被拆成多段，同一发件人的段要拼回整条再判断是不是验证码，
        // 否则「您的验证码是」和「123456」会被当成两条分别判断，都判断不出来。
        parts.groupBy { it.originatingAddress.orEmpty() }.forEach { (address, segments) ->
            val body = segments.joinToString("") { it.messageBody.orEmpty() }
            val at = segments.maxOfOrNull { it.timestampMillis } ?: System.currentTimeMillis()
            watcher.onBroadcastSms(address, body, at)
        }
        // 让 provider 游标也往前走，避免 observer 随后把同一条再补发一次。
        watcher.kick()
    }
}
