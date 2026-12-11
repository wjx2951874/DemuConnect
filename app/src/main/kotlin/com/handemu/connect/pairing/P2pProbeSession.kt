package com.handemu.connect.pairing

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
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

    /** 打通之后把这条 socket 交给隧道，别在 close() 里关掉。 */
    private var winner: DatagramSocket? = null
    private var winnerRemote: InetSocketAddress? = null
    private var handedOff = false

    fun takeTunnel(): Pair<DatagramSocket, InetSocketAddress>? {
        val socket = winner ?: return null
        val remote = winnerRemote ?: return null
        handedOff = true
        return socket to remote
    }

    private val sockets: List<DatagramSocket> = (0 until socketCount.coerceAtLeast(1)).map {
        runCatching { DatagramSocket() }.getOrNull()
    }.filterNotNull()

    /**
     * IPv6 必须单独开一条 socket：上面那些是 IPv4 的，发不到 v6 地址上。
     * 之前把 v4 socket 的端口当成 v6 候选发出去，对方朝公网 IPv6 打过来必然石沉大海。
     */
    private val v6Sockets: List<DatagramSocket> = if (NetAddresses.globalIPv6().isEmpty()) {
        emptyList()
    } else {
        runCatching {
            listOf(DatagramSocket(0, InetAddress.getByName("::")))
        }.getOrDefault(emptyList())
    }

    private fun allSockets(): List<DatagramSocket> = sockets + v6Sockets

    /** 每个 socket 在服务器眼里长什么样，返回 "ip:port"。 */
    fun publicEndpoints(timeoutMs: Int = 2_500): List<String> {
        val payload = "DEMU1 probe\n".toByteArray()
        return sockets.mapNotNull { socket ->
            runCatching {
                socket.soTimeout = timeoutMs
                val ep = RelayEndpoints.active
                socket.send(
                    DatagramPacket(
                        payload, payload.size,
                        InetAddress.getByName(ep.host), ep.port,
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
        // 只用真实局域网地址：Tailscale 的 100.64/10 与 fe80 链路本地地址对别的机器毫无意义。
        val addresses = NetAddresses.lanIPv4()
        return sockets.flatMap { socket ->
            addresses.map { "$it:${socket.localPort}" }
        }.distinct()
    }

    /** 公网 IPv6 候选：两端都有的话基本等于直连，不用打洞。 */
    fun v6Candidates(): List<String> =
        v6Sockets.flatMap { socket -> NetAddresses.globalIPv6().map { "[$it]:${socket.localPort}" } }.distinct()

    /**
     * 同时向对方候选发探针，收到对方探针立刻原地回包——
     * 两边任何一次“我发出去”都能打开自己的 NAT 映射。
     */
    fun punch(targets: List<String>, selfTag: String, rounds: Int = 24, gapMs: Long = 260): Result {
        val parsed = targets.mapNotNull { target ->
            val host = target.substringBeforeLast(':', "").trim('[', ']')
            val portText = target.substringAfterLast(':', "")
            val port = portText.toIntOrNull() ?: return@mapNotNull null
            if (host.isBlank() || port <= 0) null else host to port
        }
        val pool = allSockets()
        if (parsed.isEmpty() || pool.isEmpty()) return Result(null, false, 0)

        val payload = "DEMU1 punch $selfTag".toByteArray()
        val replyPayload = "DEMU1 punched $selfTag".toByteArray()
        val buffer = ByteArray(256)
        var receivedAny = false

        repeat(rounds) {
            parsed.forEach { (host, port) ->
                pool.forEach { socket ->
                    runCatching {
                        socket.send(
                            DatagramPacket(payload, payload.size, InetAddress.getByName(host), port),
                        )
                    }
                }
            }
            val deadline = System.currentTimeMillis() + gapMs
            // 每个 socket 只等很短一下就轮询下一个：之前按整段时间阻塞在第一个 socket 上，
            // 回包落在别的端口时会被整整一轮漏掉。
            pool.forEach { it.soTimeout = 30 }
            while (System.currentTimeMillis() < deadline) {
                var gotSomething = false
                pool.forEach { socket ->
                    val packet = DatagramPacket(buffer, buffer.size)
                    val got = runCatching { socket.receive(packet); true }.getOrDefault(false)
                    if (!got) return@forEach
                    gotSomething = true
                    receivedAny = true
                    val text = String(packet.data, 0, packet.length).trim()
                    when {
                        // 必须先判 punched：它同样以 "DEMU1 punch" 开头，顺序反了会永远判不出成功
                        text.startsWith("DEMU1 punched") -> {
                            winner = socket
                            winnerRemote = InetSocketAddress(packet.address, packet.port)
                            return Result("${packet.address?.hostAddress}:${packet.port}", true, parsed.size)
                        }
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
        allSockets().forEach { socket ->
            // 被隧道接管的那条要继续用，不能关
            if (handedOff && socket === winner) return@forEach
            runCatching { socket.close() }
        }
    }
}
