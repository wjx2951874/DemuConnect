package core

import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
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
    /** 直连（USB/局域网/iroh）没通，但账号通道最近还活着：能收通知、能尝试唤醒连接。 */
    val accountOnline: Boolean = false,
    /** 最后一次账号活动时间，0 表示没有。 */
    val accountSeenAt: Long = 0L,
    val battery: Int = -1,
    val charging: Boolean = false,
    val ip: String = "",
    val link: String = "局域网",
    val model: String = "",
    /** local=本机配对过；account=从账号同步来的 */
    val source: String = "local",
)

/**
 * 一条链路 = 一对字节流 + 一个关闭动作。
 * 这样 TCP 与 iroh 通道走同一套 JSON 协议，业务代码不用分叉。
 */
class LinkSession(
    val peerId: String,
    private val reader: BufferedReader,
    private val writer: BufferedWriter,
    private val closer: () -> Unit,
    @Volatile var kind: String = "局域网",
    private val onMessage: (LinkSession, JSONObject) -> Unit,
    private val onClose: (LinkSession) -> Unit,
) {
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
        runCatching { closer() }
        onClose(this)
    }
}

/**
 * 桌面端引擎：局域网发现、配对、链路（局域网 TCP + iroh）、设备信息、剪贴板。
 * 优先级：局域网 TCP 最快；跨网或直连不通时走 iroh。
 */
class Engine(val store: Store, private val onChange: () -> Unit) {

    /**
     * 账号通道活跃时间查询，由界面层接到 [NoticeCenter.lastSeenAt]。
     * 手机和电脑可能不在同一网络、iroh 也没打通，但账号消息仍在流转 ——
     * 这时设备不该被判成"死了"，只是"只能靠账号同步"。
     */
    @Volatile
    var accountSeenAt: (String) -> Long = { 0L }

    /**
     * 最近一次拨号的分步结论：USB / 局域网 / iroh 各自卡在哪。
     * 只显示"离线"等于什么都没说，用户没法判断是手机没开、网络不同段、还是中转不通。
     */
    val dialReport = ConcurrentHashMap<String, String>()

    /** 数据流（屏幕视频/文件）每条路的失败原因，和 [dialReport] 分开记。 */
    val dataReport = ConcurrentHashMap<String, String>()

    /**
     * 中继在线状态，给设置页和诊断用。
     * 空串表示还没连上；"在线 122.51.16.195:8443" 表示已经在服务器上登记。
     */
    @Volatile
    var relayState: String = ""

    @Volatile
    private var relayPresence: Relay.Presence? = null

    companion object {
        const val PROTOCOL = "demu-pair-v1"
        const val DISCOVERY_PORT = 47821
        /** 账号通道多久内有动静仍算"手机醒着"（只是 P2P 没握上手）。 */
        const val ACCOUNT_AWAKE_MS = 20 * 60 * 1000L
    }

    private val scheduler = Executors.newScheduledThreadPool(2) { r -> Thread(r, "demu-tick").apply { isDaemon = true } }

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var discoverySocket: DatagramSocket? = null
    @Volatile private var localPort: Int = 0

    /** 监听端口，自测与调试用。 */
    val port: Int get() = localPort

    private val links = ConcurrentHashMap<String, LinkSession>()
    /** 对端数据端口：屏幕/文件这类裸数据流要另开一条 TCP 回到对方监听端口。 */
    private val linkAddr = ConcurrentHashMap<String, InetSocketAddress>()

    /** 哪台设备当前挂在哪条 iroh 连接上——跨网开画面/文件流要靠它。 */
    private val irohHandles = ConcurrentHashMap<String, Long>()

    /** 数据流认领器：收到 SCREEN_DATA_CONNECT / FILE_* 这类首行 JSON 时交给业务侧。 */
    @Volatile
    var dataStreamHandler: ((Socket, JSONObject) -> Boolean)? = null

    /** 文件传输：控制面走这条链路，数据面另开裸流，能直连就直连，不经服务器。 */
    val files: FileTransferCenter by lazy {
        FileTransferCenter(
            store = store,
            sendControl = { peerId, json -> sendToPeer(peerId, json) },
            openStream = { peerId, handshake -> openDataStream(peerId, handshake) },
            onChange = onChange,
        )
    }

    /** 链路消息拦截器：屏幕会话用它收 SCREEN_READY / SCREEN_STOP 这类专属消息。 */
    @Volatile
    var messageTap: ((String, JSONObject) -> Boolean)? = null

    /** 给指定设备发一条 JSON；设备不在线返回 false。 */
    fun sendToPeer(peerId: String, json: JSONObject): Boolean =
        links[peerId]?.send(json) ?: false

    fun isLinked(peerId: String): Boolean = links[peerId]?.alive == true
    /** 同一台设备两次自动重连之间的最小间隔：LAN 4s 超时 + iroh 拨号，15s 不会太吵。 */
    private val AUTO_RETRY_MS = 15_000L

    /** 自动重连的节流表：设备 id -> 上次尝试时间。 */
    private val lastAutoDial = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 正在拨号的设备，避免每轮广播都叠一个几十秒的 iroh 拨号。 */
    private val dialing = ConcurrentHashMap.newKeySet<String>()
    private val discovered = ConcurrentHashMap<String, DiscoveredPeer>()

    /** 自检用：当前通过 UDP 广播发现的同网段设备快照。 */
    fun discoveredSnapshot(): List<DiscoveredPeer> = discovered.values.toList()
    private val infoCache = ConcurrentHashMap<String, JSONObject>()

    @Volatile var peers: List<PeerView> = emptyList()
        private set
    @Volatile var nearby: List<DiscoveredPeer> = emptyList()
        private set

    @Volatile var pairCode: String = ""
    @Volatile var pairPeerName: String = ""
    @Volatile var pairPeerId: String = ""
    @Volatile var pairError: String = ""
    @Volatile var pairing: Boolean = false
        private set
    private var pairSession: PairSession? = null

    @Volatile var autoAccept: Boolean = true
    @Volatile var clipboardSync: Boolean = true

    @Volatile var irohReady: Boolean = false

    /** USB 数据线通道的状态，给设置页显示。 */
    @Volatile var usbStatus: String = "还没检测"
        private set
    @Volatile var usbReady: Boolean = false
        private set
    @Volatile private var usbSerial: String = ""
    private var usbCheckedAt: Long = 0L

    /** 最近一次系统状态（亮度/音量/网络…），按设备存。控制页读到就回填。 */
    private val sysStates = ConcurrentHashMap<String, SysState>()
    @Volatile var sysBusy: Boolean = false
        private set
    /** 扫到的 Wi-Fi 与已装应用，都是短列表，直接放内存。 */
    @Volatile var wifiList: List<WifiNet> = emptyList()
        private set
    @Volatile var appList: List<String> = emptyList()
        private set
    @Volatile var sysMessage: String = ""

