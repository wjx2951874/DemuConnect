package com.handemu.connect.pairing

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * 打洞打不穿时的兜底：让服务器帮忙转发 UDP。
 *
 * 为什么这条路能通：两端都主动往服务器发包，各自的 NAT 只认“我发出去的那个目的地”，
 * 服务器从同一个地址和端口回发，天然被放行——不需要任何一端愿意接受陌生入站。
 *
 * 为什么不直接用 TCP 中继：TCP 丢一个包整条队列等它，切页面时大关键帧会把延迟堆到几秒。
 * 换成 UDP 之后由 [UdpTunnel] 自己重传，丢包只影响一帧。
 */
object TurnSession {

    /**
     * 建立转发会话。双方都要调一次，服务器才知道往哪儿发。
     * 返回 (套接字, 服务器地址)，套接字此后只用来和服务器收发。
     */
    fun open(
        selfId: String,
        peerId: String,
        timeoutMs: Int = 3_000,
    ): Pair<DatagramSocket, InetSocketAddress>? {
        val socket = runCatching { DatagramSocket() }.getOrNull() ?: return null
        return runCatching {
            val server = InetSocketAddress(InetAddress.getByName(RelayClient.HOST), RelayClient.PORT)
            socket.soTimeout = timeoutMs
            val hello = "DEMU1 turn $selfId $peerId ${RelayClient.TOKEN}\n".toByteArray()
            socket.send(DatagramPacket(hello, hello.size, server))
            val buffer = ByteArray(128)
            val begun = System.currentTimeMillis()
            while (System.currentTimeMillis() - begun < timeoutMs) {
                val packet = DatagramPacket(buffer, buffer.size)
                runCatching { socket.receive(packet) }.getOrElse { return@runCatching null }
                val text = String(packet.data, 0, packet.length).trim()
                if (text.startsWith("TURN OK")) {
                    socket.soTimeout = 0
                    return@runCatching socket to server
                }
                if (text.startsWith("ERR")) return@runCatching null
            }
            socket.close()
            null
        }.getOrElse {
            runCatching { socket.close() }
            null
        }
    }
}