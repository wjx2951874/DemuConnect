package com.handemu.connect.pairing

import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStream
import java.io.OutputStreamWriter
import java.net.Socket

/**
 * 公网中继客户端。
 *
 * 两台设备不在同一局域网时，双方都主动连到中继服务器，由服务器把两条 TCP 拼成一条。
 * 通道用 tag 区分：link 走链路握手，d:<id> 走屏幕/文件的裸数据流。
 *
 * 中继端点由 [RelayEndpoints] 提供主备候选：presence 建连时选定当前端点，
 * 配对 / TURN / 探测都跟随该端点；当前端点不可达时按候选顺序自动切换。
 */
object RelayClient {
    const val LINK_TAG = "link"

    val TOKEN: String get() = RelayEndpoints.TOKEN

    class Presence(
        val endpoint: RelayEndpoint,
        val socket: Socket,
        val reader: java.io.BufferedReader,
        val writer: BufferedWriter,
        val firstLine: String,
    ) {
        fun ping() {
            writer.write("PING\n")
            writer.flush()
        }

        fun close() {
            runCatching {
                writer.write("BYE\n")
                writer.flush()
            }
            runCatching { socket.close() }
        }
    }

    /** 请求一条管道并等到对方到达（READY）。服务器最长等 20 秒。 */
    fun openPair(selfId: String, peerId: String, tag: String, waitMs: Int = 19_000): Socket {
        // 先用当前端点，失败再按候选顺序切到其它中继。
        val order = linkedSetOf(RelayEndpoints.active) +
            RelayEndpoints.candidates.filter { it != RelayEndpoints.active }
        var failure: Throwable? = null
        for (ep in order) {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(ep.address, 8_000)
                socket.soTimeout = waitMs
                val out = socket.getOutputStream()
                out.write("DEMU1 pair $selfId $peerId $TOKEN $tag\n".toByteArray())
                out.flush()
                val line = readLine(socket.getInputStream()) ?: throw IOException("中继无响应")
                when {
                    line == "READY" -> {
                        socket.soTimeout = 0
                        RelayEndpoints.markActive(ep)
                        return socket
                    }
                    line.startsWith("ERR") -> throw IOException("中继拒绝：$line")
                    else -> throw IOException("中继握手异常：$line")
                }
            } catch (t: Throwable) {
                failure = t
                runCatching { socket.close() }
            }
        }
        throw failure ?: IOException("中继不可达")
    }

    /** 登记在线并建立推送通道；返回后可以持续读 EVENT 行。 */
    fun openPresence(selfId: String): Presence {
        var failure: Throwable? = null
        for (ep in RelayEndpoints.candidates) {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(ep.address, 8_000)
                socket.soTimeout = 70_000
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
                writer.write("DEMU1 presence $selfId - $TOKEN\n")
                writer.flush()
                val reader = socket.getInputStream().bufferedReader()
                val first = reader.readLine() ?: throw IOException("中继在线查询无响应")
                if (first.startsWith("ERR")) throw IOException(first)
                RelayEndpoints.markActive(ep)
                return Presence(ep, socket, reader, writer, first)
            } catch (t: Throwable) {
                failure = t
                runCatching { socket.close() }
            }
        }
        throw failure ?: IOException("中继不可达")
    }

    /**
     * 逐字节读一行：握手行之后紧跟的是二进制流（视频、文件），
     * 用 BufferedReader 会预读，把首包数据吞掉。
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