    /** 多台中继的实测延迟（"url 12ms · url 41ms"），给设置页显示用。 */
    @Volatile var relayPickInfo: String = ""
        private set
    val irohNodeId: String? get() = IrohLink.nodeId()

    var onClipboardReceived: ((String) -> Unit)? = null
    var onPairCodeChanged: (() -> Unit)? = null
    /** 新设备配对完成时回调，用来把设备推到账号下。 */
    var onPaired: ((PairedPeer) -> Unit)? = null

    fun start() {
        runCatching { startServer() }
        runCatching { startDiscovery() }
        // iroh 起得慢（建 tokio 运行时 + bind 端点），放后台，不拖住界面
        thread(isDaemon = true, name = "iroh-boot") {
            // 自建中转必须在端点 bind 之前塞进原生层，否则整轮都用官方 relay。
            // 配了多台时在这里实测挑最快的，避免抽签抽到劣化线路。
            val candidates = splitRelays(relayConfigText())
            val (picked, latencies) = pickFastestRelay(candidates)
            if (latencies.isNotEmpty()) {
                relayPickInfo = latencies.entries
                    .sortedBy { it.value }
                    .joinToString(" · ") { "${it.key} ${it.value}ms" }
            }
            IrohLink.relays = picked ?: candidates.firstOrNull().orEmpty()
            IrohLink.start(store.irohSeed)
            if (IrohLink.isReady()) {
                irohReady = true
                // 内核刚起来时账号设备可能已经在离线列表里躺着了，这里补一轮拨号
                autoReconnect()
                IrohLink.startAcceptLoop { handle, chan, input, output -> handleIrohIncoming(handle, chan, input, output) }
                onChange()
            }
        }
        scheduler.scheduleWithFixedDelay({ tick() }, 3, 3, TimeUnit.SECONDS)
        // 中继在线通道：登记之后服务器才会把「对端在等某条通道」推过来，
        // 否则手机那头一直 pair 也没人接。
        thread(isDaemon = true, name = "relay-presence") { runRelayPresence() }
        scheduler.scheduleWithFixedDelay({ relayPresence?.ping() }, 10, 10, TimeUnit.SECONDS)
        // adb 探测要起进程，别压在界面线程上，也别等第一个 tick。
        thread(isDaemon = true, name = "usb-probe") { runCatching { refreshUsb(force = true) } }
        refreshPeers()
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        runCatching { discoverySocket?.close() }
        runCatching { relayPresence?.close() }
        relayPresence = null
        links.values.toList().forEach { it.close() }
        scheduler.shutdownNow()
    }

    /**
     * 中继在线循环：连上就把 EVENT 一行行读下来，断了 5 秒后重连。
     *
     * 服务器在 pairTimeout（20 秒）内等不到对端就会关连接，所以这里不能靠
     * "读阻塞"判断死活，还要靠 10 秒一次的 PING 续活（见 [start]）。
     */
    private fun runRelayPresence() {
        while (true) {
            try {
                val presence = Relay.openPresence(store.id)
                relayPresence = presence
                relayState = "在线 ${presence.endpoint}"
                onChange()
                while (true) {
                    val line = presence.reader.readLine() ?: break
                    if (line == "PONG" || line.isBlank()) continue
                    val parts = line.trim().split(" ")
                    if (parts.size < 3 || parts[0] != "EVENT") continue
                    when (parts[1]) {
                        "WAIT" -> {
                            val peerId = parts[2]
                            val tag = parts.getOrNull(3).orEmpty()
                            if (tag.isBlank() || tag == Relay.LINK_TAG) {
                                connect(peerId)
                            } else {
                                // 对端在等一条数据通道（屏幕视频/文件），跟着配对过去。
                                thread(isDaemon = true, name = "relay-tunnel-$peerId") {
                                    acceptRelayTunnel(peerId, tag)
                                }
                            }
                        }
                        "ONLINE" -> connect(parts[2])
                    }
                }
            } catch (t: Throwable) {
                relayState = "离线：${t.message ?: t.javaClass.simpleName}"
                onChange()
            } finally {
                runCatching { relayPresence?.close() }
                relayPresence = null
            }
            Thread.sleep(5_000)
        }
    }

    /** 对端在中继上等一条非 link 通道：连过去配对，首行 JSON 交给业务侧认领。 */
    private fun acceptRelayTunnel(peerId: String, tag: String) {
        val socket = try {
            Relay.openPair(store.id, peerId, tag, 19_000)
        } catch (_: Throwable) {
            return
        }
        try {
            val line = Relay.readLine(socket.getInputStream()) ?: run {
                socket.close()
                return
            }
            val handshake = runCatching { JSONObject(line) }.getOrNull() ?: run {
                socket.close()
                return
            }
            socket.soTimeout = 0
            val handled = dataStreamHandler?.invoke(socket, handshake) ?: false
            if (!handled) socket.close()
        } catch (_: Throwable) {
            runCatching { socket.close() }
        }
    }

    // ---------------- 局域网服务端 ----------------

