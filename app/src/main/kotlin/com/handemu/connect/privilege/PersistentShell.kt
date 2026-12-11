package com.handemu.connect.privilege

import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 一条常驻的提权 shell 会话。
 *
 * 之前每条命令都 fork 一次 `su -c`：进程创建 + 一次 SELinux 上下文切换 + su 客户端
 * 走一遍内核授权，单条就要几百毫秒；面板一次开关要跑两三遍，累积成好几秒。
 * 这里只授权一次，之后所有命令写进同一条 stdin、从同一条 stdout 读回来。
 *
 * 命令结束靠往 shell 里写 `echo <唯一标记>:$?` 判断，标记带自增序号和纳秒时间，
 * 不会和命令自己的输出撞。命令超时则整条会话作废（里面可能还挂着 sleep/ping），
 * 下次调用自动重建，绝不拿一条可能错位的流继续用。
 */
internal class PersistentShell private constructor(
    private val process: Process,
    private val label: String,
) {
    private val stdin: OutputStream = process.outputStream
    private val queue = LinkedBlockingQueue<String>()
    private val seq = AtomicInteger(0)
    private val lock = Any()

    @Volatile
    private var dead = false

    init {
        // stdout 与 stderr 分开抽，避免管道写满把命令卡住；同一条流只挂一个线程。
        pump(process.inputStream)
        val err = process.errorStream
        if (err !== process.inputStream) pump(err)
    }

    val alive: Boolean get() = !dead && process.isAlive

    private fun pump(stream: InputStream) {
        Thread {
            runCatching { stream.bufferedReader().forEachLine { queue.offer(it) } }
            if (!process.isAlive) {
                dead = true
                queue.offer(EOF)
            }
        }.apply {
            isDaemon = true
            name = "demu-shell-$label"
            start()
        }
    }

    /** 返回 (退出码, 输出)。退出码 -1 表示会话断了或超时，此时输出只作参考。 */
    fun run(command: String, timeoutMs: Long): Pair<Int, String> = synchronized(lock) {
        if (!alive) return@synchronized -1 to "会话已断开"

        val marker = "DEMU_DONE_${seq.incrementAndGet()}_${System.nanoTime()}"
        val out = StringBuilder()
        try {
            stdin.write((command + "\n").toByteArray())
            stdin.write(("echo $marker:\$?\n").toByteArray())
            stdin.flush()
        } catch (t: Throwable) {
            dead = true
            return@synchronized -1 to "写入失败：${t.message}"
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val remain = deadline - System.currentTimeMillis()
            if (remain <= 0) {
                dead = true
                runCatching { process.destroy() }
                val partial = out.toString().trim()
                return@synchronized -1 to partial.ifBlank { "执行超时（${timeoutMs}ms）" }
            }
            val line = runCatching { queue.poll(remain, TimeUnit.MILLISECONDS) }.getOrNull()
                ?: continue
            if (line == EOF) {
                dead = true
                return@synchronized -1 to out.toString().trim()
            }
            // 命令可能不带换行结尾（printf 之类），标记会拼在同一行末尾。
            val hit = line.indexOf(marker)
            if (hit >= 0) {
                if (hit > 0) out.append(line.substring(0, hit))
                val code = line.substring(hit + marker.length)
                    .removePrefix(":").trim().toIntOrNull() ?: 0
                return@synchronized code to out.toString().trim()
            }
            out.append(line).append('\n')
        }
        @Suppress("UNREACHABLE_CODE")
        -1 to out.toString().trim()
    }

    fun close() {
        dead = true
        runCatching { stdin.close() }
        runCatching { process.destroy() }
    }

    companion object {
        /** 队列里的结束哨兵：用不可能出现在真实输出里的控制字符。 */
        private const val EOF = "\u0000DEMU_SHELL_EOF\u0000"

        /** 起一条 root 会话，并真跑一次 id 验证内核确实给了 uid=0。 */
        fun openRoot(): PersistentShell? = runCatching {
            val p = ProcessBuilder("su").start()
            val shell = PersistentShell(p, "root")
            val (code, out) = shell.run("id", 4_000)
            if (code == 0 && out.contains("uid=0")) shell else {
                Log.i("DemuShell", "root shell 不可用 code=$code out=${out.take(80)}")
                shell.close()
                null
            }
        }.getOrNull()

        /** Shizuku 侧同样能拿到一个交互 sh，省掉每条命令重开进程。 */
        fun openShizuku(): PersistentShell? = runCatching {
            val p = rikka.shizuku.DemuShizukuExec.newProcess(arrayOf("sh"))
            val shell = PersistentShell(p, "shizuku")
            val (code, out) = shell.run("id", 4_000)
            if (code == 0 && out.isNotBlank()) shell else {
                Log.i("DemuShell", "shizuku shell 不可用 code=$code out=${out.take(80)}")
                shell.close()
                null
            }
        }.getOrNull()
    }
}

/** 每条通道各自缓存一条会话，断了就重建。 */
internal object ShellPool {
    private var root: PersistentShell? = null
    private var shizuku: PersistentShell? = null
    private var rootRetryAt = 0L
    private var shizukuRetryAt = 0L
    private val lock = Any()

    /** 起不来就别每条命令都白试一次，30 秒后再给机会（比如用户刚点了授权）。 */
    private const val RETRY_BACKOFF_MS = 30_000L

    fun get(channel: PrivilegeChannel): PersistentShell? = synchronized(lock) {
        val cached = when (channel) {
            PrivilegeChannel.Root -> root
            PrivilegeChannel.Shizuku -> shizuku
        }
        if (cached != null && cached.alive) return@synchronized cached
        cached?.close()
        val now = System.currentTimeMillis()
        val retryAt = when (channel) {
            PrivilegeChannel.Root -> rootRetryAt
            PrivilegeChannel.Shizuku -> shizukuRetryAt
        }
        if (cached == null && now < retryAt) return@synchronized null
        val fresh = when (channel) {
            PrivilegeChannel.Root -> PersistentShell.openRoot()
            PrivilegeChannel.Shizuku -> PersistentShell.openShizuku()
        }
        when (channel) {
            PrivilegeChannel.Root -> {
                root = fresh
                if (fresh == null) rootRetryAt = now + RETRY_BACKOFF_MS
            }
            PrivilegeChannel.Shizuku -> {
                shizuku = fresh
                if (fresh == null) shizukuRetryAt = now + RETRY_BACKOFF_MS
            }
        }
        fresh
    }

    fun reset(channel: PrivilegeChannel) = synchronized(lock) {
        when (channel) {
            PrivilegeChannel.Root -> {
                root?.close()
                root = null
                rootRetryAt = 0L
            }
            PrivilegeChannel.Shizuku -> {
                shizuku?.close()
                shizuku = null
                shizukuRetryAt = 0L
            }
        }
    }

    fun resetAll() = synchronized(lock) {
        root?.close()
        root = null
        shizuku?.close()
        shizuku = null
    }
}
