package core

import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class PeerView(
    val id: String,
    val name: String,
    val online: Boolean,
    val battery: Int = -1,
    val charging: Boolean = false,
    val ip: String = "",
    val link: String = "局域网",
    val model: String = "",
)

/** 单条链路：一个 socket + 一行一条 JSON。收发都加锁，避免心跳与业务消息交叉写坏报文。 */
class LinkSession(
    val peerId: String,
    private val socket: Socket,
    private val onMessage: (LinkSession, JSONObject) -> Unit,
    private val onClose: (LinkSession) -> Unit,
    reader: BufferedReader? = null,
    writer: BufferedWriter? = null,
) {
    private val reader: BufferedReader = reader ?: BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
    private val writer: BufferedWriter = writer ?: BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
    private val sendLock = Any()

    @Volatile
    var alive = true
        private set

    fun send(json: JSONObject): Boolean = synchronized(sendLock) {
        if (!alive) return false
        runCatching {
            writer.write(json.toString())
            writer.write("\n")
            writer.flush()
        }.isSuccess.also { if (!it) close() }
    }

    fun start() {
        thread(isDaemon = true, name = "link-$peerId") {
            try {
                while (alive) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val json = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    onMessage(this, json)
                }
            } catch (_: Exception) {
                // 断链按关闭处理
            } finally {
                close()
            }
        }
    }

    fun close() {
        if (!alive) return
        alive = false
        runCatching { socket.close() }
        onClose(this)
    }
}

/**
 * 桌面端引擎：发现、配对、链路、设备信息、剪贴板。
 * 线程模型很朴素——每台设备一条读线程，写操作加锁；心跳用单线程调度器。
 */
class Engine(val store: Store, private val onChange: () -> Unit) {

    companion object {
        const val PROTOCOL = "demu-pair-v1"
        const val DISCOVERY_PORT = 47821
    }

    private val scheduler = Executors.newScheduledThreadPool(2) { r -> Thread(r, "demu-tick").apply { isDaemon = true } }

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var discoverySocket: DatagramSocket? = null
    @Volatile private var localPort: Int = 0

    private val links = ConcurrentHashMap<String, LinkSession>()
    private val discovered = ConcurrentHashMap<String, DiscoveredPeer>()

    /** 监听端口，自测与调试用。 */
    val port: Int get() = localPort

    @Volatile var peers: List<PeerView> = emptyList()
        private set
    @Volatile var nearby: List<DiscoveredPeer> = emptyList()
        private set

    // 配对状态
    @Volatile var pairCode: String = ""
    @Volatile var pairPeerName: String = ""
    @Volatile var pairPeerId: String = ""
    @Volatile var pairError: String = ""
    @Volatile var pairing: Boolean = false
        private set
    private var pairSession: PairSession? = null

    @Volatile var autoAccept: Boolean = true
    @Volatile var clipboardSync: Boolean = true

    var onClipboardReceived: ((String) -> Unit)? = null
    var onPairCodeChanged: (() -> Unit)? = null

    fun start() {
        runCatching { startServer() }
        runCatching { startDiscovery() }
        scheduler.scheduleWithFixedDelay({ tick() }, 3, 3, TimeUnit.SECONDS)
        refreshPeers()
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        runCatching { discoverySocket?.close() }
        links.values.toList().forEach { it.close() }
        scheduler.shutdownNow()
    }

    // ---------------- 服务端 ----------------

