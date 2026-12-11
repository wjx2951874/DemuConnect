package com.handemu.connect.pairing

import com.handemu.connect.NativeLink
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket

/**
 * 把一条 iroh 双向流伪装成 [Socket]。
 *
 * 为什么需要它：PairingManager 里整套链路逻辑（LINK_HELLO 握手、心跳、INFO_REQ/RES、
 * 屏幕与文件的数据流分发）都是照着 Socket 的 InputStream/OutputStream 写的。
 * 与其把上面那些全部改一遍（回归面太大），不如在这里补一个适配层，
 * 让 iroh 通道原样走进 startLink()，两端协议栈完全一致。
 *
 * 只实现真正被用到的方法：读写、关闭、超时设置。
 * 注意 iroh 流没有「读超时」，链路断了会直接读失败，所以 setSoTimeout 是空实现。
 */
class IrohSocket(
    private val chan: Long,
    private val handle: Long,
    /** 这条 Socket 是否「拥有」整条连接。控制链路为 true，画面/文件这类子流必须为 false。 */
    private val ownsConnection: Boolean = false,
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

    /**
     * iroh 链路没有 IP 和端口。这里返回 null 是刻意的：
     * 上层会把 inetAddress 当成「可以回连的局域网地址」存库，返回 127.0.0.1 会污染配对记录。
     */
    override fun getInetAddress(): InetAddress? = null

    override fun getPort(): Int = 0

    override fun isConnected(): Boolean = !closed

    override fun isClosed(): Boolean = closed

    override fun setSoTimeout(timeout: Int) = Unit

    override fun setTcpNoDelay(on: Boolean) = Unit

    override fun setKeepAlive(on: Boolean) = Unit

    override fun setSendBufferSize(size: Int) = Unit

    override fun setReceiveBufferSize(size: Int) = Unit

    override fun getReceiveBufferSize(): Int = 1 shl 16

    override fun close() {
        if (closed) return
        closed = true
        // 只有控制链路才关整条连接。以前这里无条件关连接，
        // 结果关一次画面就把还在用的控制通道一起带走了。
        if (ownsConnection) runCatching { NativeLink.nativeClose(handle) }
    }
}