package core

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 一条公网中继端点。
 *
 * 两台设备都不在任何一端可被直连的位置时（手机在运营商 NAT 后、电脑在家宽后面），
 * 唯一能走的路就是双方都主动连到中继，由中继把两条 TCP 拼成一条。
 */
data class RelayEndpoint(val host: String, val port: Int) {
    val address: InetSocketAddress get() = InetSocketAddress(host, port)
    override fun toString(): String = "$host:$port"
}

/**
 * 自建公网中继客户端（DEMU1 协议）。
 *
 * 与安卓端 [com.handemu.connect.pairing.RelayClient] 同协议、同端点、同口令：
 * 桌面端此前只有「局域网 + iroh」两条路，而 iroh 要交换 node id 才能拨号、
 * 云账号又不存 node，于是跨网永远无路可走。补上这条后，跨网才真正成立。
 *
 * 通道用 tag 区分：`link` 走链路握手，`d:xxxxxxxxxxxx` 走屏幕/文件的裸数据流。
 */
object Relay {
    /** 配对共享口令，与中继服务端 `-token`、安卓端保持一处。 */
    const val TOKEN = "be55628694d58da7"
    const val LINK_TAG = "link"

    /** 主备顺序必须与安卓端完全一致：两台后端不共享配对状态，走岔了就互相看不到。 */
    val candidates: List<RelayEndpoint> = listOf(
        RelayEndpoint("122.51.16.195", 8443),
        RelayEndpoint("47.86.39.70", 8443),
    )

    @Volatile
    var active: RelayEndpoint = candidates.first()
        private set

    fun markActive(endpoint: RelayEndpoint) {
        active = endpoint
    }

    /** 中继在线通道：服务器用它把「对端上线」「对端在等某条 tag」推过来。 */
    class Presence(
        val endpoint: RelayEndpoint,
        val socket: Socket,
        val reader: BufferedReader,
        val writer: BufferedWriter,
        val firstLine: String,
    ) {
        fun ping() {
            runCatching {
                writer.write("PING\n")
                writer.flush()
            }
        }

        fun close() {
            runCatching {
                writer.write("BYE\n")
                writer.flush()
            }
            runCatching { socket.close() }
        }
    }

    /**
     * 请求一条管道并等对端到达。服务器 `pairTimeout` 是 20 秒，这里默认留 1 秒余量。
     */
    fun openPair(selfId: String, peerId: String, tag: String, waitMs: Int = 19_000): Socket {
        val order = linkedSetOf(active) + candidates.filter { it != active }
        var failure: Throwable? = null
        for (endpoint in order) {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(endpoint.address, 6_000)
                socket.soTimeout = waitMs
                val out = socket.getOutputStream()
                out.write("DEMU1 pair $selfId $peerId $TOKEN $tag\n".toByteArray())
                out.flush()
                val line = readLine(socket.getInputStream()) ?: error("中继无响应")
                when {
                    line == "READY" -> {
                        socket.soTimeout = 0
                        markActive(endpoint)
                        return socket
                    }
                    line.startsWith("ERR") -> error("中继拒绝：$line")
                    else -> error("中继握手异常：$line")
                }
            } catch (t: Throwable) {
                failure = t
                runCatching { socket.close() }
            }
        }
        throw failure ?: IllegalStateException("中继不可达")
    }

    /** 登记在线并拿推送通道；成功返回后调用方要持续读 EVENT 行，并每 10 秒 PING 续活。 */
    fun openPresence(selfId: String, connectMs: Int = 6_000, readMs: Int = 70_000): Presence {
        var failure: Throwable? = null
        for (endpoint in candidates) {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(endpoint.address, connectMs)
                socket.soTimeout = readMs
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
                writer.write("DEMU1 presence $selfId - $TOKEN\n")
                writer.flush()
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val first = reader.readLine() ?: error("中继在线查询无响应")
                if (first.startsWith("ERR")) error(first)
                markActive(endpoint)
                return Presence(endpoint, socket, reader, writer, first)
            } catch (t: Throwable) {
                failure = t
                runCatching { socket.close() }
            }
        }
        throw failure ?: IllegalStateException("中继不可达")
    }

    /**
     * 逐字节读一行。不能用 BufferedReader：握手行之后紧跟的可能是二进制流，
     * 缓冲读会把它预读进缓冲里，后面就再也读不回来了。
     */
    fun readLine(input: InputStream, limit: Int = 4096): String? {
        val buffer = ByteArray(limit)
        var size = 0
        while (size < limit) {
            val value = input.read()
            if (value < 0) return if (size == 0) null else String(buffer, 0, size, Charsets.UTF_8).trim()
            if (value == '\n'.code) return String(buffer, 0, size, Charsets.UTF_8).trim()
            buffer[size++] = value.toByte()
        }
        return String(buffer, 0, size, Charsets.UTF_8).trim()
    }
}