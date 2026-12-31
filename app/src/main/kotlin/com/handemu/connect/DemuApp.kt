package com.handemu.connect

import android.app.Application
import com.handemu.connect.account.DemuAccount
import com.handemu.connect.account.DemuCloudDevice
import com.handemu.connect.pairing.PairingManager
import com.handemu.connect.privilege.PrivilegeManager
import com.handemu.connect.screen.ScreenMirrorManager
import com.handemu.connect.transfer.FileTransferManager
import com.handemu.connect.sync.ClipboardSyncManager
import com.handemu.connect.system.SystemControlManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 应用级连接宿主：配对/发现/长连接不再跟着 Activity 走。
 * 前台服务只负责把进程保活，真正的连接状态由这里的单例持有。
 */
class DemuApp : Application() {
    lateinit var account: DemuAccount
        private set
    lateinit var pairing: PairingManager
        private set
    lateinit var transfers: FileTransferManager
        private set
    lateinit var clipboardSync: ClipboardSyncManager
        private set
    lateinit var messageCenter: com.handemu.connect.messages.MessageCenter
        private set
    lateinit var smsWatcher: com.handemu.connect.messages.SmsInboxWatcher
        private set
    lateinit var notifyApps: com.handemu.connect.messages.NotificationAppRegistry
        private set
    lateinit var privilege: PrivilegeManager
        private set
    lateinit var screen: ScreenMirrorManager
        private set
    lateinit var system: SystemControlManager
        private set
    lateinit var web: com.handemu.connect.web.WebConsole
        private set
    /**
     * 闪退兜底：把最后一次未捕获异常的完整堆栈写到外部文件目录，
     * 用户在「文件管理 → Android/data/com.handemu.connect/files」里就能拿到。
     * 原生层崩溃（Rust/JNI）抓不到，这种情况只能看 logcat，所以这里只保证 Java/Kotlin 侧有据可查。
     */
    private fun installCrashCatcher() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA)
                    .format(java.util.Date())
                val text = buildString {
                    append("time=").append(stamp).append('\n')
                    append("thread=").append(thread.name).append('\n')
                    append("version=").append(BuildConfig.VERSION_NAME).append('\n')
                    append(android.util.Log.getStackTraceString(error))
                }
                val dir = getExternalFilesDir(null) ?: filesDir
                java.io.File(dir, "crash-last.txt").writeText(text)
            }
            previous?.uncaughtException(thread, error)
                ?: run { android.os.Process.killProcess(android.os.Process.myPid()) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var connectionWatchdog: ConnectionWatchdog

    override fun onCreate() {
        super.onCreate()
        installCrashCatcher()
        DLog.install(this)
        account = DemuAccount(this)
        pairing = PairingManager(this) {
            account.state.value.accountId.ifBlank { "local" }
        }
        // 互联记录：落本地文件，名字从当前配对表里取，取不到就显示设备名兜底。
        com.handemu.connect.history.ConnectionLog.init(this)
        com.handemu.connect.history.ConnectionLog.setNameResolver { peerId ->
            pairing.peers.value.firstOrNull { it.id == peerId }?.name.orEmpty()
        }
        // iroh 端点不在主线程起：它在主线程做 tokio 初始化和端点 bind，
        // 一旦内核出问题就是「点开即闪退」。放后台线程，失败也只影响 iroh 测试。
        com.handemu.connect.pairing.IrohLink.startAsync(this)
        transfers = FileTransferManager(this, pairing)
        messageCenter = com.handemu.connect.messages.MessageCenter(this, account)
        // 验证码短信转发：只在开关打开时注册监听，且只转发含验证码特征的短信。
        smsWatcher = com.handemu.connect.messages.SmsInboxWatcher(this) { address, body, date ->
            messageCenter.publishSms(address, body, date)
        }
        notifyApps = com.handemu.connect.messages.NotificationAppRegistry(this)
        clipboardSync = ClipboardSyncManager(this, pairing)
        clipboardSync.cloudSync = messageCenter::publishClipboard
        clipboardSync.cloudActive = { account.state.value.loggedIn && !account.state.value.authStale }
        messageCenter.onClipboard = { text, eventId ->
            clipboardSync.applyRemoteClipboard(text, eventId)
        }
        privilege = PrivilegeManager(this)
        screen = ScreenMirrorManager(this, pairing, privilege)
        system = SystemControlManager(this, pairing, privilege)
        web = com.handemu.connect.web.WebConsole(this, privilege, account)
        pairing.start()
        // 每次回到前台立刻重连一次：不用退出页面、不用杀进程，状态自己会变。
        registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: android.app.Activity) {
                runCatching { pairing.refresh() }
                // 回到前台顺手补一次网页控制台上线，断线重试兜底之外的第二次机会
                runCatching { web.autoStart() }
                // 进程可能在后台被杀过，期间进来的验证码没人转发：回前台补扫一次。
                runCatching { smsWatcher.kick() }
            }

            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) = Unit
            override fun onActivityStarted(activity: android.app.Activity) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivityStopped(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        })
        DemuKeepAliveService.start(this)
        // 进程一起来就以账号身份上线，用户不需要进「网页控制台」页面点任何东西
        web.autoStart()
        // 上次开着就接着监听；没开就什么都不做（不注册 observer、不读库）。
        smsWatcher.start()
        connectionWatchdog = ConnectionWatchdog(this, privilege, scope)
        connectionWatchdog.start()
        scope.launch {
            privilege.state.map { it.anyReady }.distinctUntilChanged().collect { ready ->
                if (ready) connectionWatchdog.start()
            }
        }
        // 登录态变化时自动把本机配对记录并入账户，并拉取账户设备。
        // 不依赖当前页面是否打开，退后台/重进也能补同步。
        scope.launch {
            account.state
                .map { it.loggedIn to it.accountId }
                .distinctUntilChanged()
                .collect { (loggedIn, accountId) ->
                    if (!loggedIn || accountId.isBlank()) return@collect
                    runCatching { web.autoStart() }
                    runCatching {
                        pairing.moveLocalTo(accountId)
                        pairing.mergeCloudDevices(account.listCloudDevices())
                        val localPeers = pairing.loadPeers().filter {
                            it.owner == accountId || it.owner == "local"
                        }
                        if (localPeers.isNotEmpty()) {
                            account.syncCloudDevices(
                                // 先把自己放进去，别的设备才认识本机
                                listOf(pairing.selfCloudDevice()) + localPeers.map { peer ->
                                    DemuCloudDevice(
                                        id = peer.id,
                                        name = peer.name,
                                        publicKey = peer.publicKey,
                                        lastIp = peer.lastIp,
                                        lastPort = peer.lastPort,
                                        pairedAt = peer.pairedAt,
                                    )
                                }
                            )
                        }
                    }.onFailure {
                        DLog.i(this@DemuApp, "account auto sync failed: ${it.message}")
                    }
                }
        }
        DLog.i(this, "application started, pairing service running")
    }
}
