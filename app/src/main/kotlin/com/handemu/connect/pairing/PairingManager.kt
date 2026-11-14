package com.handemu.connect.pairing

import android.content.Context
import android.net.wifi.WifiManager
import com.handemu.connect.DLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class PairingManager(
    private val context: Context,
    private val ownerProvider: () -> String = { "local" },
) {
    companion object {
        const val DISCOVERY_PORT = 47821
        const val DISCOVERY_PORT_V6 = 47822
        private const val PROTOCOL = "demu-pair-v1"
        private const val IPV6_GROUP = "ff02::1:9"
    }

    private val identity = DeviceIdentity(context)
    private val store = PeerStore(context)
    private val _state = MutableStateFlow(PairingUiState())
    val state = _state.asStateFlow()
    private val _peers = MutableStateFlow(store.load())
    val peers = _peers.asStateFlow()

    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val discovered = ConcurrentHashMap<String, DiscoveredPeer>()
    private var discoveryJob: Job? = null
    private var serverJob: Job? = null
    private var listenerSocket: DatagramSocket? = null
    private var senderSocket: DatagramSocket? = null
    private var v6ListenerSocket: MulticastSocket? = null
    private var v6SenderSocket: MulticastSocket? = null
    private var serverSocket: ServerSocket? = null
    private var serverSocket6: ServerSocket? = null
    private var serverPort = 0
    private var serverPort6 = 0
    private var multicastLock: WifiManager.MulticastLock? = null
    private var session: PairSession? = null
    private val busy = AtomicBoolean(false)
    private var started = false

    fun loadPeers(): List<PairedPeer> = _peers.value

    fun moveLocalTo(owner: String) {
        store.moveLocalTo(owner)
        _peers.value = store.load()
    }

    fun start() {
        if (started) return
        started = true
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        startServer()
        scope.launch {
            delay(120)
            startDiscovery()
        }
    }

    fun stop() {
        if (!started) return
        started = false
        session?.close()
        session = null
        busy.set(false)
        discoveryJob?.cancel()
        serverJob?.cancel()
        listenerSocket?.close()
        senderSocket?.close()
        v6SenderSocket?.close()
        v6ListenerSocket?.close()
        serverSocket?.close()
        serverSocket6?.close()
        listenerSocket = null
        senderSocket = null
        v6SenderSocket = null
        v6ListenerSocket = null
        serverSocket = null
        serverSocket6 = null
        multicastLock?.let { lock -> if (lock.isHeld) lock.release() }
        multicastLock = null
        scope.cancel()
        discovered.clear()
        _state.value = PairingUiState()
    }

    fun refresh() {
        discovered.clear()
        publishNearby()
        if (!started) start()
    }

    fun requestPair(peer: DiscoveredPeer) {
        if (!busy.compareAndSet(false, true)) return
        session?.close()
        session = null
        scope.launch {
            try {
                _state.update {
                    it.copy(
                        phase = PairPhase.Connecting,
                        peerName = peer.name,
                        message = "",
                        paired = null,
                    )
                }

                val ephemeral = PairCrypto.newKeyPair()
                val nonceA = PairCrypto.randomNonce()
                val target = peer.address ?: InetAddress.getByName(peer.ip)
                val targetPort = if (target is Inet6Address && peer.port6 > 0) peer.port6 else peer.port
                val socket = Socket()
                socket.connect(InetSocketAddress(target, targetPort), 6_000)
                socket.soTimeout = 60_000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))

                val request = JSONObject()
                    .put("type", "PAIR_REQ")
                    .put("protocol", PROTOCOL)
                    .put("id", identity.id)
                    .put("name", identity.name)
                    .put("pub", identity.publicKey)
                    .put("epub", PairCrypto.encodePublic(ephemeral.public))
                    .put("nonce", nonceA)
                    .put("port", serverPort)
                    .put("port6", serverPort6)

                writer.write(request.toString() + "\n")
                writer.flush()

                val line = reader.readLine() ?: error("对方未响应")
                val response = JSONObject(line)
                if (response.optString("type") != "PAIR_RESP") error("配对响应无效")

                val peerPublic = PairCrypto.decodePublic(response.getString("pub"))
                val peerEphemeral = PairCrypto.decodePublic(response.getString("epub"))
                val nonceB = response.getString("nonce")
                val secret = PairCrypto.sharedSecret(ephemeral.private, peerEphemeral)
                val code = PairCrypto.pairingCode(secret, nonceA, nonceB)
                val peerDevice = PairedPeer(
                    id = response.optString("id", peer.id),
                    name = response.optString("name", peer.name),
                    publicKey = PairCrypto.normalizePublic(response.getString("pub")),
                    lastIp = peer.ip,
                    lastPort = targetPort,
                    pairedAt = System.currentTimeMillis(),
                    owner = ownerProvider(),
                )

                session = PairSession(socket, reader, writer, secret, peerDevice, code)
                _state.update {
                    it.copy(
                        phase = PairPhase.Confirm,
                        code = code,
                        peerName = peerDevice.name,
                        message = "",
                        paired = null,
                    )
                }
            } catch (error: Exception) {
                session?.close()
                session = null
                busy.set(false)
                _state.update {
                    it.copy(
                        phase = PairPhase.Error,
                        message = error.message ?: "配对失败",
                    )
                }
            }
        }
    }

    fun confirm() {
        val current = session ?: return
        scope.launch {
            try {
                _state.update { it.copy(phase = PairPhase.Waiting) }
                current.sendConfirm()

                val line = current.reader.readLine() ?: error("对方未确认")
                val message = JSONObject(line)
                if (message.optString("type") != "PAIR_CONFIRM") error("确认消息无效")
                if (!PairCrypto.verifyHmac(
                        current.secret,
                        "confirm:${current.code}",
                        message.getString("mac"),
                    )
                ) {
                    error("确认码校验失败")
                }

                store.upsert(current.peer)
                _peers.value = store.load()
                _state.update {
                    it.copy(
                        phase = PairPhase.Success,
                        paired = current.peer,
                        message = "已保存配对设备",
                    )
                }
                current.close()
                session = null
                busy.set(false)
            } catch (error: Exception) {
                current.close()
                session = null
                busy.set(false)
                _state.update {
                    it.copy(
                        phase = PairPhase.Error,
                        message = error.message ?: "配对失败",
                    )
                }
            }
        }
    }

    fun cancel() {
        session?.close()
        session = null
        busy.set(false)
        _state.update {
            it.copy(
                phase = PairPhase.Idle,
                code = "",
                peerName = "",
                message = "",
                paired = null,
            )
        }
    }

    private fun startServer() {
        scope.launch {
            // IPv4 监听
            runCatching { ServerSocket(0) }.onSuccess { socket ->
                serverSocket = socket
                serverPort = socket.localPort
                serverJob = acceptLoop(socket)
            }
            // IPv6 监听（双栈设备上也能接受 v4-mapped 连接）
            runCatching {
                ServerSocket(0, 50, InetAddress.getByName("::"))
            }.onSuccess { socket ->
                if (socket.localPort != serverPort) {
                    serverSocket6 = socket
                    serverPort6 = socket.localPort
                    acceptLoop(socket)
                } else {
                    runCatching { socket.close() }
                }
            }
            if (serverPort == 0 && serverPort6 == 0) {
                _state.update {
                    it.copy(phase = PairPhase.Error, message = "无法启动配对服务：没有可用的监听端口")
                }
            }
        }
    }

    private fun acceptLoop(socket: ServerSocket): Job = scope.launch {
        while (isActive) {
            val client = try {
                socket.accept()
            } catch (_: Exception) {
                break
            }
            launch { handleIncoming(client) }
        }
    }

    private suspend fun handleIncoming(socket: Socket) {
        if (session != null || !busy.compareAndSet(false, true)) {
            socket.close()
            return
        }
        try {
            socket.soTimeout = 60_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
            val line = reader.readLine() ?: error("空配对请求")
            val request = JSONObject(line)
            if (request.optString("type") != "PAIR_REQ") error("配对请求类型无效")

            val peerId = request.getString("id")
            val peerName = request.optString("name", "Android 设备")
            val peerPublicText = request.getString("pub")
            val peerEphemeralText = request.getString("epub")
            val nonceA = request.getString("nonce")
            val peerPort = if (socket.inetAddress is Inet6Address) {
                request.optInt("port6", request.optInt("port"))
            } else {
                request.optInt("port")
            }

            val ephemeral = PairCrypto.newKeyPair()
            val nonceB = PairCrypto.randomNonce()
            val secret = PairCrypto.sharedSecret(
                ephemeral.private,
                PairCrypto.decodePublic(peerEphemeralText),
            )
            val code = PairCrypto.pairingCode(secret, nonceA, nonceB)
            val peer = PairedPeer(
                id = peerId,
                name = peerName,
                publicKey = PairCrypto.normalizePublic(peerPublicText),
                lastIp = socket.inetAddress?.hostAddress ?: "",
                lastPort = peerPort,
                pairedAt = System.currentTimeMillis(),
                owner = ownerProvider(),
            )

            val response = JSONObject()
                .put("type", "PAIR_RESP")
                .put("protocol", PROTOCOL)
                .put("id", identity.id)
                .put("name", identity.name)
                .put("pub", identity.publicKey)
                .put("epub", PairCrypto.encodePublic(ephemeral.public))
                .put("nonce", nonceB)

            writer.write(response.toString() + "\n")
            writer.flush()

            session = PairSession(socket, reader, writer, secret, peer, code)
            _state.update {
                it.copy(
                    phase = PairPhase.Confirm,
                    code = code,
                    peerName = peerName,
                    message = "",
                    paired = null,
                )
            }
        } catch (error: Exception) {
            session?.close()
            session = null
            busy.set(false)
            socket.close()
            _state.update {
                it.copy(phase = PairPhase.Error, message = error.message ?: "配对请求处理失败")
            }
        }
    }

    private fun startDiscovery() {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        try {
            multicastLock = wifiManager?.createMulticastLock("demu-pairing")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            multicastLock = null
        }

        discoveryJob = scope.launch {
            // IPv4 广播监听。失败不阻塞 IPv6-only 网络。
            val v4 = runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(DISCOVERY_PORT))
                    soTimeout = 1_200
                }
            }.onFailure {
                DLog.i(context, "IPv4 discovery bind failed: ${it.message}")
            }.getOrNull()
            listenerSocket = v4

            val v6 = startIpv6Discovery()
            val sender = runCatching { DatagramSocket().apply { broadcast = true } }.getOrNull()
            senderSocket = sender
            v6SenderSocket = runCatching {
                MulticastSocket().apply {
                    timeToLive = 1
                    loopbackMode = false
                }
            }.getOrNull()

            if (v4 == null && v6 == null) {
                _state.update {
                    it.copy(phase = PairPhase.Error, message = "无法监听局域网：IPv4/IPv6 都不可用")
                }
                return@launch
            }

            launch {
                while (isActive) {
                    val bytes = identityPayload()
                    sender?.let { sendIpv4Identity(it, bytes) }
                    v6SenderSocket?.let { sendIpv6Identity(it, bytes) }
                    delay(2_000)
                }
            }

            v6?.let { socket ->
                launch { receiveLoop(socket) }
            }
            v4?.let { socket -> receiveLoop(socket) }
        }
    }

    private fun startIpv6Discovery(): MulticastSocket? {
        val interfaces = ipv6Interfaces()
        if (interfaces.isEmpty()) {
            DLog.i(context, "IPv6 discovery: no multicast IPv6 interface")
            return null
        }
        return runCatching {
            val group = InetAddress.getByName(IPV6_GROUP)
            val socket = MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(DISCOVERY_PORT_V6))
                soTimeout = 1_200
                timeToLive = 1
            }
            interfaces.forEach { network ->
                runCatching {
                    socket.joinGroup(InetSocketAddress(group, DISCOVERY_PORT_V6), network)
                }.onFailure {
                    DLog.i(context, "IPv6 joinGroup failed on ${network.name}: ${it.message}")
                }
            }
            v6ListenerSocket = socket
            socket
        }.onFailure {
            DLog.i(context, "IPv6 discovery bind failed: ${it.message}")
        }.getOrNull()
    }

    private fun ipv6Interfaces(): List<NetworkInterface> = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces()).filter { network ->
            network.isUp && !network.isLoopback && network.supportsMulticast &&
                network.interfaceAddresses.any { it.address is Inet6Address }
        }
    }.getOrDefault(emptyList())

    private fun receiveLoop(socket: DatagramSocket) {
        while (isActive) {
            try {
                val packet = DatagramPacket(ByteArray(2048), 2048)
                socket.receive(packet)
                handleIdentity(packet)
            } catch (_: SocketTimeoutException) {
                // 周期性重试
            } catch (_: SocketException) {
                break
            } catch (_: Exception) {
                // 单个坏包不影响发现
            }
        }
    }

    private fun identityPayload(): ByteArray = JSONObject()
        .put("type", "identity")
        .put("protocol", PROTOCOL)
        .put("id", identity.id)
        .put("name", identity.name)
        .put("pub", identity.publicKey)
        .put("port", serverPort)
        .put("port6", serverPort6)
        .toString()
        .toByteArray(Charsets.UTF_8)

    private fun sendIpv4Identity(sender: DatagramSocket, bytes: ByteArray) {
        broadcastAddresses().forEach { address ->
            try {
                sender.send(DatagramPacket(bytes, bytes.size, address, DISCOVERY_PORT))
            } catch (_: Exception) {
                // 某些网络接口不允许广播
            }
        }
    }

    private fun sendIpv6Identity(sender: MulticastSocket, bytes: ByteArray) {
        val group = runCatching { InetAddress.getByName(IPV6_GROUP) }.getOrNull() ?: return
        ipv6Interfaces().forEach { network ->
            runCatching {
                sender.networkInterface = network
                sender.send(DatagramPacket(bytes, bytes.size, group, DISCOVERY_PORT_V6))
            }.onFailure {
                DLog.i(context, "IPv6 send failed on ${network.name}: ${it.message}")
            }
        }
    }

    private fun handleIdentity(packet: DatagramPacket) {
        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (json.optString("type") != "identity") return

        val peerId = json.optString("id")
        if (peerId.isBlank() || peerId == identity.id) return
        val port = json.optInt("port")
        val port6 = json.optInt("port6")
        if (port <= 0 && port6 <= 0) return

        val ip = packet.address?.hostAddress ?: return
        discovered[peerId] = DiscoveredPeer(
            id = peerId,
            name = json.optString("name", "Android 设备"),
            publicKey = json.optString("pub"),
            ip = ip,
            port = port,
            port6 = port6,
            address = packet.address,
        )
        publishNearby()
    }

    private fun publishNearby() {
        _state.update {
            it.copy(nearby = discovered.values.sortedBy { peer -> peer.name })
        }
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val addresses = LinkedHashSet<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val network = interfaces.nextElement()
                if (!network.isUp || network.isLoopback) continue
                for (interfaceAddress in network.interfaceAddresses) {
                    val broadcast = interfaceAddress.broadcast
                    if (broadcast is Inet4Address) addresses.add(broadcast)
                }
            }
        } catch (_: Exception) {
            // 忽略接口枚举失败
        }
        addresses.add(InetAddress.getByName("255.255.255.255"))
        return addresses.toList()
    }

    private class PairSession(
        val socket: Socket,
        val reader: BufferedReader,
        val writer: BufferedWriter,
        val secret: ByteArray,
        val peer: PairedPeer,
        val code: String,
    ) {
        fun sendConfirm() {
            val message = JSONObject()
                .put("type", "PAIR_CONFIRM")
                .put("mac", PairCrypto.hmac(secret, "confirm:$code"))
            writer.write(message.toString() + "\n")
            writer.flush()
        }

        fun close() {
            runCatching { socket.close() }
        }
    }
}
