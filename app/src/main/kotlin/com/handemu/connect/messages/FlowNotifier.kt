package com.handemu.connect.messages

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.handemu.connect.MainActivity
import com.handemu.connect.R

/**
 * 把对方设备流转过来的通知真正投到本机通知栏。
 *
 * 消息列表和通知栏是两条独立通道：列表保证不丢、可回溯；通知栏保证「不用打开 Demu 也能看见」。
 * 这条通道对应 KDE Connect 的 notification 插件，但那边是端到端直连，我们是走加密云端消息流。
 */
object FlowNotifier {
    /** 点通知进 Demu 消息页时带的消息 id，由 MainActivity 消费。 */
    const val EXTRA_OPEN_FLOW = "demu.open_flow_id"

    /** 点通知上的「镜像对方」时带的对端设备 id / 名称。 */
    const val EXTRA_MIRROR_PEER = "demu.mirror_peer_id"
    const val EXTRA_MIRROR_NAME = "demu.mirror_peer_name"

    /** 点通知上的「打开对方 App」时带的包名。 */
    const val EXTRA_OPEN_APP_PKG = "demu.open_app_pkg"

    /** 来源设备上这条通知的 key，用来让对方执行那次真正的点击。 */
    const val EXTRA_CLICK_KEY = "demu.click_key"

    private const val CHANNEL_ID = "demu_flow_v2"

    /** 0.1.121 建过的旧通道，重要性改不了只能删掉重建。 */
    private const val LEGACY_CHANNEL_ID = "demu_flow"
    private const val CHANNEL_NAME = "跨设备通知"
    private const val CHANNEL_DESC = "同账户设备流转过来的应用通知"

    private const val PREFS = "demu_notify_flow"

    /** 本机通知是否上报给同账户设备。 */
    private const val KEY_FORWARD = "forward"

