package com.handemu.connect

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 开机后把保活服务拉起来，不用先点开应用才有连接。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        DLog.i(context, "boot completed, starting keep-alive")
        DemuKeepAliveService.start(context)
    }
}