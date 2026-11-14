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
        (context.applicationContext as? DemuApp)?.smsSync?.onSmsReceived(address, body, date)
    }
}