    /** 收到对方通知时是否投到本机通知栏。关掉后只在 Demu 消息列表里看得到。 */
    private const val KEY_BANNER = "banner"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun forwardEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FORWARD, true)

    fun setForwardEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_FORWARD, enabled).apply()
    }

    fun bannerEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BANNER, true)

    fun setBannerEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BANNER, enabled).apply()
        if (!enabled) cancelAll(context)
    }

    /** 被控常驻通知固定一个 id，停止时按同一个 id 撤掉。 */
    private const val SHARING_ID = 0x0DE3
    private const val SHARING_CHANNEL_ID = "demu-sharing"

    /** 通知 id 统一按「来源设备的通知 key」算，撤回时才能算回同一个 id。 */
    private fun idOfKey(notificationKey: String): Int = ("demu-flow:" + notificationKey).hashCode()

    private fun idOf(message: FlowMessage): Int =
        idOfKey(message.notificationKey.ifBlank { message.id })

    /** 对方把通知划掉了，这边同步撤掉；消息列表保留，只是通知栏不再挂着。 */
    fun cancel(context: Context, notificationKey: String) {
        if (notificationKey.isBlank()) return
        runCatching { NotificationManagerCompat.from(context).cancel(idOfKey(notificationKey)) }
    }

    /**
     * 投一条系统通知。只在「对方流转过来」的通知上调用（own=false），
     * 本机自己采集的通知不该在本机再弹一遍。
     */
    fun show(context: Context, message: FlowMessage) {
        if (message.own) return
        // 通知、验证码短信、主动互发的文字和图片都弹；剪贴板是后台状态，不打扰。
        if (message.kind != FlowKind.APP_NOTIFICATION && message.kind != FlowKind.SMS &&
            message.kind != FlowKind.USER_TEXT && message.kind != FlowKind.IMAGE) return
        if (message.title.isBlank() && message.body.isBlank()) return
        // 只有标题的通知在对方那儿没有可用信息，不占通知栏。
        if (message.body.isBlank()) return
        if (!bannerEnabled(context)) return
        val manager = NotificationManagerCompat.from(context)
        // Android 13+ 没拿到 POST_NOTIFICATIONS 时 notify 会静默失败，提前退出省一次无用的构建。
        if (!manager.areNotificationsEnabled()) return
        ensureChannel(context)

        val id = idOf(message)
        val from = message.sourceName.trim()
        val title = when (message.kind) {
            // 短信没有应用名，用发件号码当标题，一眼知道是哪个平台发的码。
            FlowKind.SMS -> message.address.ifBlank { "验证码短信" }
            FlowKind.USER_TEXT -> from.ifBlank { "消息" }
            FlowKind.IMAGE -> "来自 ${from.ifBlank { "对方设备" }} 的图片"
            else -> message.title.ifBlank { message.appPackage.ifBlank { "通知" } }
        }
        val body = message.body.ifBlank { "（无正文）" }
        // HyperOS 的通知不显示 subText，设备名直接拼进标题。文字/图片标题已带设备名，不再重复拼。
        val displayTitle = when (message.kind) {
            FlowKind.USER_TEXT, FlowKind.IMAGE -> title
            else -> if (from.isNotBlank() && !title.contains(from)) "$title | $from" else title
        }

        // 主体点击改成「镜像对方 App」：这正是用户看到这条通知时九成想做的事——
        // 顺着会话回一句。只想读文字的人走下面那个「查看消息」动作。
        val canMirror = message.sourceDeviceId.isNotBlank()
        val open = baseIntent(context).apply {
            putExtra(EXTRA_OPEN_FLOW, message.id)
            if (canMirror) {
                putExtra(EXTRA_MIRROR_PEER, message.sourceDeviceId)
                putExtra(EXTRA_MIRROR_NAME, message.sourceName)
                if (message.appPackage.isNotBlank()) {
                    putExtra(EXTRA_OPEN_APP_PKG, message.appPackage)
                    putExtra(EXTRA_CLICK_KEY, message.notificationKey)
                }
            }
        }
        val openPending = PendingIntent.getActivity(
            context, id, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_demu)
            .setContentTitle(displayTitle)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setWhen(message.occurredAt)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openPending)

        // 大图标的尺寸不能拍脑袋：给大了系统不缩放、直接裁，图标只剩中间一块。
        // 这里向系统要 notification_large_icon_width（通常 64dp），按它渲染就永远不会裁；
        // 传输图兜底也先缩到这个尺寸再交给系统。
        val iconSize = largeIconSize(context)
        val bigIcon = AppIcons.bitmap(context, message.appPackage, iconSize)
            ?: decodeImageFile(context, message.imagePath)?.let {
                if (it.width == iconSize && it.height == iconSize) it
                else Bitmap.createScaledBitmap(it, iconSize, iconSize, true)
            }
            ?: decodeIcon(message.icon)?.let {
                if (it.width == iconSize && it.height == iconSize) it
                else Bitmap.createScaledBitmap(it, iconSize, iconSize, true)
            }
        bigIcon?.let { builder.setLargeIcon(it) }

        if (canMirror) {
            // 只读文字：回到消息页并高亮这一条。
            val view = baseIntent(context).putExtra(EXTRA_OPEN_FLOW, message.id)
            builder.addAction(
                0, "查看消息",
                PendingIntent.getActivity(
                    context, id + 3, view,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            // 只要画面、不进具体应用。
            val mirror = baseIntent(context)
                .putExtra(EXTRA_MIRROR_PEER, message.sourceDeviceId)
                .putExtra(EXTRA_MIRROR_NAME, message.sourceName)
            builder.addAction(
                0, "只看屏幕",
                PendingIntent.getActivity(
                    context, id + 1, mirror,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        }

        runCatching { manager.notify(id, builder.build()) }
    }

    /** 被远控时常驻在通知栏：不刷声音、不刷横幅，但一定要能一眼看到、一下关掉。 */
    fun showSharing(context: Context, deviceName: String) {
        ensureSharingChannel(context)
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, com.handemu.connect.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, com.handemu.connect.messages.SharingActionReceiver::class.java)
                .setAction(com.handemu.connect.messages.SharingActionReceiver.ACTION_STOP_SHARING),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, SHARING_CHANNEL_ID)
            .setSmallIcon(com.handemu.connect.R.drawable.ic_stat_demu)
            .setContentTitle("${deviceName.ifBlank { "已配对设备" }} 正在控制本机")
            .setContentText("正在查看并操作本机屏幕 · 点「结束远控」立即断开")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "${deviceName.ifBlank { "已配对设备" }} 正在查看并操作本机屏幕。\n点「结束远控」会立刻断开这次共享，它要再连得重新发起请求。",
                ),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .addAction(0, "结束远控", stop)
        runCatching { NotificationManagerCompat.from(context).notify(SHARING_ID, builder.build()) }
    }

    fun cancelSharing(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(SHARING_ID) }
    }

    private fun ensureSharingChannel(context: Context) {
        val manager = context.getSystemService(android.app.NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(SHARING_CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(SHARING_CHANNEL_ID, "被远程控制", android.app.NotificationManager.IMPORTANCE_LOW).apply {
                description = "本机屏幕正被其他设备查看时显示"
                setShowBadge(false)
            },
        )
    }

    fun cancelAll(context: Context) {
        NotificationManagerCompat.from(context).cancelAll()
    }

    private fun baseIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java).apply {
            // 点通知回到已经开着的那个界面，而不是再压一层新的。
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }

    /**
     * 大图标边长（像素）。系统 dimen 报的是 64dp，但 HyperOS 实际排布更紧，
     * 给到 64dp 会被裁掉一条边（图标只剩一半）。这里直接按 48dp 封顶：
     * 宁可比框小一点由系统等比铺开，也不能大出去被裁。
     */
    private fun largeIconSize(context: Context): Int {
        val res = context.resources
        val id = res.getIdentifier("notification_large_icon_width", "dimen", "android")
        val declared = if (id != 0) runCatching { res.getDimensionPixelSize(id) }.getOrDefault(0) else 0
        val cap = (res.displayMetrics.density * 48f).toInt().coerceAtLeast(96)
        return if (declared in 1..cap) declared else cap
    }

    private fun decodeIcon(icon: String): Bitmap? {
        if (icon.isBlank()) return null
        return runCatching {
            val bytes = Base64.decode(icon, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }

    /** 图片消息的本地缩略图：相对 filesDir 的路径，读不到就返回 null。 */
    private fun decodeImageFile(context: Context, rel: String): Bitmap? {
        if (rel.isBlank()) return null
        return runCatching {
            val file = java.io.File(context.filesDir, rel)
            if (!file.exists()) return null
            BitmapFactory.decodeFile(file.absolutePath)
        }.getOrNull()
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        // 旧通道是 DEFAULT 重要性，建好之后等级改不了；删掉让它不再出现在设置里。
        if (manager.getNotificationChannel(LEGACY_CHANNEL_ID) != null) {
            runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
        }
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            // HIGH 才会横幅弹出；DEFAULT 只在通知栏躺着，等于用户根本注意不到。
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = CHANNEL_DESC
            setShowBadge(true)
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)
    }
}
