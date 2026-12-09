package rikka.shizuku

import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService

/**
 * Shizuku 13.x 把 newProcess 收成了 private，ShizukuRemoteProcess 的构造函数也是包内可见，
 * 所以这里放在同包下，直接走 IShizukuService 创建远程进程，再包成本地 Process 使用。
 */
object DemuShizukuExec {

    fun newProcess(command: Array<String>): Process {
        val binder = Shizuku.getBinder() ?: throw IllegalStateException("Shizuku 服务不可用")
        val service = IShizukuService.Stub.asInterface(ShizukuBinderWrapper(binder))
            ?: throw IllegalStateException("Shizuku 服务不可用")
        val remote: IRemoteProcess = service.newProcess(command, null, null)
            ?: throw IllegalStateException("Shizuku 无法创建进程")
        return ShizukuRemoteProcess(remote)
    }
}