    private fun startServer() {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(0))
        serverSocket = server
        localPort = server.localPort
        thread(isDaemon = true, name = "demu-accept") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        socket.soTimeout = 30_000
                        socket.tcpNoDelay = true
                        // 首行必须无缓冲逐字节读：BufferedReader 会预读 8KB，
                        // 把紧跟在握手行后面的二进制帧头一起吞掉，画面就会「连上但全黑」。
                        val input = socket.getInputStream()
                        val first = readAsciiLine(input) ?: run {
                            socket.close()
                            return@runCatching
                        }
                        val message = JSONObject(first)
                        val peerIp = socket.inetAddress?.hostAddress ?: ""
                        val type = message.optString("type")
                        if (type == "SCREEN_DATA_CONNECT" || type == "FILE_DATA_CONNECT") {
                            // 数据流不走 JSON 行协议：交给认领方，之后这条 socket 就是裸字节管。
                            val claimed = files.claimDataStream(socket, message) ||
                                (dataStreamHandler?.invoke(socket, message) == true)
                            if (!claimed) {
                                runCatching {
                                    socket.getOutputStream().write("DEMU_STREAM_DENY\n".toByteArray())
                                    socket.getOutputStream().flush()
                                }
                                socket.close()
                            }
                            return@runCatching
                        }
                        val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
                        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
                        val closer: () -> Unit = { runCatching { socket.close() } }
                        when (type) {
                            "PAIR_REQ" -> acceptPairing(reader, writer, message, peerIp, closer)
                            "LINK_HELLO" -> acceptLink(reader, writer, message, peerIp, closer, "局域网")
                            else -> socket.close()
                        }
                    }.onFailure { runCatching { socket.close() } }
                }
            }
        }
    }

    private fun acceptPairing(
        reader: BufferedReader,
        writer: BufferedWriter,
        request: JSONObject,
        peerIp: String,
        closer: () -> Unit,
    ) {
        if (pairing) {
            closer()
            return
        }
        val peerId = request.getString("id")
        val peerName = request.optString("name", "Android 设备")
        val peerPublic = request.getString("pub")
        val peerEphemeral = request.getString("epub")
        val nonceA = request.getString("nonce")

        val ephemeral = Crypto.newKeyPair()
        val nonceB = Crypto.randomNonce()
        val secret = Crypto.sharedSecret(ephemeral.private, Crypto.decodePublic(peerEphemeral))
        val code = Crypto.pairingCode(secret, nonceA, nonceB)
        val peer = PairedPeer(
            id = peerId,
            name = peerName,
            publicKey = Crypto.normalizePublic(peerPublic),
            lastIp = peerIp,
            lastPort = request.optInt("port"),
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

        pairSession = PairSession(reader, writer, closer, secret, peer, code)
        pairCode = code
        pairPeerName = peerName
        pairPeerId = peerId
        pairing = true
        onPairCodeChanged?.invoke()
        onChange()
    }

    private fun acceptLink(
        reader: BufferedReader,
        writer: BufferedWriter,
        hello: JSONObject,
        peerIp: String,
        closer: () -> Unit,
        kind: String,
    ) {
        val peerId = hello.optString("id")
        val stored = store.peer(peerId)
        // id 与公钥必须同时命中已配对记录，否则任何人都能冒充
        if (stored == null || Crypto.normalizePublic(hello.optString("pub")) != stored.publicKey) {
            closer()
            return
        }
        val nonceA = hello.optString("nonce")
        val nonceB = Crypto.randomNonce()
        writer.write(JSONObject().put("type", "LINK_CHALLENGE").put("nonce", nonceB).toString() + "\n")
        writer.flush()

        val auth = JSONObject(reader.readLine() ?: run { closer(); return })
        if (auth.optString("type") != "LINK_AUTH") {
            closer()
            return
        }
        if (!Crypto.verify(Crypto.decodePublic(stored.publicKey), "link:$nonceA:$nonceB", auth.optString("proof"))) {
            closer()
            return
        }
        writer.write(
            JSONObject()
                .put("type", "LINK_OK")
                .put("proof", Crypto.sign(store.privateKey, "link-ok:$nonceA:$nonceB"))
                .toString() + "\n",
        )
        writer.flush()

        val node = hello.optString("node")
        var updated = stored
        if (node.isNotBlank() && node != stored.node) updated = updated.copy(node = node)
        if (peerIp.isNotBlank() && peerIp != updated.lastIp) updated = updated.copy(lastIp = peerIp)
        if (updated != stored) store.upsert(updated)

        adoption(updated, reader, writer, closer, kind, peerIp, hello.optInt("port"))
    }

    /** 先登记再启动读线程，否则握手后第一批消息会丢（Node 版踩过这个坑）。 */
    private fun adoption(
        peer: PairedPeer,
        reader: BufferedReader,
        writer: BufferedWriter,
        closer: () -> Unit,
        kind: String,
        dataHost: String = "",
        dataPort: Int = 0,
    ) {
        val session = LinkSession(
            peerId = peer.id,
            reader = reader,
            writer = writer,
            closer = closer,
            kind = kind,
            onMessage = { s, m -> onLinkMessage(s, m) },
            onClose = { s ->
                links.remove(s.peerId, s)
                linkAddr.remove(s.peerId)
                irohHandles.remove(s.peerId)
                refreshPeers()
            },
        )
        links[peer.id]?.close()
        links[peer.id] = session
        if (dataHost.isNotBlank() && dataPort > 0) {
            linkAddr[peer.id] = InetSocketAddress(dataHost, dataPort)
        }
        refreshPeers()
        session.start()
        session.send(JSONObject().put("type", "INFO_REQ"))
    }

    // ---------------- iroh 入站 ----------------

    private fun handleIrohIncoming(handle: Long, chan: Long, input: InputStream, output: OutputStream) {
        runCatching {
            // 逐字节读到换行：BufferedReader 会预读 8KB，把文件流紧跟的二进制一起吞掉。
            val first = readHandshakeLine(input) ?: run {
                IrohLink.close(handle)
                return
            }
            val message = JSONObject(first)
            val peerIdHint = message.optString("id", "")
            if (peerIdHint.isNotBlank()) irohHandles[peerIdHint] = handle
            val incomingType = message.optString("type")
            if (incomingType == "FILE_DATA_CONNECT" || incomingType == "SCREEN_DATA_CONNECT") {
                val socket = IrohSocket(chan, handle)
                val claimed = files.claimDataStream(socket, message) ||
                    (dataStreamHandler?.invoke(socket, message) == true)
                if (!claimed) {
                    runCatching {
                        output.write("DEMU_STREAM_DENY\n".toByteArray())
                        output.flush()
                    }
                    IrohLink.close(handle)
                }
                return
            }
            val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8))
            val closer = { IrohLink.close(handle) }
            val path = IrohLink.waitForPath(handle, 6_000)
            val kind = if (path.startsWith("direct")) "iroh 直连" else "iroh 中继"
            when (message.optString("type")) {
                "LINK_HELLO" -> {
                    watchIrohStreams(handle)
                    acceptLink(reader, writer, message, "", closer, kind)
                }
                "PAIR_REQ" -> acceptPairing(reader, writer, message, "", closer)
                else -> closer()
            }
        }.onFailure { IrohLink.close(handle) }
    }

    /** 每个 handle 只起一条收流线程。 */
    private val watchingStreams = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /**
     * 跨网时，文件/画面这类流是对端用到才开的。内核已按流首字节的通道号注册好，
     * 这里轮询非 0 通道把它取出来交给对应业务；不轮询的话流就永远没人读。
     */
    private fun watchIrohStreams(handle: Long) {
        if (!watchingStreams.add(handle)) return
        thread(isDaemon = true, name = "demu-iroh-streams-$handle") {
            while (true) {
                if (!IrohLink.isAlive(handle)) break
                for (index in 1..IrohLink.MAX_CHANNEL) {
                    val chan = IrohLink.takeChannel(handle, index)
                    if (chan == 0L) continue
                    thread(isDaemon = true, name = "demu-iroh-stream-$index") {
                        handleIrohDataStream(handle, chan)
                    }
                }
                Thread.sleep(200)
            }
            watchingStreams.remove(handle)
        }
    }

    private fun handleIrohDataStream(handle: Long, chan: Long) {
        val socket = IrohSocket(chan, handle)
        val line = runCatching { readHandshakeLine(socket.getInputStream()) }.getOrNull()
        val message = line?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (message == null) {
            socket.close()
            return
        }
        when (message.optString("type")) {
            "FILE_DATA_CONNECT" -> if (!files.claimDataStream(socket, message)) socket.close()
            "SCREEN_DATA_CONNECT" -> if (dataStreamHandler?.invoke(socket, message) != true) socket.close()
            else -> socket.close()
        }
    }

    /** 当前是否有可用的跨网链路，给界面提示用。 */
    fun irohPeerCount(): Int = irohHandles.size

    // ---------------- 主动发起 ----------------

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
                        .put("node", IrohLink.nodeId().orEmpty())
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
                )
                pairSession = PairSession(reader, writer, { runCatching { socket.close() }.let { } }, secret, stored, code)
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
                onPaired?.invoke(session.peer)
                // 配对用的通道已双向认证，直接升级成链路，不等下一轮广播
                adoption(session.peer, session.reader, session.writer, session.closer, "局域网")
                pairSession = null
                pairing = false
                pairCode = ""
                refreshPeers()
            }.onFailure {
                pairError = it.message ?: "确认失败"
                pairing = false
                runCatching { session.closer() }
                pairSession = null
                onChange()
            }
        }
    }

    fun cancelPairing() {
        runCatching { pairSession?.closer?.invoke() }
        pairSession = null
        pairing = false
        pairCode = ""
        onChange()
    }

    // ---------------- 数据流（屏幕/文件） ----------------

    /**
     * 开一条裸数据流：重新连到对方监听端口，先写一行 JSON 认领，再等对方回 `DEMU_STREAM_OK`。
     * 返回的 socket 后续是纯字节管，绝不能再套行读取器。
     */
    fun openDataStream(peerId: String, handshake: JSONObject, timeoutMs: Int = 8_000): Socket {
        val stored = store.peer(peerId) ?: throw IllegalStateException("设备未配对")
        val kind = handshake.optString("kind", "")
        val known = linkAddr[peerId]
        val host = known?.hostString?.takeIf { it.isNotBlank() } ?: stored.lastIp
        val port = known?.port?.takeIf { it > 0 } ?: stored.lastPort

        // 局域网优先，但只有「对端地址和自己处在同一网段」时才有意义。
        // 跨网时手机报上来的是 192.168.x.x 这种私网地址：要么根本不可达，要么被中间的
        // 代理/网关接住——连接「成功」了却没有任何一方回 ACK，屏幕流就永远卡在超时。
        // 这种情况直接跳过局域网，省一次假阳性，也避免拿假连接当通路。
        if (host.isNotBlank() && port > 0 && sameLan(host)) {
            val lan = runCatching { tcpStream(host, port, handshake, minOf(timeoutMs, 2_500)) }
            if (lan.isSuccess) {
                dataReport["used:$kind"] = "局域网 $host:$port"
                return lan.getOrThrow()
            }
        }
        // 中继兜底：随机 tag，对端收到 EVENT WAIT 会跟过来配对，之后是裸字节。
        val relayed = runCatching { relayStream(peerId, handshake, timeoutMs) }
        if (relayed.isSuccess) {
            dataReport["used:$kind"] = "公网中继 ${Relay.active}"
            return relayed.getOrThrow()
        }
        dataReport["relay:$peerId"] = relayed.exceptionOrNull()?.message ?: "失败"
        val viaIroh = runCatching { irohStream(peerId, kind, handshake) }
        if (viaIroh.isSuccess) {
            dataReport["used:$kind"] = "iroh"
            return viaIroh.getOrThrow()
        }
        dataReport["iroh:$peerId"] = viaIroh.exceptionOrNull()?.message ?: "失败"
        throw viaIroh.exceptionOrNull() ?: IllegalStateException("数据流三条路都不通")
    }

    private fun tcpStream(host: String, port: Int, handshake: JSONObject, timeoutMs: Int): Socket {
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.sendBufferSize = 1 shl 20
            socket.receiveBufferSize = 1 shl 20
            socket.connect(InetSocketAddress(host, port), 2_500)
            socket.soTimeout = timeoutMs
            socket.getOutputStream().write((handshake.toString() + "\n").toByteArray())
            socket.getOutputStream().flush()
            return socket
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }

    /**
     * 在已建立的 iroh 连接上现开一条流，写一行握手 JSON。
     *
     * 这才是跨网画面的正路：iroh 里没有「端口」可以回连，
     * 只能由要画面的一方主动 open_bi，被控端 accept 后按首字节认领。
     */
    /**
     * 在中继上开一条数据通道：tag 每次随机，对端凭 EVENT WAIT 里的 tag 跟过来配对。
     * 握手行写完之后就是裸字节，和中继服务器无关（它只按 tag 盲转发）。
     */
    private fun relayStream(peerId: String, handshake: JSONObject, timeoutMs: Int): Socket {
        val tag = "d:" + java.util.UUID.randomUUID().toString().replace("-", "").take(12)
        val socket = Relay.openPair(store.id, peerId, tag, minOf(timeoutMs, 10_000))
        try {
            socket.tcpNoDelay = true
            socket.sendBufferSize = 1 shl 20
            socket.receiveBufferSize = 1 shl 20
            socket.soTimeout = timeoutMs
            socket.getOutputStream().write((handshake.toString() + "\n").toByteArray())
            socket.getOutputStream().flush()
            return socket
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }

    private fun irohStream(peerId: String, kind: String, handshake: JSONObject): Socket {
        val handle = irohHandles[peerId]
            ?: throw IllegalStateException("跨网链路还没建立（无 iroh 连接），无法开 ${kind.ifBlank { "数据" }} 流")
        val index = IrohChannel.forKind(kind)
        val chan = IrohLink.openChannel(handle, index)
        if (chan == 0L) throw IllegalStateException("对端没有接受 $kind 流（通道 $index）")
        val socket = IrohSocket(chan, handle)
        socket.getOutputStream().write((handshake.toString() + "\n").toByteArray())
        socket.getOutputStream().flush()
        return socket
    }

    /**
     * 对端地址和自己是否处在同一局域网。
     *
     * 对端是公网地址时按「可以试」处理；是私网地址（10/172.16-31/192.168）时要求本机
     * 有同一 /24 网段的私网地址，否则一定不是同一个局域网。
     */
    private fun sameLan(host: String): Boolean {
        val target = runCatching { java.net.InetAddress.getByName(host) }.getOrNull() ?: return false
        if (target is java.net.Inet6Address) return true
        val bytes = target.address
        if (bytes.size != 4) return true
        if (!target.isSiteLocalAddress) return true
        return runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<java.net.Inet4Address>()
                .any { local ->
                    val a = local.address
                    local.isSiteLocalAddress && a.size == 4 &&
                        a[0] == bytes[0] && a[1] == bytes[1] && a[2] == bytes[2]
                }
        }.getOrDefault(false)
    }

    /** 读一行 ASCII，不用缓冲流，保证二进制数据一个字节都不丢。 */
    private fun readAsciiLine(input: InputStream): String? {
        val out = java.io.ByteArrayOutputStream(128)
        while (true) {
            val value = input.read()
            if (value < 0) return if (out.size() == 0) null else out.toString("UTF-8").trim()
            if (value == '\n'.code) return out.toString("UTF-8").trim()
            out.write(value)
            if (out.size() > 64 * 1024) return null
        }
    }

    /** 读一行 ASCII，超时/断流抛异常。 */
    fun readStreamAck(socket: Socket): String = readAsciiLine(socket.getInputStream()) ?: ""

    /** 连一台已配对设备：先局域网 TCP，不通再 iroh。同一台设备同时只允许一个拨号在飞。 */
    fun connect(peerId: String) {
        val stored = store.peer(peerId) ?: return
        if (links[peerId]?.alive == true) return
        if (!dialing.add(peerId)) return
        thread(isDaemon = true, name = "demu-dial") {
            try {
                // 数据线最快也最省流量，有就走它；没有才局域网，最后才是 iroh。
                val usbOk = runCatching { dialUsb(stored) }.getOrElse { false }
                val lanOk = usbOk || runCatching { dialLan(stored) }.getOrElse { false }
                // 中继排在 iroh 之前：iroh 必须先拿到对端 node id，而账号接口不存 node，
                // 这条路在当前服务端下只会空转 8 秒。先让真能跨网的中继拿机会。
                // iroh 排在自建 TCP 中继之前：它自己做 QUIC 打洞（IPv4/IPv6 都行），
                // 打通了就是真点对点，打不通才退到它自己的 relay，吞吐也比裸 TCP 转发好。
                // 以前把 TCP 中继放前面，只要中继能连，iroh 永远没机会试——这就是「iroh 好像不生效」的真正原因。
                val irohAllowed = System.getenv("DEMU_DISABLE_IROH") == null
                val irohDialed = lanOk || (irohAllowed && stored.node.isNotBlank() && runCatching { dialIroh(stored) }.getOrElse { false })
                // iroh 打完洞还要确认链路真活着：UDP 被挡的环境里它可能「握手成功、转身就断」，
                // 这时候必须继续往下走中继，否则整次连接就废在一条已经死掉的连接上。
                val irohOk = irohDialed && runCatching {
                    IrohLink.waitForPath(irohHandles[stored.id] ?: 0L, 3_000)
                    IrohLink.isAlive(irohHandles[stored.id] ?: 0L)
                }.getOrDefault(false)
                if (irohDialed && !irohOk) {
                    runCatching { IrohLink.close(irohHandles[stored.id] ?: 0L) }
                    irohHandles.remove(stored.id)
                    dialReport["iroh:${stored.id}"] = "iroh：连接建立后立刻断开（UDP 可能被网络拦截）"
                }
                val direct6Ok = irohOk || runCatching { dialDirect6(stored) }.getOrElse { false }
                val relayOk = direct6Ok || runCatching { dialRelay(stored) }.getOrElse { false }
                dialReport[peerId] = if (usbOk) "USB 数据线"
                else if (irohOk) {
                    // 把 iroh 自己的路径类型也标出来：direct 才是真打洞成功，relay 是它退到了中转
                    val h = irohHandles[peerId] ?: 0L
                    "iroh " + IrohLink.pathOf(h)
                }
                else if (direct6Ok) "IPv6 直连 $reported6"
                else if (lanOk) {
                    val seen = discovered[peerId]
                    "局域网 ${seen?.ip?.takeIf { it.isNotBlank() } ?: stored.lastIp}:${seen?.port?.takeIf { it > 0 } ?: stored.lastPort}"
                }
                else if (relayOk) "公网中继 ${Relay.active}"
                else listOfNotNull(
                    dialReport["usb:$peerId"],
                    dialReport["lan:$peerId"],
                    dialReport["relay:$peerId"],
                    dialReport["iroh:$peerId"],
                ).joinToString("；").ifBlank { "四条路都没通" }
                refreshPeers()
            } finally {
                dialing.remove(peerId)
            }
        }
    }

    /** 本机是否有可用的公网 IPv6（只有链路本地 fe80:: 不算）。 */
    private fun hasGlobalIPv6(): Boolean = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<java.net.Inet6Address>()
            .any { !it.isLinkLocalAddress && !it.isLoopbackAddress && !it.isAnyLocalAddress }
    }.getOrDefault(false)

    @Volatile private var reported6: String = ""

    /**
     * IPv6 点对点直连：直接用手机报上来的公网 IPv6 + 端口拨过去，不经过任何服务器。
     *
     * 这是「真直连」里唯一在家庭宽带下可行的方式：IPv4 那条要公网 IPv4 + 端口映射，
     * 而手机和家宽基本都在 NAT 后面，拨不进去；IPv6 没有 NAT，地址就是端到端可达。
     */
    private fun dialDirect6(stored: PairedPeer): Boolean {
        val ip6 = stored.lastIp6
        val port6 = stored.lastPort6
        if (ip6.isBlank() || port6 <= 0) {
            dialReport["direct6:${stored.id}"] = "IPv6 直连：还不知道对端 IPv6 地址（要手机先上报）"
            return false
        }
        if (!hasGlobalIPv6()) {
            dialReport["direct6:${stored.id}"] = "IPv6 直连：本机没有公网 IPv6，跳过"
            return false
        }
        reported6 = "[$ip6]:$port6"
        val socket = java.net.Socket()
        return try {
            socket.tcpNoDelay = true
            socket.receiveBufferSize = 1 shl 20
            socket.connect(java.net.InetSocketAddress(java.net.InetAddress.getByName(ip6), port6), 4_000)
            socket.soTimeout = 8_000
            val reader = java.io.BufferedReader(java.io.InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val writer = java.io.BufferedWriter(java.io.OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            val closer: () -> Unit = { runCatching { socket.close() } }
            handshakeAsClient(stored, reader, writer)
            socket.soTimeout = 0
            adoption(stored, reader, writer, closer, "IPv6 直连", ip6, port6)
            true
        } catch (t: Throwable) {
            runCatching { socket.close() }
            dialReport["direct6:${stored.id}"] = "IPv6 直连 [$ip6]:$port6 — ${t.message ?: t.javaClass.simpleName}"
            false
        }
    }

    private fun dialLan(stored: PairedPeer): Boolean {
        // 广播里刚听到的地址才是「此刻真实在线」的地址；账号/本地存的那份可能是
        // 一天前的快照，手机换 IP 或重启换端口之后就永久失效——这正是同 WiFi 也连不上的原因。
        val seen = discovered[stored.id]
        val ip = seen?.ip?.takeIf { it.isNotBlank() } ?: stored.lastIp
        val port = seen?.port?.takeIf { it > 0 } ?: stored.lastPort
        if (ip.isBlank() || port <= 0) {
            dialReport["lan:${stored.id}"] = "局域网：没有记录到地址（手机没在这个网段发现过）"
            return false
        }
        // 发现到新地址就落盘，下一次冷启动也不用再等广播。
        if (ip != stored.lastIp || port != stored.lastPort) {
            runCatching { store.upsert(stored.copy(lastIp = ip, lastPort = port)) }
        }
        val socket = Socket()
        socket.connect(InetSocketAddress(ip, port), 4_000)
        socket.soTimeout = 8_000
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        val closer: () -> Unit = { runCatching { socket.close() } }
        return runCatching {
            handshakeAsClient(stored, reader, writer)
            socket.soTimeout = 0
            adoption(stored, reader, writer, closer, "局域网", ip, port)
            true
        }.getOrElse { t ->
            closer()
            dialReport["lan:${stored.id}"] =
                "局域网 $ip:$port — ${t.message ?: t.javaClass.simpleName}"
            false
        }
    }

    /**
     * 数据线通道：先 adb forward，再连 127.0.0.1:47822。
     * 对上层来说这就是一条局域网连接，握手和业务分发完全复用。
     */
    private fun dialUsb(stored: PairedPeer): Boolean {
        val serial = usbSerial
        if (!usbReady || serial.isBlank()) return false
        if (links[stored.id]?.alive == true) return false
        if (!UsbBridge.forward(serial)) return false
        val socket = Socket()
        return try {
            socket.tcpNoDelay = true
            socket.receiveBufferSize = 1 shl 20
            socket.connect(InetSocketAddress("127.0.0.1", UsbBridge.LOCAL_PORT), 3_000)
            socket.soTimeout = 8_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            val closer: () -> Unit = { runCatching { socket.close() } }
            handshakeAsClient(stored, reader, writer)
            socket.soTimeout = 0
            adoption(stored, reader, writer, closer, "USB 数据线", "127.0.0.1", UsbBridge.LOCAL_PORT)
            true
        } catch (t: Throwable) {
            runCatching { socket.close() }
            false
        }
    }

    /** 探测器：adb devices 起进程有开销，所以 30 秒最多查一次。 */
    private fun refreshUsb(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - usbCheckedAt < 30_000) return
        usbCheckedAt = now
        val list = UsbBridge.devices()
        val ready = list.firstOrNull { it.usable }
        usbReady = ready != null
        usbSerial = ready?.serial.orEmpty()
        usbStatus = UsbBridge.describe()
        // 拔线时清掉转发规则，避免下一个设备连到残留端口
        if (ready == null) usbSerial = ""
        onChange()
    }

    /** 手动重新探测（设置页按钮）。 */
    fun rescanUsb() {
        usbCheckedAt = 0
        refreshUsb(force = true)
    }

    /**
     * 公网中继通道：双方都连到中继服务器，服务器把两条 TCP 拼成一条。
     *
     * 手机在运营商 NAT 后、电脑在家宽后面时，局域网地址和打洞都不可达，
     * 这是唯一不依赖「哪一端能被外部主动连上」的路。
     */
    private fun dialRelay(stored: PairedPeer): Boolean {
        val socket = try {
            Relay.openPair(store.id, stored.id, Relay.LINK_TAG, 10_000)
        } catch (t: Throwable) {
            dialReport["relay:${stored.id}"] = "公网中继 ${Relay.active} — ${t.message ?: t.javaClass.simpleName}"
            return false
        }
        socket.soTimeout = 10_000
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        val closer: () -> Unit = { runCatching { socket.close() } }
        return runCatching {
            // 中继上两端完全对称，谁发 HELLO 必须由 ID 字典序决定，且要和手机端同一套规则。
            // 否则两边都发 HELLO、各读各的，表现就是"挑战无效"。
            if (store.id < stored.id) {
                handshakeAsClient(stored, reader, writer)
                socket.soTimeout = 0
                // 中继上没有可回连的 IP:端口，屏幕/文件的数据流会另开一条 tag 通道，
                // 所以这里不传 dataHost/dataPort。
                adoption(stored, reader, writer, closer, "公网中继")
            } else {
                val line = reader.readLine() ?: error("中继链路无握手")
                val hello = runCatching { JSONObject(line) }.getOrNull() ?: error("中继链路握手无效：$line")
                if (hello.optString("type") != "LINK_HELLO") error("中继链路握手类型无效：${hello.optString("type")}")
                acceptLink(reader, writer, hello, "", closer, "公网中继")
                if (links[stored.id] == null) error("对方校验未通过")
            }
            true
        }.getOrElse { t ->
            closer()
            dialReport["relay:${stored.id}"] = "公网中继 ${Relay.active} — ${t.message ?: t.javaClass.simpleName}"
            false
        }
    }

    private fun dialIroh(stored: PairedPeer): Boolean {
        if (stored.node.isBlank()) {
            dialReport["iroh:${stored.id}"] = "iroh：这台设备没有 node id（请重新配对或同步到账号）"
            return false
        }
        if (!irohReady) {
            dialReport["iroh:${stored.id}"] = "iroh：本机内核还没就绪"
            return false
        }
        val handle = IrohLink.dial(stored.node)
        if (handle == 0L) {
            dialReport["iroh:${stored.id}"] = "iroh：拨号失败（打洞和中继都没握手成功）"
            return false
        }
        val chan = IrohLink.channel(handle, 0)
        if (chan == 0L) {
            IrohLink.close(handle)
            dialReport["iroh:${stored.id}"] = "iroh：通道打开失败"
            return false
        }
        val reader = BufferedReader(InputStreamReader(IrohChanInputStream(chan), Charsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(IrohChanOutputStream(chan), Charsets.UTF_8))
        val closer = { IrohLink.close(handle) }
        return runCatching {
            handshakeAsClient(stored, reader, writer)
            irohHandles[stored.id] = handle
            val path = IrohLink.waitForPath(handle, 8_000)
            val kind = if (path.startsWith("direct")) "iroh 直连" else "iroh 中继"
            adoption(stored, reader, writer, closer, kind)
            true
        }.getOrElse { t ->
            irohHandles.remove(stored.id)
            closer()
            dialReport["iroh:${stored.id}"] = "iroh：握手失败 — ${t.message ?: t.javaClass.simpleName}"
            false
        }
    }

    private fun handshakeAsClient(stored: PairedPeer, reader: BufferedReader, writer: BufferedWriter) {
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
                .put("node", IrohLink.nodeId().orEmpty())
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
    }

    // ---------------- 链路消息 ----------------

    private fun onLinkMessage(session: LinkSession, message: JSONObject) {
        // 业务侧（屏幕会话等）先认领；返回 true 表示这条消息不该再走通用处理。
        if (messageTap?.invoke(session.peerId, message) == true) return
        if (files.onMessage(session.peerId, message)) return
        when (message.optString("type")) {
            "PING" -> session.send(JSONObject().put("type", "PONG"))
            "INFO_REQ" -> session.send(infoPayload())
            "INFO_RES" -> {
                val peer = store.peer(session.peerId) ?: return
                val node = message.optString("node")
                // 对端自报的 IP 可能是它自己视角的地址（NAT/多网卡下未必可达），
                // 只在本地还没有地址时才用它，别把发现/链路上拿到的可用地址洗掉。
                val reportedIp = message.optString("ip")
                val reportedIp6 = message.optString("ip6")
                val reportedPort6 = message.optInt("port6")
                store.upsert(
                    peer.copy(
                        name = message.optString("model", peer.name),
                        lastIp = if (reportedIp.isNotBlank() && peer.lastIp.isBlank()) reportedIp else peer.lastIp,
                        // IPv6 地址和端口是「点对点直连」的唯一依据：手机每次重启端口都会变，
                        // 所以只要对端报了新的就覆盖，不用旧值兜底（旧值几乎必然是失效的）。
                        lastIp6 = if (reportedIp6.isNotBlank() && reportedPort6 > 0) reportedIp6 else peer.lastIp6,
                        lastPort6 = if (reportedPort6 > 0) reportedPort6 else peer.lastPort6,
                        node = if (node.isNotBlank()) node else peer.node,
                    ),
                )
                infoCache[session.peerId] = message
                refreshPeers()
            }
            "SYS_WIFI" -> {
                val array = message.optJSONArray("list")
                val parsed = ArrayList<WifiNet>()
                if (array != null) {
                    for (index in 0 until array.length()) {
                        val item = array.optJSONObject(index) ?: continue
                        val ssid = item.optString("ssid")
                        if (ssid.isBlank()) continue
                        parsed.add(
                            WifiNet(ssid, item.optBoolean("saved"), item.optBoolean("secured")),
                        )
                    }
                }
                wifiList = parsed
                sysBusy = false
                sysMessage = "扫到 ${parsed.size} 个网络"
                onChange()
            }
            "SYS_APPS_RES" -> {
                val array = message.optJSONArray("list")
                val parsed = ArrayList<String>()
                if (array != null) for (index in 0 until array.length()) {
                    val pkg = array.optString(index)
                    if (pkg.isNotBlank()) parsed.add(pkg)
                }
                appList = parsed
                sysBusy = false
                sysMessage = "共 ${parsed.size} 个第三方应用"
                onChange()
            }
            "SYS_STATE" -> {
                val parsed = SysState.from(message)
                sysStates[session.peerId] = parsed
                sysBusy = false
                sysMessage = when {
                    parsed.denied -> "对方没有授予系统控制权限"
                    parsed.error != null -> parsed.error
                    else -> ""
                }
                onChange()
            }
            "CLIPBOARD_SET" -> {
                val text = message.optString("text")
                if (clipboardSync && text.isNotEmpty()) onClipboardReceived?.invoke(text)
            }
        }
    }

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
        .put("brand", desktopBrand())
        .put("os", desktopOs())
        .put("sdk", 0)
        .put("node", IrohLink.nodeId().orEmpty())

    // ---------------- 系统控制（走控制流，不开新流） ----------------

    fun sysStateOf(peerId: String): SysState? = sysStates[peerId]

    /** 对端自报的设备信息（INFO_RES），设备信息页用。 */
    fun infoOf(peerId: String): JSONObject? = infoCache[peerId]

    /** 拉一次完整状态。对方会回 SYS_STATE。 */
    fun refreshSys(peerId: String) {
        val session = links[peerId] ?: run {
            sysMessage = "设备没连上"
            onChange()
            return
        }
        sysBusy = true
        sysMessage = "正在读取…"
        val ok = session.send(JSONObject().put("type", "SYS_REQ"))
        if (!ok) {
            sysBusy = false
            sysMessage = "发送失败，链路已断"
        }
        onChange()
    }

    /** 下发一项设置，格式和手机端 SystemControlManager.send 完全一致。 */
    fun setSys(peerId: String, key: String, value: Int) {
        val session = links[peerId] ?: run {
            sysMessage = "设备没连上"
            onChange()
            return
        }
        sysBusy = true
        val ok = session.send(
            JSONObject().put("type", "SYS_SET").put("key", key).put("value", value),
        )
        if (!ok) {
            sysBusy = false
            sysMessage = "发送失败，链路已断"
        }
        onChange()
    }

    fun volumeStep(peerId: String, up: Boolean) =
        setSys(peerId, if (up) SysKeys.VOLUME_UP else SysKeys.VOLUME_DOWN, 1)

    fun brightnessStep(peerId: String, delta: Int) {
        val current = sysStates[peerId]?.brightness ?: 128
        setSys(peerId, SysKeys.BRIGHTNESS, (current + delta).coerceIn(1, 255))
    }

    fun screenshot(peerId: String) = setSys(peerId, SysKeys.SCREENSHOT, 1)

    /** 媒体键。安卓端是 key=media + arg（play/pause/next/prev），不是一个独立 key。 */
    fun media(peerId: String, action: String): Boolean =
        sendSysArg(peerId, SysKeys.MEDIA, action)

    /** 手机上的三个导航键：返回 / 主页 / 最近任务。 */
    fun nav(peerId: String, key: String) = setSys(peerId, key, 1)

    /** 开关类统一下发，value 用 0/1，和手机端的布尔约定一致。 */
    fun setSwitch(peerId: String, key: String, on: Boolean) =
        setSys(peerId, key, if (on) 1 else 0)

    fun setRefreshRate(peerId: String, hz: Int) = setSys(peerId, SysKeys.REFRESH_RATE, hz)

    /** 向手机当前聚焦的输入框注入文字。中文走剪贴板，不在这里处理。 */
    /**
     * 带参数的系统指令：notification_click（点开对方那条通知）、open_app（拉起应用）。
     * 都是手机端已有的能力，桌面这边之前没调用过。
     */
    fun sendSysArg(peerId: String, key: String, arg: String, pkg: String = ""): Boolean {
        val session = links[peerId] ?: return false
        val payload = JSONObject().put("type", "SYS_SET").put("key", key).put("arg", arg).put("value", 1)
        if (pkg.isNotBlank()) payload.put("pkg", pkg)
        return session.send(payload)
    }

    fun sendTextToPhone(peerId: String, text: String) {
        if (text.isBlank()) return
        val session = links[peerId] ?: run {
            sysMessage = "设备没连上"
            onChange()
            return
        }
        sysBusy = true
        val ok = session.send(
            JSONObject().put("type", "SYS_SET").put("key", "text").put("arg", text.replace("\n", " ")).put("value", 1),
        )
        sysBusy = false
        sysMessage = if (ok) "已发送 ${text.length} 个字符" else "发送失败，链路已断"
        onChange()
    }

    fun scanWifi(peerId: String) {
        val session = links[peerId] ?: run {
            sysMessage = "设备没连上"
            onChange()
            return
        }
        wifiList = emptyList()
        sysBusy = true
        sysMessage = "正在扫描附近网络…"
        session.send(JSONObject().put("type", "SYS_SCAN"))
        onChange()
    }

    fun listApps(peerId: String) {
        val session = links[peerId] ?: run {
            sysMessage = "设备没连上"
            onChange()
            return
        }
        appList = emptyList()
        sysBusy = true
        sysMessage = "正在读取应用列表…"
        session.send(JSONObject().put("type", "SYS_APPS"))
        onChange()
    }

    fun lockScreen(peerId: String) = setSys(peerId, SysKeys.LOCK, 1)

    fun sendClipboard(text: String) {
        links.values.forEach {
            it.send(JSONObject().put("type", "CLIPBOARD_SET").put("text", text).put("sentAt", System.currentTimeMillis()))
        }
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
                    val json = JSONObject(String(packet.data, 0, packet.length, Charsets.UTF_8))
                    if (json.optString("type") != "identity") return@runCatching
                    if (json.optString("protocol") != PROTOCOL) return@runCatching
                    val id = json.optString("id")
                    if (id == store.id) return@runCatching
                    discovered[id] = DiscoveredPeer(
                        id = id,
                        name = json.optString("name", "Android 设备"),
                        publicKey = json.optString("pub"),
                        ip = packet.address.hostAddress ?: "",
                        port = json.optInt("port"),
                        port6 = json.optInt("port6"),
                    )
                    if (links[id]?.alive != true) runCatching { connect(id) }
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
                    .put("node", IrohLink.nodeId().orEmpty())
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
        // 插拔数据线不需要手动刷新，这里 30 秒自己看一眼。
        runCatching { refreshUsb() }
        links.values.forEach { session ->
            session.send(JSONObject().put("type", "PING"))
            if (ticks % 5 == 0) session.send(JSONObject().put("type", "INFO_REQ"))
        }
        // 每 6 秒巡一轮离线设备：账号同步下来的设备没有自动重连就永远是「离线」，
        // 而且 iroh 内核启动比界面慢，导入时那一次拨号大概率已经失败。
        if (ticks % 2 == 0) autoReconnect()
        refreshPeers()
    }

    private fun autoReconnect() {
        val now = System.currentTimeMillis()
        store.peers().forEach { peer ->
            if (links[peer.id]?.alive == true) return@forEach
            val last = lastAutoDial[peer.id] ?: 0L
            if (now - last < AUTO_RETRY_MS) return@forEach
            lastAutoDial[peer.id] = now
            connect(peer.id)
        }
    }

    private fun refreshPeers() {
        val now = System.currentTimeMillis()
        peers = store.peers().map { peer ->
            val session = links[peer.id]
            val info = infoCache[peer.id]
            val seen = accountSeenAt(peer.id)
            PeerView(
                id = peer.id,
                name = peer.name,
                online = session?.alive == true,
                accountOnline = session?.alive == true || (seen > 0 && now - seen < ACCOUNT_AWAKE_MS),
                accountSeenAt = seen,
                battery = info?.optInt("battery", -1) ?: -1,
                charging = info?.optBoolean("charging", false) ?: false,
                ip = info?.optString("ip").orEmpty().ifBlank { peer.lastIp },
                link = session?.kind ?: "离线",
                model = info?.optString("deviceModel").orEmpty(),
                source = peer.owner,
            )
        }
        onChange()
    }

    private fun refreshNearby() {
        nearby = discovered.values.sortedBy { it.name }
        onChange()
    }

    /** 自己在云端的那条记录：别的设备靠它认识我。 */
    fun selfCloudDevice(): CloudDevice = CloudDevice(
        id = store.id,
        name = store.name,
        publicKey = store.publicKey,
        lastIp = localAddress(),
        lastPort = localPort,
        pairedAt = 0L,
        node = IrohLink.nodeId().orEmpty(),
    )

    /**
     * 把账号下的设备并进本地配对表。
     * 云端存了公钥，链路握手本来就靠公钥验签，所以拿到公钥就能直接连，不用再扫码配对。
     */
    fun importCloud(devices: List<CloudDevice>): Int {
        var added = 0
        devices.forEach { device ->
            if (device.id == store.id || device.publicKey.isBlank()) return@forEach
            val existing = store.peer(device.id)
            val peer = PairedPeer(
                id = device.id,
                name = device.name.ifBlank { existing?.name ?: "账号设备" },
                publicKey = Crypto.normalizePublic(device.publicKey),
                lastIp = device.lastIp.ifBlank { existing?.lastIp ?: "" },
                lastPort = if (device.lastPort > 0) device.lastPort else existing?.lastPort ?: 0,
                node = device.node.ifBlank { existing?.node ?: "" },
                pairedAt = if (device.pairedAt > 0) device.pairedAt else existing?.pairedAt ?: System.currentTimeMillis(),
                // 本机亲手配对过的保持 local，其余标成来自账号
                owner = existing?.owner?.takeIf { it != "local" } ?: "account",
            )
            if (existing == null) added++
            if (peer != existing) store.upsert(peer)
            if (links[device.id]?.alive != true) runCatching { connect(device.id) }
        }
        refreshPeers()
        return added
    }

    fun forgetPeer(peerId: String) {
        links[peerId]?.close()
        store.remove(peerId)
        refreshPeers()
    }
}

class PairSession(
    val reader: BufferedReader,
    val writer: BufferedWriter,
    val closer: () -> Unit,
    val secret: ByteArray,
    val peer: PairedPeer,
    val code: String,
) {
    fun sendConfirm() = synchronized(writer) {
        writer.write(JSONObject().put("type", "PAIR_CONFIRM").put("mac", Crypto.hmac(secret, "confirm:$code")).toString() + "\n")
        writer.flush()
    }
}

/** 桌面端真实系统名，别写死 Windows——macOS / Linux 装同一个包也得说对。 */
private fun desktopOs(): String {
    val name = System.getProperty("os.name").orEmpty().trim()
    val version = System.getProperty("os.version").orEmpty().trim()
    return listOf(name, version).filter { it.isNotBlank() }.joinToString(" ")
}

private fun desktopBrand(): String {
    val name = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        name.contains("win") -> "Windows"
        name.contains("mac") || name.contains("darwin") -> "macOS"
        name.contains("linux") -> "Linux"
        else -> System.getProperty("os.name").orEmpty()
    }
}
