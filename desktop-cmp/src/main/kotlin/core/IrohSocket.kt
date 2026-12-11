package core

import com.handemu.connect.NativeLink
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket

/**
 * 把一条 iroh 双向流伪装成 [Socket]，供 [ScreenSession] 这类照着 Socket 写的代码直接复用。
 *
 * 和安卓端那份的区别，也是这里最关键的一点：**关一条流不能关整条连接**。
 * 跨网时画面流和输入流同时挂在这条连接上，关掉画面不该把控制通道一起带走，
 * 所以 [close] 只是把 chan 置为无效，连接的生命周期仍由 Engine 管。
 */
class IrohSocket(
    private val chan: Long,
    private val handle: Long,
) : Socket() {

    @Volatile
    private var closed = false

    private val input = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed) return -1
            if (len == 0) return 0
            val chunk = runCatching { NativeLink.nativeRead(chan, len) }.getOrNull() ?: return -1
            if (chunk.isEmpty()) return -1
            val n = minOf(chunk.size, len)
            System.arraycopy(chunk, 0, b, off, n)
            return n
        }
    }

    private val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed) return
            val slice = if (off == 0 && len == b.size) b else b.copyOfRange(off, off + len)
            runCatching { NativeLink.nativeWrite(chan, slice) }
        }
    }

    override fun getInputStream(): InputStream = input

    override fun getOutputStream(): OutputStream = output

    /** iroh 没有 IP 和端口；返回 null 避免上层把它当成可回连的局域网地址。 */
    override fun getInetAddress(): InetAddress? = null

    override fun getPort(): Int = 0

    override fun isConnected(): Boolean = !closed

    override fun isClosed(): Boolean = closed

    // iroh 流没有读超时，链路断了会直接读失败，这些设置是空实现。
    override fun setSoTimeout(timeout: Int) = Unit

    override fun setTcpNoDelay(on: Boolean) = Unit

    override fun setKeepAlive(on: Boolean) = Unit

    override fun setSendBufferSize(size: Int) = Unit

    override fun setReceiveBufferSize(size: Int) = Unit

    override fun getReceiveBufferSize(): Int = 1 shl 16

    override fun close() {
        if (closed) return
        closed = true
        // 数据流是独立开的，关掉要顺手还给内核，不然每传一份文件就少 4 条流。
        runCatching { NativeLink.nativeReleaseChannel(chan) }
    }
}

/**
 * 逻辑通道号。以前是「0 控制 / 1 屏幕 / 2 文件 / 3 短信」四路全开，
 * 现在按用途现开，屏幕要两条（画面 + 输入），所以输入单独占 4。
 */
object IrohChannel {
    const val CONTROL = 0
    const val SCREEN_VIDEO = 1
    const val FILE = 2
    const val SMS = 3
    const val SCREEN_INPUT = 4

    /** 按握手里的 kind 选通道号；未知用途给一个稳定但不撞车的号。 */
    fun forKind(kind: String): Int = when (kind.lowercase()) {
        "video" -> SCREEN_VIDEO
        "control" -> SCREEN_INPUT
        "file" -> FILE
        "sms" -> SMS
        else -> 8 + (kind.hashCode() and 0x7).coerceAtLeast(0)
    }
}