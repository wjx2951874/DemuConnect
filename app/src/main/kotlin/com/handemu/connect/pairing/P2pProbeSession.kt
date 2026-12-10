package com.handemu.connect.pairing

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress

/**
 * P2P 打洞探针（第一步只探测，不承载业务数据）。
 *
 * 复用中继服务器上的极简 STUN（同一端口 UDP）：先问出自己的公网映射，
 * 再把自己的 host 候选与公网端点通过链路发给对方，双方同时向对方候选打洞。
 * 打通就说明两台设备的 NAT 组合允许直连；打不通基本是对称 NAT 或运营商级 NAT。
 */
class P2pProbeSession : AutoCloseable {
    private val socket = DatagramSocket()

    /** 问中继要“它看到的我的公网地址”，返回 "ip:port"。 */
    fun publicEndpoint(timeoutMs: Int = 3_000): String? {
        return runCatching {
            socket.soTimeout = timeoutMs
            val payload = "DEMU1 probe\n".toByteArray()
            socket.send(
                DatagramPacket(payload, payload.size, InetAddress.getByName(RelayClient.HOST), RelayClient.PORT),
            )
            val buffer = ByteArray(256)
            val packet = DatagramPacket(buffer, buffer.size)
            socket.receive(packet)
            val text = String(packet.data, 0, packet.length).trim()
            if (!text.startsWith("PROBE ")) null else text.removePrefix("PROBE ").trim()
        }.getOrNull()
    }

    /** 本机所有 IPv4 内网地址，作为第一优先级候选。 */
    fun hostCandidates(): List<String> = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .filter { !it.startsWith("169.254.") }
            .distinct()
    }.getOrDefault(emptyList())

    /**
     * 同时向对方候选发探针，收到对方探针也立刻回包——
     * 这样两边任一次的“我发出去”都能打开自己的 NAT 映射。
     * 返回打通的对端地址，失败返回 null。
     */
    fun punch(targets: List<String>, selfTag: String, rounds: Int = 30, gapMs: Long = 200): String? {
        val payload = "DEMU1 punch $selfTag".toByteArray()
        val replyPayload = "DEMU1 punched $selfTag".toByteArray()
        val buffer = ByteArray(256)
        repeat(rounds) {
            targets.forEach { target ->
                val host = target.substringBeforeLast(':', "")
                val port = target.substringAfterLast(':', "").toIntOrNull() ?: return@forEach
                if (host.isBlank() || port <= 0) return@forEach
                runCatching {
                    socket.send(DatagramPacket(payload, payload.size, InetAddress.getByName(host), port))
                }
            }
            socket.soTimeout = gapMs.toInt().coerceAtLeast(50)
            val deadline = System.currentTimeMillis() + gapMs
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                val got = runCatching { socket.receive(packet); true }.getOrDefault(false)
                if (!got) break
                val text = String(packet.data, 0, packet.length).trim()
                when {
                    text.startsWith("DEMU1 punch") -> runCatching {
                        socket.send(DatagramPacket(replyPayload, replyPayload.size, packet.address, packet.port))
                    }
                    text.startsWith("DEMU1 punched") ->
                        return "${packet.address?.hostAddress}:${packet.port}"
                }
            }
            Thread.sleep(gapMs)
        }
        return null
    }

    override fun close() {
        runCatching { socket.close() }
    }
}