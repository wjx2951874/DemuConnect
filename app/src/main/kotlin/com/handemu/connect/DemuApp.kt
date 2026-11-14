package com.handemu.connect

import android.app.Application
import com.handemu.connect.account.DemuAccount
import com.handemu.connect.pairing.PairingManager

/**
 * 应用级连接宿主：配对/发现/长连接不再跟着 Activity 走。
 * 前台服务只负责把进程保活，真正的连接状态由这里的单例持有。
 */
class DemuApp : Application() {
    lateinit var account: DemuAccount
        private set
    lateinit var pairing: PairingManager
        private set

    override fun onCreate() {
        super.onCreate()
        DLog.install(this)
        account = DemuAccount(this)
        pairing = PairingManager(this) {
            account.state.value.accountId.ifBlank { "local" }
        }
        pairing.start()
        DLog.i(this, "application started, pairing service running")
    }
}
