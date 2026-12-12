package com.handemu.connect.messages

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.handemu.connect.DemuApp

/**
 * 通知栏「结束远控」按钮的落点。
 *
 * 为什么不直接把 PendingIntent 指到 Activity：被控时用户多半就在别的 App 里，
 * 点一下不该被拽回 Demu 界面，直接断开才是他要的。
 */
class SharingActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_STOP_SHARING = "com.handemu.connect.action.STOP_SHARING"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_STOP_SHARING) return
        val app = context.applicationContext as? DemuApp ?: return
        runCatching { app.screen.stopSharing() }
        FlowNotifier.cancelSharing(context)
    }
}
