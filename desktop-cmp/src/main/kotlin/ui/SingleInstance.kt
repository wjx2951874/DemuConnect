package ui

import java.io.File
import java.io.RandomAccessFile
import java.net.BindException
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
 * 账号消息可能被两个进程重复消费。
 *
 * 判据有两道，端口优先：
 * 1. 监听 127.0.0.1:47831。Windows 上监听端口是独占的（Java 不设 SO_REUSEADDR），
 *    第二个进程 bind 必然抛 BindException。这条跟登录用户、安装目录、APPDATA 全都无关，
 *    是真正「一个都多不起来」的那道闸。
 * 2. 文件锁兜底。万一端口被别的程序占走，还能靠锁文件判。
 *
 * 以前只用文件锁，锁在 %APPDATA%\DemuConnect 下——换用户跑、或者装了两份写进不同
 * APPDATA 时就不是同一个文件了，拦不住，表现就是「有时候能起很多个」。
 */
object SingleInstance {

    private const val PORT = 47831
    private const val CMD_SHOW = "SHOW"

    /** 锁和句柄都要静态持有，一旦被 GC 回收锁就释放了。 */
    private var lock: FileLock? = null
    private var handle: RandomAccessFile? = null
    private var server: ServerSocket? = null

    /** 已有实例收到唤醒请求时调用，由 UI 层在窗口创建后注入。 */
    var onActivate: (() -> Unit)? = null

    /**
     * 尝试成为唯一实例。
     * @return true 表示本进程是第一个；false 表示已有实例在跑，并且已经把它唤到前台。
     */
    fun becomePrimary(): Boolean {
        val socket = bindPort()
        if (socket != null) {
            holdFileLock(required = false)
            server = socket
            serve(socket)
            return true
        }
        // 端口占不上：要么已有实例在跑，要么端口被无关程序占着。
        val awakened = notifyExisting()
        val gotLock = holdFileLock(required = true)
        if (gotLock) {
            // 锁到手说明没有别的 DemuConnect 在跑，端口是被外部程序占的，
            // 这种情况不能把自己拦死，照常启动（只是没有唤醒通道）。
            return true
        }
        // 锁在别人手里：确实已有实例。唤醒失败也直接退，不起第二套。
        if (!awakened) {
            runCatching { java.awt.Toolkit.getDefaultToolkit().beep() }
        }
        return false
    }

    private fun bindPort(): ServerSocket? {
        val socket = runCatching { ServerSocket() }.getOrNull() ?: return null
        return runCatching {
            socket.reuseAddress = false
            socket.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), PORT), 8)
            socket
        }.getOrElse {
            runCatching { socket.close() }
            if (it is BindException) null else null
        }
    }

    /** @return true 表示拿到了锁（或本进程已经持有）。 */
    private fun holdFileLock(required: Boolean): Boolean {
        if (lock != null) return true
        val file = File(core.dataDir(), "single-instance.lock")
        val channel = runCatching { RandomAccessFile(file, "rw") }.getOrNull()
            ?: return !required
        val acquired = runCatching { channel.channel.tryLock() }.getOrNull()
        if (acquired == null) {
            runCatching { channel.close() }
            return false
        }
        lock = acquired
        handle = channel
        return true
    }

    private fun serve(server: ServerSocket) {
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

    /** @return true 表示成功连上已有实例并让它把窗口叫到前台。 */
    private fun notifyExisting(): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), PORT), 600)
            socket.getOutputStream().write("$CMD_SHOW\n".toByteArray())
            socket.getOutputStream().flush()
        }
        true
    }.getOrDefault(false)
}