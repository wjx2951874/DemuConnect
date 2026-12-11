package core

import com.handemu.connect.NativeLink
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread

/** 通道 0 上的字节流包装：Rust 侧一次读/写一段，这里补成 InputStream/OutputStream。 */
class IrohChanInputStream(private val chan: Long) : InputStream() {
    private var pending: ByteArray? = null
    private var offset = 0

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val buffer = pending
        if (buffer != null && offset < buffer.size) {
            val n = minOf(len, buffer.size - offset)
            System.arraycopy(buffer, offset, b, off, n)
            offset += n
            if (offset >= buffer.size) {
                pending = null
                offset = 0
            }
            return n
        }
        val data = NativeLink.nativeRead(chan, maxOf(len, 1)) ?: return -1
        if (data.isEmpty()) return -1
        val n = minOf(len, data.size)
        System.arraycopy(data, 0, b, off, n)
        if (n < data.size) {
            pending = data
            offset = n
        }
        return n
    }
}

class IrohChanOutputStream(private val chan: Long) : OutputStream() {
    override fun write(b: Int) {
        NativeLink.nativeWrite(chan, byteArrayOf(b.toByte()))
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        val slice = if (off == 0 && len == b.size) b else b.copyOfRange(off, off + len)
        NativeLink.nativeWrite(chan, slice)
    }

    override fun flush() = Unit
}

/**
 * iroh 端点宿主：node id 是 Ed25519 公钥，和配对的 P-256 密钥各管各的。
 * 后台线程启动，因为 nativeStart 要建 tokio 运行时并 bind 端点。
 */
object IrohLink {
    @Volatile private var nodeId: String? = null
    @Volatile private var started = false
    @Volatile private var acceptStarted = false

    fun isReady(): Boolean = started && nodeId != null

    fun nodeId(): String? = nodeId

    fun lastError(): String = runCatching { NativeLink.nativeLastError() }.getOrNull().orEmpty()

    fun diagnose(): String = runCatching { NativeLink.nativeDiagnose() }.getOrNull().orEmpty()

    fun selfTest(): String = runCatching { NativeLink.nativeSelfTest() }.getOrDefault("irho 内核不可用")

    /** [seedHex] 为 64 位 hex（32 字节），由调用方持久化，不能每次启动都变。 */
    /**
     * 自建中转地址列表（逗号分隔的 https URL）。
     *
     * 默认为空 = 用 n0 官方 relay，国内网络下这条基本连不上，
     * 表现为「打洞没成、中继也没成」。配置来源见 [core.relayConfigText]。
     */
    @Volatile
    var relays: String = ""

    @Synchronized
    fun start(seedHex: String) {
        if (started) return
        if (!NativeLink.available) return
        // 必须在 nativeStart 之前：端点在 bind 时就把 relay 定下来了
        runCatching { NativeLink.nativeSetRelays(relays) }
        val id = runCatching { NativeLink.nativeStart(seedHex) }.getOrNull() ?: return
        nodeId = id
        started = true
    }

    fun pathOf(handle: Long): String = runCatching { NativeLink.nativePath(handle) }.getOrDefault("closed")

    /** 链路还在不在。内核那边关了会回 closed。 */
    fun isAlive(handle: Long): Boolean = pathOf(handle) != "closed"

    /** 通道号上界，与内核 MAX_CHANNEL 一致。 */
    const val MAX_CHANNEL = 15

    fun dial(peerNode: String): Long {
        if (peerNode.isBlank() || !isReady()) return 0
        return runCatching { NativeLink.nativeDial(peerNode) }.getOrDefault(0L)
    }

    /**
     * 取某一路通道：已有就直接用，没有就现在开一条。
     *
     * 以前这里是「等对方开」，可对端凭什么知道我们要开画面？
     * 跨网时双方没有端口可以互相回连，必须由用的人自己开。
     */
    fun channel(handle: Long, index: Int, timeoutMs: Long = 3_000): Long {
        val existing = runCatching { NativeLink.nativeChan(handle, index) }.getOrDefault(0L)
        if (existing != 0L) return existing
        val opened = runCatching { NativeLink.nativeOpenChannel(handle, index) }.getOrDefault(0L)
        if (opened != 0L) return opened
        // 开失败时再等一小会儿，兼容「对方主动开过来」的情形
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val chan = runCatching { NativeLink.nativeChan(handle, index) }.getOrDefault(0L)
            if (chan != 0L) return chan
            Thread.sleep(50)
        }
        return 0L
    }

    /** 显式开一条通道，不做回退等待，用于数据流这种必须立刻拿到结果的场景。 */
    fun openChannel(handle: Long, index: Int): Long =
        runCatching { NativeLink.nativeOpenChannel(handle, index) }.getOrDefault(0L)

    /** 对端主动开过来的流：只查不建，取走一次。 */
    fun takeChannel(handle: Long, index: Int): Long =
        runCatching { NativeLink.nativeTakeChannel(handle, index) }.getOrDefault(0L)

    fun close(handle: Long) {
        runCatching { NativeLink.nativeClose(handle) }
    }

    /**
     * 收连接循环。每收一条连接，准备好四路流，然后把通道 0 的字节流交给 [onConnection]，
     * 由上层决定这是配对请求还是链路握手。
     */
    fun startAcceptLoop(onConnection: (handle: Long, chan: Long, input: InputStream, output: OutputStream) -> Unit) {
        if (!acceptStarted) {
            synchronized(this) {
                if (acceptStarted) return
                acceptStarted = true
            }
        } else {
            return
        }
        thread(isDaemon = true, name = "iroh-accept") {
            while (true) {
                val handle = runCatching { NativeLink.nativeTakeIncoming() }.getOrDefault(0L)
                if (handle == 0L) {
                    Thread.sleep(400)
                    continue
                }
                val prepared = runCatching { NativeLink.nativePrepareIncoming(handle) }.getOrDefault(false)
                if (!prepared) {
                    close(handle)
                    continue
                }
                val chan = channel(handle, 0)
                if (chan == 0L) {
                    close(handle)
                    continue
                }
                runCatching { onConnection(handle, chan, IrohChanInputStream(chan), IrohChanOutputStream(chan)) }
            }
        }
    }

    /** 等打洞完成：只认 direct，超时还只有中继就报 relay。 */
    fun waitForPath(handle: Long, timeoutMs: Long = 8_000): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        var sawRelay = false
        while (System.currentTimeMillis() < deadline) {
            val path = pathOf(handle)
            if (path.startsWith("direct")) return path
            if (path.startsWith("relay")) sawRelay = true
            Thread.sleep(200)
        }
        return if (sawRelay) "relay" else pathOf(handle)
    }
}