    private fun startServer() {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(0))
        serverSocket = server
        localPort = server.localPort
        thread(isDaemon = true, name = "demu-accept") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { handleIncoming(socket) }
            }
        }
    }

    /** 入站连接的第一行决定它是配对请求还是链路握手。 */
    private fun handleIncoming(socket: Socket) {
        runCatching {
            socket.soTimeout = 30_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            val first = reader.readLine()
            if (first == null) {
                socket.close()
                return
            }
            val message = JSONObject(first)
            when (message.optString("type")) {
                "PAIR_REQ" -> acceptPairing(socket, reader, writer, message)
                "LINK_HELLO" -> acceptLink(socket, reader, writer, message)
                else -> socket.close()
            }
        }.onFailure { runCatching { socket.close() } }
    }

    private fun acceptPairing(socket: Socket, reader: BufferedReader, writer: BufferedWriter, request: JSONObject) {
        if (pairing) { socket.close(); return }
        val peerId = request.getString("id")
        val peerName = request.optString("name", "Android 设备")
        val peerPublic = request.getString("pub")
        val peerEphemeral = request.getString("epub")
        val nonceA = request.getString("nonce")
        val peerPort = if (socket.inetAddress is Inet6Address) request.optInt("port6", request.optInt("port")) else request.optInt("port")

        val ephemeral = Crypto.newKeyPair()
        val nonceB = Crypto.randomNonce()
        val secret = Crypto.sharedSecret(ephemeral.private, Crypto.decodePublic(peerEphemeral))
        val code = Crypto.pairingCode(secret, nonceA, nonceB)
        val peer = PairedPeer(
            id = peerId,
            name = peerName,
            publicKey = Crypto.normalizePublic(peerPublic),
            lastIp = socket.inetAddress?.hostAddress ?: "",
            lastPort = peerPort,
            node = request.optString("node"),
        )

        writer.write(
            JSONObject()
                .put("type", "PAIR_RESP")
                .put("protocol", PROTOCOL)
                .put("id", store.id)
                .put("name", store.name)
                .put("pub", store.publicKey)
                .put("epub", Crypto.encodePublic(ephemeral.public))
                .put("nonce", nonceB)
                .toString() + "\n",
        )
        writer.flush()

        pairSession = PairSession(socket, reader, writer, secret, peer, code)
        pairCode = code
        pairPeerName = peerName
        pairPeerId = peerId
        pairing = true
        onPairCodeChanged?.invoke()
        onChange()
    }

    private fun acceptLink(socket: Socket, reader: BufferedReader, writer: BufferedWriter, hello: JSONObject) {
        val peerId = hello.optString("id")
        val pub = hello.optString("pub")
        val stored = store.peer(peerId)
        // 必须 id 与公钥同时命中已配对记录，否则任何人都能冒充
        if (stored == null || Crypto.normalizePublic(pub) != stored.publicKey) error("未配对设备")
        val nonceA = hello.optString("nonce")
        val nonceB = Crypto.randomNonce()
        writer.write(JSONObject().put("type", "LINK_CHALLENGE").put("nonce", nonceB).toString() + "\n")
        writer.flush()

        val authLine = reader.readLine() ?: error("认证无响应")
        val auth = JSONObject(authLine)
        if (auth.optString("type") != "LINK_AUTH") error("认证类型无效")
        if (!Crypto.verify(Crypto.decodePublic(stored.publicKey), "link:$nonceA:$nonceB", auth.optString("proof"))) {
            error("签名校验失败")
        }
        writer.write(
            JSONObject()
                .put("type", "LINK_OK")
                .put("proof", Crypto.sign(store.privateKey, "link-ok:$nonceA:$nonceB"))
                .toString() + "\n",
        )
        writer.flush()

        adoption(socket, reader, writer, stored)
    }

    /** 链路建立后接管这条 socket（握手阶段用的 reader/writer 直接复用，不重建）。 */
    private fun adoption(socket: Socket, reader: BufferedReader, writer: BufferedWriter, peer: PairedPeer) {
        // 注意顺序：先登记到 links，再启动读线程。
        // 反过来会丢握手后立刻到达的第一批消息（Node 版踩过这个坑）。
        val session = LinkSession(peer.id, socket, { s, m -> onLinkMessage(s, m) }, { s ->
            links.remove(s.peerId, s)
            refreshPeers()
        }, reader, writer)
        links[peer.id] = session
        refreshPeers()
        session.start()
        session.send(JSONObject().put("type", "INFO_REQ"))
    }

    // ---------------- 客户端 ----------------

    fun pairWith(peer: DiscoveredPeer) {
        pairError = ""
        thread(isDaemon = true, name = "demu-pair") {
            runCatching {
                val socket = Socket()
                socket.connect(InetSocketAddress(peer.ip, peer.port), 6_000)
                socket.soTimeout = 60_000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
                val ephemeral = Crypto.newKeyPair()
                val nonceA = Crypto.randomNonce()

                writer.write(
                    JSONObject()
                        .put("type", "PAIR_REQ")
                        .put("protocol", PROTOCOL)
                        .put("id", store.id)
                        .put("name", store.name)
                        .put("pub", store.publicKey)
                        .put("epub", Crypto.encodePublic(ephemeral.public))
                        .put("nonce", nonceA)
                        .put("port", localPort)
                        .put("port6", 0)
                        .put("node", "")
                        .toString() + "\n",
                )
                writer.flush()

                val response = JSONObject(reader.readLine() ?: error("对方未响应"))
                if (response.optString("type") != "PAIR_RESP") error("配对响应无效")
                val nonceB = response.getString("nonce")
                val secret = Crypto.sharedSecret(ephemeral.private, Crypto.decodePublic(response.getString("epub")))
                val code = Crypto.pairingCode(secret, nonceA, nonceB)
                val stored = PairedPeer(
                    id = response.optString("id", peer.id),
                    name = response.optString("name", peer.name),
                    publicKey = Crypto.normalizePublic(response.getString("pub")),
                    lastIp = peer.ip,
                    lastPort = peer.port,
                    node = "",
                )
                pairSession = PairSession(socket, reader, writer, secret, stored, code)
                pairCode = code
                pairPeerName = stored.name
                pairPeerId = stored.id
                pairing = true
                onPairCodeChanged?.invoke()
                onChange()
            }.onFailure {
                pairError = it.message ?: "配对失败"
                onChange()
            }
        }
    }

    /** 用户点「完成」：双方各发一次带 HMAC 的确认，都验过才落盘。 */
    fun confirmPairing() {
        val session = pairSession ?: return
        thread(isDaemon = true, name = "demu-pair-confirm") {
            runCatching {
                session.sendConfirm()
                val line = session.reader.readLine() ?: error("对方未确认")
                val message = JSONObject(line)
                if (message.optString("type") != "PAIR_CONFIRM") error("确认消息无效")
                if (!Crypto.verifyHmac(session.secret, "confirm:${session.code}", message.getString("mac"))) {
                    error("确认码校验失败")
                }
                store.upsert(session.peer)
                // 配对用的通道已双向认证，直接升级成链路，不等下一轮广播
                adoption(session.socket, session.reader, session.writer, session.peer)
                pairSession = null
                pairing = false
                pairCode = ""
                refreshPeers()
            }.onFailure {
                pairError = it.message ?: "确认失败"
                pairing = false
                runCatching { session.socket.close() }
                pairSession = null
                onChange()
            }
        }
    }

    fun cancelPairing() {
        runCatching { pairSession?.socket?.close() }
        pairSession = null
        pairing = false
        pairCode = ""
        onChange()
    }

    fun connect(peerId: String) {
        val stored = store.peer(peerId) ?: return
        if (stored.lastIp.isBlank() || stored.lastPort <= 0) return
        thread(isDaemon = true, name = "demu-dial") {
            runCatching {
                val socket = Socket()
                socket.connect(InetSocketAddress(stored.lastIp, stored.lastPort), 5_000)
                socket.soTimeout = 8_000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
                val nonceA = Crypto.randomNonce()
                writer.write(
                    JSONObject()
                        .put("type", "LINK_HELLO")
                        .put("protocol", PROTOCOL)
                        .put("id", store.id)
                        .put("name", store.name)
                        .put("pub", store.publicKey)
                        .put("nonce", nonceA)
                        .put("port", localPort)
                        .put("port6", 0)
                        .put("node", "")
                        .toString() + "\n",
                )
                writer.flush()
                val challenge = JSONObject(reader.readLine() ?: error("无响应"))
                if (challenge.optString("type") != "LINK_CHALLENGE") error("挑战无效")
                val nonceB = challenge.getString("nonce")
                writer.write(
                    JSONObject()
                        .put("type", "LINK_AUTH")
                        .put("proof", Crypto.sign(store.privateKey, "link:$nonceA:$nonceB"))
                        .toString() + "\n",
                )
                writer.flush()
                val ok = JSONObject(reader.readLine() ?: error("无确认"))
                if (ok.optString("type") != "LINK_OK") error(ok.optString("message", "被拒绝"))
                if (!Crypto.verify(Crypto.decodePublic(stored.publicKey), "link-ok:$nonceA:$nonceB", ok.getString("proof"))) {
                    error("对方身份校验失败")
                }
                socket.soTimeout = 0
                adoption(socket, reader, writer, stored)
            }.onFailure {
                onChange()
            }
        }
    }

    // ---------------- 链路消息 ----------------

    private fun onLinkMessage(session: LinkSession, message: JSONObject) {
        when (message.optString("type")) {
            "PING" -> session.send(JSONObject().put("type", "PONG"))
            "INFO_REQ" -> session.send(infoPayload())
            "INFO_RES" -> {
                val peer = store.peer(session.peerId) ?: return
                store.upsert(
                    peer.copy(
                        name = message.optString("model", peer.name),
                        lastIp = message.optString("ip", peer.lastIp),
                    ),
                )
                infoCache[session.peerId] = message
                refreshPeers()
            }
            "CLIPBOARD_SET" -> {
                val text = message.optString("text")
                if (clipboardSync && text.isNotEmpty()) onClipboardReceived?.invoke(text)
            }
        }
    }

    private val infoCache = ConcurrentHashMap<String, JSONObject>()

    private fun infoPayload(): JSONObject = JSONObject()
        .put("type", "INFO_RES")
        .put("battery", -1)
        .put("charging", false)
        .put("network", "有线")
        .put("ip", localAddress())
        .put("port", localPort)
        .put("ip6", "")
        .put("port6", 0)
        .put("model", store.name)
        .put("deviceModel", "Windows PC")
        .put("brand", "Windows")
        .put("sdk", 0)

    fun sendClipboard(text: String) {
        links.values.forEach { it.send(JSONObject().put("type", "CLIPBOARD_SET").put("text", text).put("sentAt", System.currentTimeMillis())) }
    }

    private fun localAddress(): String = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<java.net.Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress ?: ""
    }.getOrDefault("")

    // ---------------- 发现 ----------------

    private fun startDiscovery() {
        val socket = DatagramSocket(null)
        socket.reuseAddress = true
        socket.broadcast = true
        socket.bind(InetSocketAddress(DISCOVERY_PORT))
        discoverySocket = socket

        thread(isDaemon = true, name = "demu-discovery-rx") {
            val buffer = ByteArray(4096)
            while (!socket.isClosed) {
                runCatching {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val json = JSONObject(text)
                    if (json.optString("type") != "identity") return@runCatching
                    if (json.optString("protocol") != PROTOCOL) return@runCatching
                    val id = json.optString("id")
                    if (id == store.id) return@runCatching
                    val peer = DiscoveredPeer(
                        id = id,
                        name = json.optString("name", "Android 设备"),
                        publicKey = json.optString("pub"),
                        ip = packet.address.hostAddress ?: "",
                        port = json.optInt("port"),
                        port6 = json.optInt("port6"),
                    )
                    discovered[id] = peer
                    // 已配对但还没链路的，顺手连一下
                    if (!links.containsKey(id)) runCatching { connect(id) }
                    refreshNearby()
                }
            }
        }

        scheduler.scheduleWithFixedDelay({
            runCatching {
                val payload = JSONObject()
                    .put("type", "identity")
                    .put("protocol", PROTOCOL)
                    .put("id", store.id)
                    .put("name", store.name)
                    .put("pub", store.publicKey)
                    .put("port", localPort)
                    .put("port6", 0)
                    .put("ip6", "")
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                broadcastAddresses().forEach { address ->
                    runCatching {
                        socket.send(DatagramPacket(payload, payload.size, address, DISCOVERY_PORT))
                    }
                }
            }
        }, 0, 2, TimeUnit.SECONDS)
    }

    private fun broadcastAddresses(): List<InetAddress> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { it.interfaceAddresses }
            .mapNotNull { it.broadcast }
            .filter { !it.hostAddress.startsWith("100.") }
    }.getOrDefault(emptyList())

    // ---------------- 心跳与快照 ----------------

    private var ticks = 0

    private fun tick() {
        ticks++
        links.values.forEach { session ->
            session.send(JSONObject().put("type", "PING"))
            if (ticks % 5 == 0) session.send(JSONObject().put("type", "INFO_REQ"))
        }
        refreshPeers()
    }

    private fun refreshPeers() {
        peers = store.peers().map { peer ->
            val session = links[peer.id]
            val info = infoCache[peer.id]
            PeerView(
                id = peer.id,
                name = peer.name,
                online = session?.alive == true,
                battery = info?.optInt("battery", -1) ?: -1,
                charging = info?.optBoolean("charging", false) ?: false,
                ip = info?.optString("ip").orEmpty().ifBlank { peer.lastIp },
                link = if (session != null) "局域网" else "离线",
                model = info?.optString("deviceModel").orEmpty(),
            )
        }
        onChange()
    }

    private fun refreshNearby() {
        nearby = discovered.values.sortedBy { it.name }
        onChange()
    }

    fun forgetPeer(peerId: String) {
        links[peerId]?.close()
        store.remove(peerId)
        refreshPeers()
    }
}

class PairSession(
    val socket: Socket,
    val reader: BufferedReader,
    val writer: BufferedWriter,
    val secret: ByteArray,
    val peer: PairedPeer,
    val code: String,
) {
    fun sendConfirm() = synchronized(writer) {
        writer.write(JSONObject().put("type", "PAIR_CONFIRM").put("mac", Crypto.hmac(secret, "confirm:$code")).toString() + "\n")
        writer.flush()
    }
}