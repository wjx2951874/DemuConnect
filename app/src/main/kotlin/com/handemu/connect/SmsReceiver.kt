package com.handemu.connect

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

/** 系统新短信广播：交给应用级 SmsSyncManager 实时转发。 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (messages.isEmpty()) return
        val address = messages.firstOrNull()?.originatingAddress ?: return
        val body = messages.joinToString("") { it.messageBody ?: "" }
        val date = messages.firstOrNull()?.timestampMillis ?: System.currentTimeMillis()
        val app = context.applicationContext as? DemuApp
        app?.smsSync?.onSmsReceived(address, body, date)
        // 直接再投递一次消息中心：短信同步开关关掉、或那边对账被系统限流时，
        // 群聊里也不会漏掉这条短信（同一条有稳定 eventId，不会重复）。
        app?.messageCenter?.publishSmsDirect(address, body, date)
        if (body.contains("验证码") || body.contains("verification", ignoreCase = true)) {
            val code = Regex("(?<!\\d)(\\d{4,8})(?!\\d)").find(body)?.groupValues?.get(1)
            if (code != null) app?.smsSync?.onVerificationCode(address, body, code, date)
        }
    }
}
