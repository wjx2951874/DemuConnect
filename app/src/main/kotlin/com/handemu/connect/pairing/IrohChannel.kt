package com.handemu.connect.pairing

import com.handemu.connect.NativeLink
import java.io.Closeable

/**
 * 一条 iroh 双向流上的行读写封装。
 *
 * 为什么要有它：阶段 2 要把屏幕/文件/短信都搬到 iroh 的四路流上，而那些代码现在
 * 都是对着 `Socket` 的 `InputStream/OutputStream` 写的。这里先把「读一行、写一行」
 * 这层最小接口做出来，后面再往 Socket 适配器上演进。
 *
 * 注意：通道句柄归连接所有，`nativeClose(handle)` 会把整条连接和它的所有通道一起关，
 * 所以这里不提供单通道关闭——需要时在 Rust 侧补。
 */
class IrohChannel(private val chan: Long) : Closeable {
    private val pending = StringBuilder()
    private val readBuf = ByteArray(8 * 1024)

    /** 读一行（不含换行）；返回 null 表示对端关闭或出错。 */
    fun readLine(): String? {
        while (true) {
            val idx = pending.indexOf("\n")
            if (idx >= 0) {
                val line = pending.substring(0, idx)
                pending.delete(0, idx + 1)
                return line
            }
            val chunk = runCatching { NativeLink.nativeRead(chan, readBuf.size) }.getOrNull() ?: return null
            if (chunk.isEmpty()) return null
            pending.append(String(chunk, Charsets.UTF_8))
            // 防御：对方一直不发换行就别把内存吃光。
            if (pending.length > 1 shl 20) return null
        }
    }

    /** 写一行；返回是否写成功。 */
    fun writeLine(text: String): Boolean {
        val bytes = (text + "\n").toByteArray(Charsets.UTF_8)
        return runCatching { NativeLink.nativeWrite(chan, bytes) }.getOrDefault(-1) == bytes.size
    }

    /** 通道级只是个标记，真正的关闭由连接句柄负责。 */
    override fun close() {
        pending.setLength(0)
    }
}