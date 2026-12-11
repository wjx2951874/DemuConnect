package com.handemu.connect

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/**
 * 连接保活前台服务。进程不被系统回收，配对后的 TCP 长连接、
 * 局域网监听和剪贴板轮询才能在退出界面后继续工作。
 *
 * 同时持有一个高性能 Wi-Fi 锁：HyperOS 在锁屏/后台会给 Wi-Fi 省电，
 * 关掉省电后长连接不容易掉线。
 */
class DemuKeepAliveService : Service() {
    companion object {
        private const val CHANNEL_ID = "demu_connection"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, DemuKeepAliveService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
                else context.startService(intent)
            }.onFailure { DLog.i(context, "start keep-alive failed: ${it.message}") }
        }
    }

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_demu)
            .setContentTitle("Demu 互联")
            .setContentText("正在保持设备连接，退出界面也不会掉线")
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        startForeground(NOTIFICATION_ID, notification)
        acquireLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        acquireLocks()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // HyperOS 划掉任务时可能直接结束进程；在系统调度之外再主动安排一次恢复。
        DemuKeepAliveService.start(this)
        runCatching {
            val alarm = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val restart = PendingIntent.getService(
                this,
                1001,
                Intent(this, DemuKeepAliveService::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            alarm.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 800, restart)
        }.onFailure { DLog.i(this, "schedule service restart failed: ${it.message}") }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseLocks()
        // 本应用没有“停止后台连接”按钮，异常销毁一律尝试恢复。
        DemuKeepAliveService.start(this)
        super.onDestroy()
    }

    private fun acquireLocks() {
        if (wifiLock == null) {
            runCatching {
                val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                val lock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "demu:link")
                lock.setReferenceCounted(false)
                if (!lock.isHeld) lock.acquire()
                wifiLock = lock
            }.onFailure { DLog.i(this, "wifi lock failed: ${it.message}") }
        }
        if (wakeLock == null) {
            runCatching {
                val power = getSystemService(Context.POWER_SERVICE) as PowerManager
                val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "demu:keep")
                lock.setReferenceCounted(false)
                lock.acquire()
                wakeLock = lock
            }.onFailure { DLog.i(this, "wake lock failed: ${it.message}") }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wifiLock = null
        wakeLock = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "设备连接",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "保持 Demu 设备连接与局域网发现"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }
}