package com.handemu.connect.pairing

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.min

/**
 * 打洞成功后的 UDP 隧道：一条 UDP 通道上多路复用若干字节流。
 *
 * 为什么不是直接 TCP：IPv6 没有 NAT，但运营商与家用路由器还有状态防火墙，
 * 外面主动发起的 TCP 会被丢掉，只有「先发出去的那个方向」才被放行。
 * 所以必须沿用打洞打出来的这条 UDP 通道，在上面自己做可靠传输。
 *
 * 协议很朴素：每个通道独立序号 + 累积确认 + 超时重传，够用且好排查。
 */
class UdpTunnel(
    private val socket: DatagramSocket,
    private val remote: InetSocketAddress,
    /** 走服务器转发时，每个包前面加一个标记字节，服务器据此区分控制行。 */
    private val relayed: Boolean = false,
) {
    companion object {
        private const val CMD_PUSH = 1
        private const val CMD_FIN = 2
        private const val CMD_PING = 3
        private const val HEADER = 10
        private const val MSS = 1000
        private const val WINDOW = 256
        private const val RTO_MS = 220L
        private const val MAX_RETRY = 6
    }

    internal class Channel {
        val incoming = LinkedBlockingQueue<ByteArray>()
        val sendQueue = ConcurrentHashMap<Int, Segment>()
        val sendLock = Any()
        @Volatile var nextSeq = 0
        @Volatile var expected = 0
        val pending = sortedMapOf<Int, ByteArray>()
        @Volatile var closed = false
        @Volatile var finSent = false
        @Volatile var ackCounter = 0
    }

    internal class Segment(val bytes: ByteArray, val sentAt: Long, var tries: Int)

    private val channels = ConcurrentHashMap<Int, Channel>()

    /**
     * 在途字节上限（简单 AIMD）：一开始别把 256 段一次性灌进链路，
     * 香港那条路上灌满就是大面积丢包，重传风暴之后画面全是马赛克。
     */
    @Volatile private var inflightLimit = 24
    private val inflightBytes = AtomicInteger(0)
    private val running = AtomicBoolean(true)
    private val conv = AtomicInteger(0)
    @Volatile var lastReceive: Long = System.currentTimeMillis()
        private set

    /** 新通道建立时回调，让上层去读握手行。 */
    @Volatile var onNewChannel: ((Int) -> Unit)? = null

    init {
        startReader()
        startTimer()
    }

    /**
     * 是否还活着。
     * 只有正在承载链路的那条隧道才用 30 秒硬门槛；备用的隧道闲着没数据是正常的，
     * 以前一律 30 秒判死，结果刚打好的直连通道被自己掐掉，回头又要重新打洞。
     */
    fun isAlive(idleLimitMs: Long = 30_000): Boolean =
        running.get() && System.currentTimeMillis() - lastReceive < idleLimitMs

    /** 开一条逻辑字节流，返回伪装成 Socket 的句柄，现有代码不用改。 */
    internal fun openChannel(id: Int): TunnelSocket {
        val channel = channels.getOrPut(id) { Channel() }
        return TunnelSocket(this, id, channel)
    }

    private fun channelOf(id: Int): Channel? = channels[id]

    internal fun closeChannel(id: Int) {
        val channel = channels[id] ?: return
        channel.closed = true
    }

    fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { socket.close() }
        channels.values.forEach { it.closed = true }
    }

    private fun startReader() {
        thread(name = "udp-tunnel-reader", isDaemon = true) {
            val buffer = ByteArray(2048)
            while (running.get()) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    lastReceive = System.currentTimeMillis()
                    handle(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    if (!running.get()) return@thread
                }
            }
        }
    }

    private fun startTimer() {
        thread(name = "udp-tunnel-timer", isDaemon = true) {
            var lastPing = 0L
            while (running.get()) {
                Thread.sleep(RTO_MS / 2)
                val now = System.currentTimeMillis()
                // 心跳：NAT 映射一般几十秒就回收，空闲一秒发一个空包把它顶住，
                // 否则链路一闲，之后任何包都进不来，握手直接超时。
                if (now - lastPing > 1_000) {
                    lastPing = now
                    sendPing()
                }
                for ((id, channel) in channels) {
                    if (channel.closed) continue
                    val overdue = channel.sendQueue.entries.filter {
                        now - it.value.sentAt >= RTO_MS
                    }
                    for (entry in overdue) {
                        val segment = entry.value
                        if (segment.tries >= MAX_RETRY) {
                            // 对端长时间不认，直接判这条流死了
                            channel.closed = true
                            channel.incoming.offer(ByteArray(0))
                            break
                        }
                        if (segment.tries == 1) {
                            // 出现超时就把窗口砍半，别再继续加压
                            inflightLimit = (inflightLimit / 2).coerceAtLeast(8)
                        }
                        segment.tries++
                        send(id, entry.key, channel.expected, segment.bytes, CMD_PUSH)
                    }
                }
            }
        }
    }

    private fun handle(packet: DatagramPacket) {
        val data = packet.data
        if (packet.length < HEADER) return
        val cmd = data[0].toInt() and 0xFF
        val channelId = data[1].toInt() and 0xFF
        val seq = readInt(data, 2)
        val ack = readInt(data, 6)
        val payload = if (packet.length > HEADER) data.copyOfRange(HEADER, packet.length) else ByteArray(0)

        val channel = channels[channelId] ?: run {
            val created = getOrCreate(channelId)
            onNewChannel?.invoke(channelId)
            created
        }

        if (cmd == CMD_PING) {
            lastReceive = System.currentTimeMillis()
            return
        }

        if (cmd == CMD_FIN) {
            channel.closed = true
            channel.incoming.offer(ByteArray(0))
            return
        }

        // 对方已收下的部分出队
        channel.sendQueue.keys.filter { it < ack }.forEach { seq ->
            channel.sendQueue.remove(seq)?.let { inflightBytes.addAndGet(-(it.bytes.size + HEADER)) }
        }
        if (inflightLimit < 96) inflightLimit += 1

        // 纯确认包（seq=-1）到此为止：绝不能再回一个确认，否则两边会互相确认到天荒地老。
        if (seq < 0) return

        synchronized(channel) {
            when {
                seq == channel.expected -> {
                    if (payload.isNotEmpty()) channel.incoming.offer(payload)
                    channel.expected = seq + 1
                    while (true) {
                        val next = channel.pending.remove(channel.expected) ?: break
                        if (next.isNotEmpty()) channel.incoming.offer(next)
                        channel.expected += 1
                    }
                }
                seq > channel.expected -> if (channel.pending.size < WINDOW) channel.pending[seq] = payload
                else -> Unit // 重复包，忽略
            }
        }

        // 回执：隔一个包回一次就够了，每包都回会让反向流量翻倍。
        channel.ackCounter += 1
        if (channel.ackCounter % 2 == 0 || payload.isEmpty()) sendAck(channelId, channel)
    }

    private fun getOrCreate(id: Int): Channel = channels.getOrPut(id) { Channel() }

    private fun sendPing() {
        val offset = if (relayed) 1 else 0
        val packet = ByteArray(offset + HEADER)
        if (relayed) packet[0] = 0x02
        packet[offset] = CMD_PING.toByte()
        writeInt(packet, offset + 6, 0)
        runCatching { socket.send(DatagramPacket(packet, packet.size, remote.address, remote.port)) }
    }

    private fun sendAck(channelId: Int, channel: Channel) {
        val offset = if (relayed) 1 else 0
        val header = ByteArray(offset + HEADER)
        if (relayed) header[0] = 0x02
        header[offset] = CMD_PUSH.toByte()
        header[offset + 1] = channelId.toByte()
        writeInt(header, offset + 2, -1) // seq=-1 表示纯确认
        writeInt(header, offset + 6, channel.expected)
        runCatching { socket.send(DatagramPacket(header, header.size, remote.address, remote.port)) }
    }

    private fun send(channelId: Int, seq: Int, ack: Int, payload: ByteArray, cmd: Int) {
        val offset = if (relayed) 1 else 0
        val packet = ByteArray(offset + HEADER + payload.size)
        if (relayed) packet[0] = 0x02
        packet[offset] = cmd.toByte()
        packet[offset + 1] = channelId.toByte()
        writeInt(packet, offset + 2, seq)
        writeInt(packet, offset + 6, ack)
        payload.copyInto(packet, offset + HEADER)
        runCatching { socket.send(DatagramPacket(packet, packet.size, remote.address, remote.port)) }
    }

    internal fun writeChannel(id: Int, channel: Channel, bytes: ByteArray, offset: Int, length: Int) {
        var cursor = offset
        val end = offset + length
        while (cursor < end) {
            if (channel.closed) throw IOException("通道已关闭")
            val size = min(MSS, end - cursor)
            val payload = bytes.copyOfRange(cursor, cursor + size)
            // 在途太多就先等一会儿，让确认回来再继续，别把链路灌爆。
            var waited = 0
            while (inflightBytes.get() > inflightLimit * MSS && !channel.closed) {
                Thread.sleep(2)
                if (++waited > 1_500) break
            }
            val seq = synchronized(channel.sendLock) { channel.nextSeq++ }
            channel.sendQueue[seq] = Segment(payload, System.currentTimeMillis(), 0)
            inflightBytes.addAndGet(size + HEADER)
            send(id, seq, channel.expected, payload, CMD_PUSH)
            cursor += size
        }
    }

    internal fun readChannel(channel: Channel, buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        val chunk = if (timeoutMs > 0) {
            val item = channel.incoming.poll(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
                ?: throw SocketTimeoutException("UDP 隧道读取超时")
            item
        } else {
            channel.incoming.take()
        }
        if (chunk.isEmpty() && channel.closed) return -1
        val size = min(length, chunk.size)
        chunk.copyInto(buffer, offset, 0, size)
        if (size < chunk.size) {
            // 理论上一包一读，不会走到这里；保守起见把剩余塞回去
            channel.incoming.offer(chunk.copyOfRange(size, chunk.size))
        }
        return size
    }

    internal fun closeChannelWithFin(id: Int, channel: Channel) {
        if (channel.finSent) return
        channel.finSent = true
        send(id, -1, channel.expected, ByteArray(0), CMD_FIN)
        channel.closed = true
    }

    internal fun markClosed(channel: Channel) {
        channel.closed = true
    }

    internal fun isChannelClosed(channel: Channel): Boolean = channel.closed

    private fun readInt(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)

    private fun writeInt(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value ushr 24).toByte()
        data[offset + 1] = (value ushr 16).toByte()
        data[offset + 2] = (value ushr 8).toByte()
        data[offset + 3] = value.toByte()
    }

    /** 让现有基于 Socket 的代码直接跑在这条通道上。 */
    internal class TunnelSocket(
        private val tunnel: UdpTunnel,
        private val channelId: Int,
        private val channel: UdpTunnel.Channel,
    ) : Socket() {
        @Volatile private var timeout = 0
        private val closedFlag = AtomicBoolean(false)
        private val input by lazy { TunnelInput(this, tunnel, channel) }
        private val output by lazy { TunnelOutput(this, tunnel, channelId, channel) }

        override fun getInputStream(): InputStream = input

        override fun getOutputStream(): OutputStream = output

        override fun close() {
            if (!closedFlag.compareAndSet(false, true)) return
            tunnel.closeChannelWithFin(channelId, channel)
            runCatching { tunnel.closeChannel(channelId) }
        }

        override fun isClosed(): Boolean = closedFlag.get() || tunnel.isChannelClosed(channel)

        override fun setSoTimeout(value: Int) {
            timeout = value
        }

        override fun getSoTimeout(): Int = timeout

        override fun setTcpNoDelay(on: Boolean) = Unit

        override fun setKeepAlive(on: Boolean) = Unit

        override fun setSendBufferSize(size: Int) = Unit

        override fun setReceiveBufferSize(size: Int) = Unit

        override fun getInetAddress(): InetAddress = tunnel.remoteAddress()

        override fun getPort(): Int = tunnel.remotePort()

        override fun toString(): String = "TunnelSocket(ch=$channelId)"
    }

    internal fun remoteAddress(): InetAddress = remote.address

    internal fun remotePort(): Int = remote.port

    private class TunnelInput(
        private val socket: UdpTunnel.TunnelSocket,
        private val tunnel: UdpTunnel,
        private val channel: UdpTunnel.Channel,
    ) : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            tunnel.readChannel(channel, buffer, offset, length, socket.soTimeout)

        override fun available(): Int = if (channel.incoming.isEmpty()) 0 else 1
    }

    private class TunnelOutput(
        private val socket: UdpTunnel.TunnelSocket,
        private val tunnel: UdpTunnel,
        private val channelId: Int,
        private val channel: UdpTunnel.Channel,
    ) : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            tunnel.writeChannel(channelId, channel, buffer, offset, length)
        }

        override fun flush() = Unit
    }
}