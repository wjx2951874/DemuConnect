package ui

import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileLock
import javax.swing.SwingUtilities
import kotlin.concurrent.thread

/**
 * 单实例保护。
 *
 * 双击第二次时不应该再起一套：会多出一个托盘图标、两套引擎各自监听设备、
 * 账号消息可能被两个进程重复消费。这里的做法是文件锁判断唯一性，
 * 本地 socket 只用来「叫醒已有窗口」，不做业务通信。
 */
object SingleInstance {

    private const val PORT = 47831
    private const val CMD_SHOW = "SHOW"

    /** 锁和句柄都要静态持有，一旦被 GC 回收锁就释放了。 */
    private var lock: FileLock? = null
    private var handle: RandomAccessFile? = null

    /** 已有实例收到唤醒请求时调用，由 UI 层在窗口创建后注入。 */
    var onActivate: (() -> Unit)? = null

    /**
     * 尝试成为唯一实例。
     * @return true 表示本进程是第一个；false 表示已有实例在跑，并且已经把它唤到前台。
     */
    fun becomePrimary(): Boolean {
        val file = File(core.dataDir(), "single-instance.lock")
        val channel = runCatching { RandomAccessFile(file, "rw") }.getOrNull() ?: return true
        val acquired = runCatching { channel.channel.tryLock() }.getOrNull()
        if (acquired == null) {
            // 同一个 JVM 内重复加锁会抛异常，这里一并按「已有实例」处理
            runCatching { channel.close() }
            notifyExisting()
            return false
        }
        lock = acquired
        handle = channel
        startServer()
        return true
    }

    private fun startServer() {
        val server = runCatching {
            ServerSocket(PORT, 8, InetAddress.getLoopbackAddress())
        }.getOrNull() ?: return
        thread(isDaemon = true, name = "demu-single-instance") {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    val cmd = client.getInputStream().bufferedReader().readLine()?.trim()
                    if (cmd == CMD_SHOW) {
                        // 窗口操作必须在 AWT 事件线程上做
                        SwingUtilities.invokeLater { onActivate?.invoke() }
                    }
                }
                runCatching { client.close() }
            }
        }
    }

    private fun notifyExisting() {
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), PORT), 600)
                socket.getOutputStream().write("$CMD_SHOW\n".toByteArray())
                socket.getOutputStream().flush()
            }
        }
    }
}