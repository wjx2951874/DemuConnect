package com.handemu.connect.pairing

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress

/**
 * P2P 打洞探针（只探测，不承载业务数据）。
 *
 * 同时开多个 UDP socket（不同源端口）分别问中继自己的公网映射，把
 * “公网 ip:port + 本机网卡 ip:port” 一起当候选发给对方，双方同时打洞。
 * 多源端口是给端口受限 / 端口随机分配的 NAT 多几次中签机会。
 */
class P2pProbeSession(socketCount: Int = 3) : AutoCloseable {

    data class Result(val hit: String?, val receivedAny: Boolean, val tried: Int)

    private val sockets: List<DatagramSocket> = (0 until socketCount.coerceAtLeast(1)).map {
        runCatching { DatagramSocket() }.getOrNull()
    }.filterNotNull()

    /** 每个 socket 在服务器眼里长什么样，返回 "ip:port"。 */
    fun publicEndpoints(timeoutMs: Int = 2_500): List<String> {
        val payload = "DEMU1 probe\n".toByteArray()
        return sockets.mapNotNull { socket ->
            runCatching {
                socket.soTimeout = timeoutMs
                socket.send(
                    DatagramPacket(
                        payload, payload.size,
                        InetAddress.getByName(RelayClient.HOST), RelayClient.PORT,
                    ),
                )
                val buffer = ByteArray(256)
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val text = String(packet.data, 0, packet.length).trim()
                if (!text.startsWith("PROBE ")) null else text.removePrefix("PROBE ").trim()
            }.getOrNull()
        }
    }

    /**
     * 本机各网卡的 IPv4 地址，必须带上 socket 的真实本地端口，否则对端打不进来。
     */
    fun hostCandidates(): List<String> {
        val addresses = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }
                .filter { !it.startsWith("169.254.") }
                .distinct()
        }.getOrDefault(emptyList())
        return sockets.flatMap { socket ->
            addresses.map { "$it:${socket.localPort}" }
        }.distinct()
    }

    /**
     * 同时向对方候选发探针，收到对方探针立刻原地回包——
     * 两边任何一次“我发出去”都能打开自己的 NAT 映射。
     */
    fun punch(targets: List<String>, selfTag: String, rounds: Int = 30, gapMs: Long = 200): Result {
        val parsed = targets.mapNotNull { target ->
            val host = target.substringBeforeLast(':', "")
            val portText = target.substringAfterLast(':', "")
            val port = portText.toIntOrNull() ?: return@mapNotNull null
            if (host.isBlank() || port <= 0) null else host to port
        }
        if (parsed.isEmpty() || sockets.isEmpty()) return Result(null, false, 0)

        val payload = "DEMU1 punch $selfTag".toByteArray()
        val replyPayload = "DEMU1 punched $selfTag".toByteArray()
        val buffer = ByteArray(256)
        var receivedAny = false

        repeat(rounds) {
            parsed.forEach { (host, port) ->
                sockets.forEach { socket ->
                    runCatching {
                        socket.send(
                            DatagramPacket(payload, payload.size, InetAddress.getByName(host), port),
                        )
                    }
                }
            }
            val deadline = System.currentTimeMillis() + gapMs
            sockets.forEach { it.soTimeout = gapMs.toInt().coerceAtLeast(50) }
            while (System.currentTimeMillis() < deadline) {
                var gotSomething = false
                sockets.forEach { socket ->
                    val packet = DatagramPacket(buffer, buffer.size)
                    val got = runCatching { socket.receive(packet); true }.getOrDefault(false)
                    if (!got) return@forEach
                    gotSomething = true
                    receivedAny = true
                    val text = String(packet.data, 0, packet.length).trim()
                    when {
                        // 必须先判 punched：它同样以 "DEMU1 punch" 开头，顺序反了会永远判不出成功
                        text.startsWith("DEMU1 punched") ->
                            return Result("${packet.address?.hostAddress}:${packet.port}", true, parsed.size)
                        text.startsWith("DEMU1 punch") -> runCatching {
                            socket.send(
                                DatagramPacket(replyPayload, replyPayload.size, packet.address, packet.port),
                            )
                        }
                    }
                }
                if (!gotSomething) break
            }
            Thread.sleep(gapMs / 2)
        }
        return Result(null, receivedAny, parsed.size)
    }

    override fun close() {
        sockets.forEach { runCatching { it.close() } }
    }
}
