package com.handemu.connect.pairing

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import com.handemu.connect.DLog
import com.handemu.connect.account.DemuCloudDevice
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
import org.json.JSONArray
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

/** 链路走的是局域网直连还是公网中继，用于界面上的小标签。 */
enum class LinkMode(val label: String) {
    Lan("局域网"),
    P2p("直连"),
    Turn("UDP 中继"),
    Relay("中继"),
}

class PairingManager(
    private val context: Context,
    private val ownerProvider: () -> String = { "local" },
) {
    companion object {
        /** 电脑通过 adb forward 连进来的固定端口。 */
        const val USB_PORT = 47822

        const val DISCOVERY_PORT = 47821
        const val DISCOVERY_PORT_V6 = 47822
        private const val PROTOCOL = "demu-pair-v1"
        private const val IPV6_GROUP = "ff02::1:9"
        private const val NSD_TYPE_V4 = "_demu-pair._tcp."
        private const val NSD_TYPE_V6 = "_demu-pair6._tcp."
    }

    private val identity = DeviceIdentity(context)
    private val store = PeerStore(context)
    private val permissions = PeerPermissionStore(context)
    /** 本机对每台设备的授权（权威值，只有它能决定「允不允许」）。 */
    private val _grants = MutableStateFlow(permissions.loadAll())
    val grants = _grants.asStateFlow()
    /** 对端上报给我的授权（只用于界面提示「本机能不能对他做某事」）。 */
    private val _peerGrants = MutableStateFlow<Map<String, Set<PeerPermission>>>(emptyMap())
    val peerGrants = _peerGrants.asStateFlow()
    private val _state = MutableStateFlow(PairingUiState())
    val state = _state.asStateFlow()
    private val _peers = MutableStateFlow(store.load())
    val peers = _peers.asStateFlow()
    /** 亮屏 3 秒一次心跳（原样），息屏 20 秒一次。 */
    private val HEARTBEAT_AWAKE_MS = 3_000L
    private val HEARTBEAT_IDLE_MS = 20_000L

    private fun interactive(): Boolean = runCatching {
        (context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive ?: true
    }.getOrDefault(true)

    /** 用户打开设备页时立刻问一轮「你还在吗」，省得看到的是几秒前的旧状态。 */
    fun refreshPresence() {
        links.forEach { (_, session) ->
            runCatching { session.send(JSONObject().put("type", "PING")) }
        }
    }

    private val _connected = MutableStateFlow<Set<String>>(emptySet())
    val connected = _connected.asStateFlow()
    private val _remoteInfo = MutableStateFlow(loadRemoteInfo())
    val remoteInfo = _remoteInfo.asStateFlow()
    private val links = ConcurrentHashMap<String, LinkSession>()
    private val reconnectAttempts = ConcurrentHashMap<String, Long>()
    // 收到对端任意一行的时刻（elapsedRealtime），用来识别「socket 还在、对端已经没了」。
    private val lastSeen = ConcurrentHashMap<String, Long>()

    // 中继：跨公网时由服务器把两条 TCP 拼成一条，tag 区分链路与各类数据流。
    private val relaySockets = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private val relayAttempts = ConcurrentHashMap<String, Long>()
    private val _selfRelay = MutableStateFlow(false)
    /** 本机是否成功连上中继（对方要看到你在线，你这一端必须先连得上）。 */
    val selfRelay = _selfRelay.asStateFlow()
    private val _relayReachable = MutableStateFlow<Set<String>>(emptySet())
    /** 通过公网中继能看到的在线设备（不在同一局域网时也能显示在线）。 */
    val relayReachable = _relayReachable.asStateFlow()
    private var relayPresenceJob: Job? = null
    private val _linkStatus = MutableStateFlow<Map<String, String>>(emptyMap())
    /** 每个设备当前为什么没连上（给界面显示，省得用户只能猜）。 */
    val linkStatus = _linkStatus.asStateFlow()
    private fun statusOf(peerId: String, text: String) {
        _linkStatus.update { if (text.isBlank()) it - peerId else it + (peerId to text) }
    }

    /** 连接尝试留痕：每一步都必须留下结果，不允许静默跳过。 */
    private val _trace = MutableStateFlow<List<String>>(emptyList())
    val connectTrace = _trace.asStateFlow()
    /** 诊断页用的结构化记录：时间、阶段、结果、原因，按设备分组显示。 */
    data class DiagEvent(
        val at: Long,
        val peerId: String,
        val peerName: String,
        val step: String,
        val result: String,
        val reason: String,
    )

    private val _diag = MutableStateFlow<List<DiagEvent>>(emptyList())
    val diagnostics = _diag.asStateFlow()

    private fun trace(peerId: String, step: String, result: String, reason: String = "") {
        val name = _peers.value.firstOrNull { it.id == peerId }?.name ?: peerId.take(6)
        _diag.update {
            (it + DiagEvent(System.currentTimeMillis(), peerId, name, step, result, reason)).takeLast(400)
        }
        val line = buildString {
            append(android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis()))
            append(" [").append(step).append("] ").append(result)
            if (reason.isNotBlank()) append(" · ").append(reason)
        }
        DLog.i(context, "connect[$peerId] $step $result ${reason}")
        _trace.update { (it + line).takeLast(80) }
    }

    /** 诊断页顶部的本机网络快照。 */
    fun localHint(): String = runCatching {
        val wifi = if (isOnWifi()) "Wi-Fi" else "移动网络"
        val lan = NetAddresses.lanIPv4().joinToString(", ").ifBlank { "无" }
        val v6 = NetAddresses.globalIPv6().joinToString(", ").ifBlank { "无" }
        "$wifi | 局域网 IPv4: $lan | 公网 IPv6: $v6 | 端口 $serverPort/$serverPort6"
    }.getOrDefault("网络信息读取失败")

    private val _p2pInfo = MutableStateFlow<Map<String, String>>(emptyMap())
    /** P2P 打洞探测结论：能直连 / 打不通（对称 NAT）。 */
    val p2pInfo = _p2pInfo.asStateFlow()
    private val peerCandidates = ConcurrentHashMap<String, List<String>>()
    private val p2pSessions = ConcurrentHashMap<String, P2pProbeSession>()

    private val _linkModes = MutableStateFlow<Map<String, LinkMode>>(emptyMap())
    /** 每条已建立链路的实际通路：局域网直连还是公网中继。 */
    val linkModes = _linkModes.asStateFlow()

    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val discovered = ConcurrentHashMap<String, DiscoveredPeer>()
    private var discoveryJob: Job? = null
    private var serverJob: Job? = null
    private var listenerSocket: DatagramSocket? = null
    private var senderSocket: DatagramSocket? = null
    private var v6ListenerSocket: MulticastSocket? = null
    private var v6SenderSocket: MulticastSocket? = null
    private var serverSocket: ServerSocket? = null

    /**
     * USB 专用监听口。这里必须是固定端口：电脑端靠 `adb forward tcp:47822 tcp:47822`
     * 把数据线变成一条本地 TCP，端口号如果随机就没法预先映射。
     */
    private var usbSocket: ServerSocket? = null
    private var serverSocket6: ServerSocket? = null
    private var serverPort = 0
    private var serverPort6 = 0
    private var multicastLock: WifiManager.MulticastLock? = null
    private var nsdManager: NsdManager? = null
    private val nsdRegistrations = mutableListOf<NsdManager.RegistrationListener>()
    private val nsdDiscoveries = mutableListOf<NsdManager.DiscoveryListener>()
    private var session: PairSession? = null
    private val busy = AtomicBoolean(false)
    private var started = false
    /** 删除设备后通知外部（登录时同时删云端记录）。 */
    var onPeerRemoved: ((String) -> Unit)? = null

    // 文件、剪贴板、短信等多个上层协议共用同一条链路，按注册顺序分发。
    private val linkMessageHandlers = java.util.concurrent.CopyOnWriteArrayList<(String, JSONObject) -> Unit>()
    private val linkConnectedListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
    private val linkDisconnectedListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()

    private fun handleP2pMessage(peerId: String, message: JSONObject) {
        if (message.optString("type") != "P2P_CANDIDATES") return
        val list = mutableListOf<String>()
        message.optString("public").takeIf { it.isNotBlank() }?.let { list += it }
        listOf("publics", "v6").forEach { key ->
            message.optJSONArray(key)?.let { array ->
                for (index in 0 until array.length()) {
                    array.optString(index).takeIf { it.isNotBlank() }?.let { list += it }
                }
            }
        }
        message.optJSONArray("hosts")?.let { array ->
            for (index in 0 until array.length()) {
                array.optString(index).takeIf { it.isNotBlank() }?.let { list += it }
            }
        }
        if (list.isNotEmpty()) peerCandidates[peerId] = list.distinct()
    }

    fun addLinkMessageHandler(handler: (String, JSONObject) -> Unit) {
        linkMessageHandlers.add(handler)
    }

    fun addLinkConnectedListener(listener: (String) -> Unit) {
        linkConnectedListeners.add(listener)
    }

    fun addLinkDisconnectedListener(listener: (String) -> Unit) {
        linkDisconnectedListeners.add(listener)
    }

    fun sendToAll(message: JSONObject): Int = connectedPeers().count { sendToPeer(it, message) }

    fun connectedPeers(): List<String> = links.keys.toList()

    /** 对方能不能对我做这件事。只有这个判断有权威性，功能入口和协议拦截都走它。 */
    fun isAllowed(peerId: String, permission: PeerPermission): Boolean {
        val granted = _grants.value[peerId] ?: PeerPermission.defaults()
        if (permission !in granted) return false
        // 前置权限没开时，后置权限一律视为没开：允许「控制」但关了「查看」是自相矛盾的状态。
        val required = permission.dependsOn ?: return true
        if (required in granted) return true
        return required.defaultGranted && _grants.value[peerId] == null
    }

    /** 我能不能对对方做这件事（读对端上报的授权，仅用于界面提示）。 */
    fun canUse(peerId: String, permission: PeerPermission): Boolean {
        val granted = _peerGrants.value[peerId] ?: PeerPermission.defaults()
        if (permission !in granted) return false
        val required = permission.dependsOn ?: return true
        if (required in granted) return true
        // 对端还没上报过授权时按默认值处理，避免刚连接就整片变灰。
        return _peerGrants.value[peerId] == null && required.defaultGranted
    }

    /** 关掉某个权限时要连带回收的下游权限。 */
    private fun dependents(permission: PeerPermission): Set<PeerPermission> =
        PeerPermission.values().filter { it.dependsOn == permission }.toSet()

    fun grantOf(peerId: String): Set<PeerPermission> =
        _grants.value[peerId] ?: PeerPermission.defaults()

    fun setAllowed(peerId: String, permission: PeerPermission, allowed: Boolean) {
        val current = grantOf(peerId).toMutableSet()
        if (allowed) {
            // 打开后置权限必须有前置：例如开「远程控制」顺手把「屏幕共享」带上，否则打开了也不生效。
            permission.dependsOn?.let { current += it }
            current += permission
        } else {
            current -= permission
            // 关掉前置要连带关掉下游，不允许「不能看但能控制」这种残留状态。
            dependents(permission).forEach { current -= it }
        }
        permissions.save(peerId, current)
        _grants.update { it + (peerId to current.toSet()) }
        // 立刻把新授权推给对方：对方界面上的入口要紧跟着变灰/变亮，不能等下次握手。
        pushGrants(peerId)
        // 本机也要当场响应：刚关掉的权限，正在进行的会话必须立刻中断。
        localGrantListeners.toList().forEach { listener ->
            runCatching { listener(peerId, current.toSet()) }
        }
        trace(
            peerId,
            "权限",
            if (allowed) "允许「${permission.title}」" else "关闭「${permission.title}」",
        )
        com.handemu.connect.history.ConnectionLog.add(
            peerId,
            com.handemu.connect.history.ConnectionLog.Kind.Grant,
            if (allowed) "允许「${permission.title}」" else "关闭「${permission.title}」",
        )
    }

    private fun grantsPayload(peerId: String): JSONArray =
        PeerPermission.toArray(grantOf(peerId))

    private fun pushGrants(peerId: String) {
        runCatching {
            sendToPeer(peerId, JSONObject().put("type", "GRANTS").put("grants", grantsPayload(peerId)))
        }
    }

    private fun applyPeerGrants(peerId: String, array: JSONArray?) {
        if (array == null) return
        val parsed = PeerPermission.parse(array)
        if (_peerGrants.value[peerId] == parsed) return
        _peerGrants.update { it + (peerId to parsed) }
        // 对方收紧了权限（比如关掉了远程控制），正在进行的控制要立刻停，不能靠超时。
        peerGrantListeners.toList().forEach { listener ->
            runCatching { listener(peerId, parsed) }
        }
    }

    private val peerGrantListeners = java.util.concurrent.CopyOnWriteArrayList<(String, Set<PeerPermission>) -> Unit>()

    fun addPeerGrantsListener(listener: (String, Set<PeerPermission>) -> Unit) {
        peerGrantListeners += listener
    }

    private val localGrantListeners = java.util.concurrent.CopyOnWriteArrayList<(String, Set<PeerPermission>) -> Unit>()

    /** 本机改了某台设备的授权：正在进行的投屏/控制要据此立刻收尾。 */
    fun addLocalGrantsListener(listener: (String, Set<PeerPermission>) -> Unit) {
        localGrantListeners += listener
    }

    fun loadPeers(): List<PairedPeer> = _peers.value

    /** 只把“别的设备”端上界面：本机自己被云端表带进来过一次，看起来像一台离线设备。 */
    private fun reloadPeers() {
        _peers.value = store.load().filterNot { it.id == identity.id }
    }

    fun removePeer(peerId: String) {
        links.remove(peerId)?.close()
        store.remove(peerId)
        // 设备解绑了就必须把授权一起抹掉：否则下次同一台设备重新配对，
        // 会连「远程控制」这种一次性授权也一起继承过来。
        permissions.clear(peerId)
        _grants.update { it - peerId }
        _peerGrants.update { it - peerId }
        discovered.remove(peerId)
        _connected.value = _connected.value - peerId
        reloadPeers()
        publishNearby()
        onPeerRemoved?.invoke(peerId)
    }

    fun moveLocalTo(owner: String) {
        store.moveLocalTo(owner)
        reloadPeers()
    }

    /** 合并账户云端设备表；只补本地没有的，不覆盖本机已有的最新地址/公钥。 */
    /**
     * 自己在云端的那条记录：同账号的其它设备只有拉到这条，才认识本机，
     * 否则会把本机当陌生设备拒掉，「登录即连」就不成立。
     * 不带 IP 也能用——跨网靠 node，局域网靠 mDNS/旧配对记录。
     */
    fun selfCloudDevice(): DemuCloudDevice = DemuCloudDevice(
        id = identity.id,
        name = identity.name,
        publicKey = identity.publicKey,
        lastIp = "",
        lastPort = serverPort,
        pairedAt = 0L,
        node = runCatching { IrohLink.nodeId() }.getOrNull().orEmpty(),
    )

    fun mergeCloudDevices(devices: List<DemuCloudDevice>) {
        val owner = ownerProvider()
        var changed = false
        devices.forEach { device ->
            // 云端设备表里可能包含“本机”，把它当配对设备会造成自己连自己：
            // 局域网连到自己的 IP、中继配对自己被服务器拒（ERR bad-pair）。
            if (device.id == identity.id) return@forEach
            val existing = store.load().firstOrNull { it.id == device.id }
            if (existing == null) {
                store.upsert(
                    PairedPeer(
                        id = device.id,
                        name = device.name,
                        publicKey = device.publicKey,
                        lastIp = device.lastIp,
                        lastPort = device.lastPort,
                        pairedAt = device.pairedAt,
                        owner = owner,
                    )
                )
                changed = true
            } else if (existing.owner == "local" && owner != "local") {
                store.assignOwner(existing.id, owner)
                changed = true
            }
        }
        if (changed) {
            reloadPeers()
            // 账户表是后到的：这些设备可能早就挂在中继上（ONLINE 事件在合并之前就发过了），
            // 不补这一次尝试，它们就永远只有「在线」、电量网络停在「正在同步」。
            val online = _relayReachable.value
            if (online.isNotEmpty()) {
                store.load().filter { it.id in online && it.publicKey.isNotBlank() }
                    .forEach { tryRelayLink(it) }
            }
        }
    }

    fun start() {
        if (started) return
        started = true
        // 历史脏数据：本机曾把自己当成一台配对设备存进本地表，这里一次性清掉。
        runCatching { store.remove(identity.id) }
        reloadPeers()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        startServer()
        startRelayPresence()
        startKeepAlive()
        addLinkMessageHandler { peerId, message -> handleP2pMessage(peerId, message) }
        // 跨网：iroh 入站连接不再是只回 PONG 的哑管道，直接当一条普通链路处理。
        // 这样桌面端拨过来走的就是和局域网完全相同的握手与业务分发。
        IrohLink.controlHandler = { chan, handle ->
            scope.launch {
                val socket = IrohSocket(chan, handle, ownsConnection = true)
                rememberSocketMode(socket, LinkMode.P2p)
                runCatching { handleIncoming(socket) }
                    .onFailure {
                        DLog.i(context, "iroh link failed: ${it.message}")
                        runCatching { socket.close() }
                    }
            }
        }
        // 桌面端要画面时会在同一条连接上现开流，这里把它当成普通数据连接分派。
        IrohLink.streamHandler = { handle, chan ->
            scope.launch {
                val socket = IrohSocket(chan, handle)
                runCatching { handleIncoming(socket) }
                    .onFailure {
                        DLog.i(context, "iroh stream failed: ${it.message}")
                        runCatching { socket.close() }
                    }
            }
        }
        registerNetworkCallback()
        scope.launch {
            delay(150)
            startDiscovery()
            delay(300)
            startNsd()
            delay(700)
            // 冷启动就直接连：直连和中继并行，不等广播、不等对方上线事件。
            store.load().forEach { peer -> runCatching { connectNow(peer) } }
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
        relayPresenceJob?.cancel()
        relayPresenceJob = null
        networkCallback?.let { callback ->
            (context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
                ?.let { runCatching { it.unregisterNetworkCallback(callback) } }
        }
        networkCallback = null
        standby.values.forEach { runCatching { it.close() } }
        standby.clear()
        relaySockets.forEach { runCatching { it.close() } }
        relaySockets.clear()
        _relayReachable.value = emptySet()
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
        stopNsd()
        scope.cancel()
        links.values.forEach { it.close() }
        links.clear()
        _connected.value = emptySet()
        _linkModes.value = emptyMap()
        discovered.clear()
        _state.value = PairingUiState()
    }

    fun refresh() {
        discovered.clear()
        publishNearby()
        if (!started) start()
        // 回到前台时立即重连一次，不必等保活循环的下一拍。
        store.load().forEach { peer -> if (links[peer.id] == null) runCatching { connectNow(peer) } }
    }

    /** Android 16+ 本地网络权限授予后，重启发现与 NSD，避免启动时绑定失败后一直不可见。 */
    fun refreshAfterPermission() {
        discovered.clear()
        publishNearby()
        if (!started) {
            start()
            return
        }
        discoveryJob?.cancel()
        listenerSocket?.close()
        senderSocket?.close()
        v6SenderSocket?.close()
        v6ListenerSocket?.close()
        listenerSocket = null
        senderSocket = null
        v6SenderSocket = null
        v6ListenerSocket = null
        stopNsd()
        startDiscovery()
        startNsd()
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
                    .put("node", IrohLink.nodeId() ?: "")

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
                reloadPeers()
                _state.update {
                    it.copy(
                        phase = PairPhase.Success,
                        paired = current.peer,
                        message = "已保存配对设备",
                    )
                }
                // 配对用的 TCP 通道已经双向认证，直接升级为信任连接，
                // 不再等下一轮 UDP 发现，否则会短暂显示离线、也拿不到电量。
                startLink(current.peer.id, current.socket, current.reader, current.writer, current.peer.lastPort)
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

    /** 当前是否在 Wi-Fi 上；不在 Wi-Fi 时保存的局域网地址必然失效，直接走中继。 */
    private fun isOnWifi(): Boolean {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    /**
     * 直连和中继一起压：谁先通了算谁的。
     * 之前是「先等直连 6 秒、失败再中继」，跨网时白等 6 秒，体感就是很慢。
     */
    private fun connectNow(peer: PairedPeer) {
        // 自己是自己的“配对设备”纯属脏数据，连它只会绕圈。
        if (peer.id == identity.id) {
            store.remove(peer.id)
            reloadPeers()
            return
        }
        if (links[peer.id] != null) return
        // 同一对端只允许一条在途连接：之前四条路并发抢，链路互相顶掉，
        // 屏幕流跟着一起被打断，看起来就是“卡一下又好了”。
        if (!connectingNow.add(peer.id)) return
        scope.launch {
            var lastReason = ""
            try {
                // 第一级：同网段 IPv4，最好情况，一跳直达。
                if (!isOnWifi()) {
                    trace(peer.id, "局域网", "跳过", "当前不是 Wi-Fi")
                } else if (peer.lastIp.isBlank()) {
                    trace(peer.id, "局域网", "跳过", "没有对方的局域网地址")
                } else {
                    val address = runCatching { InetAddress.getByName(peer.lastIp) }.getOrNull()
                    if (address == null) {
                        trace(peer.id, "局域网", "跳过", "地址解析失败")
                    } else {
                        val began = System.currentTimeMillis()
                        val ok = runCatching {
                            reconnect(
                                DiscoveredPeer(
                                    id = peer.id,
                                    name = peer.name,
                                    publicKey = peer.publicKey,
                                    ip = peer.lastIp,
                                    port = peer.lastPort,
                                    address = address,
                                ),
                            )
                        }.getOrDefault(false)
                        trace(
                            peer.id, "局域网", if (ok) "成功" else "失败",
                            "${System.currentTimeMillis() - began}ms",
                        )
                        if (ok) return@launch
                        lastReason = "局域网不通"
                    }
                }

                // 第二级：公网 IPv6，跨网时没有 NAT，等于免打洞直连。
                // 这里必须重新读一次设备表：上面几级耗时几百毫秒到几秒，
                // 期间对方可能刚好把 IPv6 推过来，用旧快照就会误报「还没拿到对方的 IPv6」。
                val fresh = runCatching {
                    store.load().firstOrNull { it.id == peer.id }
                }.getOrNull() ?: peer
                when {
                    NetAddresses.globalIPv6().isEmpty() -> {
                        trace(peer.id, "IPv6", "跳过", "本机没有公网 IPv6")
                    }
                    fresh.lastIp6.isBlank() -> {
                        trace(peer.id, "IPv6", "跳过", "还没拿到对方的 IPv6")
                        lastReason = "对方 IPv6 未知"
                    }
                    fresh.lastPort6 <= 0 -> {
                        trace(peer.id, "IPv6", "跳过", "还没拿到对方的 IPv6 端口")
                        lastReason = "对方 IPv6 端口未知"
                    }
                    else -> {
                        val target = runCatching { InetAddress.getByName(fresh.lastIp6) }.getOrNull()
                        if (target == null) {
                            trace(peer.id, "IPv6", "跳过", "地址解析失败")
                        } else {
                            val began = System.currentTimeMillis()
                            val ok = runCatching {
                                reconnect(
                                    DiscoveredPeer(
                                        id = peer.id,
                                        name = peer.name,
                                        publicKey = peer.publicKey,
                                        ip = fresh.lastIp,
                                        port = fresh.lastPort,
                                        port6 = fresh.lastPort6,
                                        address = target,
                                    ),
                                    LinkMode.P2p,
                                )
                            }.getOrDefault(false)
                            val cost = System.currentTimeMillis() - began
                            trace(peer.id, "IPv6", if (ok) "成功" else "失败", "${cost}ms")
                            if (ok) return@launch
                            lastReason = if (cost >= 4_000) "IPv6 无响应" else "IPv6 被拒"
                        }
                    }
                }

                // 第三级：iroh。QUIC 走 UDP，能打洞就是真点对点；打不通时落到 iroh relay，
                // 而那个 relay 也是我们自己的机器（122.51.16.195:21180），和 TCP 中继同一台。
                // 既然是同一台服务器，就没有「绕远」的问题：QUIC 多流、无队头阻塞，比 TCP 拼接更好，
                // 所以 relay 也能用，不必非要打洞成功。
                if (peer.node.isBlank()) {
                    trace(peer.id, "iroh", "跳过", "对方没有 iroh node id")
                } else if (!IrohLink.isReady()) {
                    trace(peer.id, "iroh", "跳过", "本机 iroh 未就绪")
                } else {
                    val began = System.currentTimeMillis()
                    val path = runCatching { IrohLink.probe(context, peer.node, 8_000) }.getOrNull()
                    if (path != null) {
                        val socket = runCatching { IrohLink.dialSocket(peer.node) }.getOrNull()
                        val stored = runCatching {
                            store.load().firstOrNull { it.id == peer.id }
                        }.getOrNull()
                        var ok = false
                        if (socket != null && stored != null) {
                            ok = runCatching {
                                linkOver(socket, stored, peer.lastPort, peer.lastIp)
                                links[peer.id] != null
                            }.getOrDefault(false)
                            if (!ok) runCatching { socket.close() }
                        }
                        val cost = System.currentTimeMillis() - began
                        trace(peer.id, "iroh", if (ok) "成功" else "失败", "$cost ms · $path")
                        if (ok) return@launch
                        lastReason = "iroh 握手失败"
                    } else {
                        trace(
                            peer.id, "iroh", "跳过",
                            "${System.currentTimeMillis() - began} ms · ${path ?: "拨号失败"}",
                        )
                        lastReason = if (lastReason.isBlank()) "iroh 没打洞成功" else lastReason
                    }
                }

                // 第四级：UDP 中继。仍然是服务器转发，但没有 TCP 的队头阻塞，
                // 丢包只掉一帧，不会让整条流等重传。
                if (lastReason.isNotBlank()) statusOf(peer.id, lastReason)
                if (tryTurnLink(peer)) return@launch

                // 第五级：TCP 中继，最后的兜底。
                trace(peer.id, "中继", "尝试", lastReason)
                tryRelayLink(peer)
            } finally {
                connectingNow.remove(peer.id)
            }
        }
    }

    private fun tryReconnect(peer: DiscoveredPeer) {
        if (links[peer.id] != null) return
        val now = System.currentTimeMillis()
        val last = reconnectAttempts[peer.id] ?: 0L
        if (now - last < 5_000) return
        reconnectAttempts[peer.id] = now
        scope.launch { reconnect(peer) }
    }

    private val lanUpgradeAttempts = ConcurrentHashMap<String, Long>()
    /** 升级失败后的冷静期：60 秒内不再拿同一条路去撞，避免链路来回跳。 */
    private val upgradeCooldown = ConcurrentHashMap<String, Long>()
    private val upgradeInFlight: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val lastUpgradeTarget = ConcurrentHashMap<String, LinkMode>()

    /** 链路质量排序：数字越小越好。判断“值不值得换路”只看这一张表。 */
    private fun linkRank(mode: LinkMode?): Int = when (mode) {
        LinkMode.Lan -> 0
        LinkMode.P2p -> 1
        LinkMode.Turn -> 2
        LinkMode.Relay -> 3
        null -> 9
    }

    /**
     * 统一的重估入口：所有会影响“该走哪条路”的信号都只叫它。
     *
     * 触发点：本机换网、对端上报设备信息、局域网发现、隧道打通、链路断开、15 秒兜底。
     * 规则只有一条：**有链路时，只要存在严格更好的候选路，就去尝试换过去**；
     * 换路时旧链路一直留着（startLink 里新链路就位后才关旧的），所以对上层是无缝的。
     */
    private fun rethinkLink(peerId: String, reason: String) {
        val stored = store.load().firstOrNull { it.id == peerId } ?: return
        val session = links[peerId]
        if (session == null) {
            connectNow(stored)
            return
        }
        val current = _linkModes.value[peerId] ?: return
        if (upgradeInFlight.contains(peerId)) return
        val now = System.currentTimeMillis()
        if (now < (upgradeCooldown[peerId] ?: 0L)) return

        val candidates = buildList {
            if (isOnWifi() && stored.lastPort > 0 && NetAddresses.sameSubnet(stored.lastIp)) {
                add(LinkMode.Lan)
            }
            if (NetAddresses.globalIPv6().isNotEmpty() && stored.lastIp6.isNotBlank() && stored.lastPort6 > 0) {
                add(LinkMode.P2p)
            }
        }
        val better = candidates.firstOrNull { linkRank(it) < linkRank(current) } ?: return
        attemptUpgrade(stored, better, reason)
    }

    /** 按优先级尝试把链路换成 [target]；成功时旧链路由 startLink 顶替。 */
    private fun attemptUpgrade(peer: PairedPeer, target: LinkMode, reason: String) {
        val now = System.currentTimeMillis()
        if (now - (lanUpgradeAttempts[peer.id] ?: 0L) < 3_000) return
        if (!upgradeInFlight.add(peer.id)) return
        lanUpgradeAttempts[peer.id] = now
        lastUpgradeTarget[peer.id] = target
        scope.launch {
            val dialog = when (target) {
                LinkMode.Lan -> "${peer.lastIp}:${peer.lastPort}"
                LinkMode.P2p -> "${peer.lastIp6}:${peer.lastPort6}"
                else -> ""
            }
            trace(peer.id, target.label, "尝试切换", "$reason · $dialog")
            val ok = try {
                when (target) {
                    LinkMode.Lan -> reconnect(
                        DiscoveredPeer(
                            id = peer.id, name = peer.name, publicKey = peer.publicKey,
                            ip = peer.lastIp, port = peer.lastPort, address = null,
                        ),
                        LinkMode.Lan,
                    )
                    LinkMode.P2p -> reconnect(
                        DiscoveredPeer(
                            id = peer.id, name = peer.name, publicKey = peer.publicKey,
                            ip = peer.lastIp, port = peer.lastPort, port6 = peer.lastPort6,
                            address = runCatching { InetAddress.getByName(peer.lastIp6) }.getOrNull(),
                        ),
                        LinkMode.P2p,
                    )
                    else -> false
                }
            } catch (t: Throwable) {
                DLog.i(context, "link upgrade failed peer=${peer.name} target=$target: ${t.message}")
                false
            } finally {
                upgradeInFlight.remove(peer.id)
            }
            if (ok && _linkModes.value[peer.id] == target) {
                upgradeCooldown.remove(peer.id)
                trace(peer.id, target.label, "切换完成", reason)
            } else {
                // 换不过去就安静 60 秒，期间继续用现有链路，别把好好的连接折腾断。
                upgradeCooldown[peer.id] = System.currentTimeMillis() + 60_000
                trace(peer.id, target.label, "切换失败", "继续用${_linkModes.value[peer.id]?.label ?: "现有链路"}")
            }
        }
    }

    private suspend fun reconnect(peer: DiscoveredPeer, mode: LinkMode = LinkMode.Lan): Boolean {
        val stored = store.load().firstOrNull { it.id == peer.id } ?: return false
        val target = peer.address ?: runCatching { InetAddress.getByName(peer.ip) }.getOrNull()
        val targetPort = if (target is Inet6Address && peer.port6 > 0) peer.port6 else peer.port
        if (target != null && targetPort > 0) {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(target, targetPort), 4_000)
                rememberSocketMode(socket, mode)
                linkOver(socket, stored, targetPort, peer.ip)
                return links[peer.id] != null
            } catch (error: Exception) {
                runCatching { socket.close() }
                DLog.i(context, "trusted reconnect failed peer=${peer.name}: ${error.message}")
            }
        }
        return false
    }

    /** 直连与中继共用的链路握手：发起方发 LINK_HELLO，对方回挑战并校验签名。 */
    private suspend fun linkOver(
        socket: Socket,
        stored: PairedPeer,
        peerPort: Int,
        peerIp: String?,
        keepOnFailure: Boolean = false,
    ) {
        try {
            socket.soTimeout = 8_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
            val nonceA = PairCrypto.randomNonce()
            val hello = JSONObject()
                .put("type", "LINK_HELLO")
                .put("protocol", PROTOCOL)
                .put("id", identity.id)
                .put("name", identity.name)
                .put("pub", identity.publicKey)
                .put("nonce", nonceA)
                .put("port", serverPort)
                .put("port6", serverPort6)
                .put("node", IrohLink.nodeId() ?: IrohLink.awaitNode(3_000) ?: "")
                .put("enc", LinkCrypto.FLAG)
            writer.write(hello.toString() + "\n")
            writer.flush()

            val challengeLine = reader.readLine() ?: error("重连无响应")
            val challenge = JSONObject(challengeLine)
            if (challenge.optString("type") != "LINK_CHALLENGE") error("重连挑战无效")
            val nonceB = challenge.getString("nonce")
            val proof = PairCrypto.sign(identity.privateKey, "link:$nonceA:$nonceB")
            val auth = JSONObject().put("type", "LINK_AUTH").put("proof", proof)
            writer.write(auth.toString() + "\n")
            writer.flush()

            val okLine = reader.readLine() ?: error("重连确认无响应")
            val ok = JSONObject(okLine)
            if (ok.optString("type") != "LINK_OK") error(ok.optString("message", "重连被拒绝"))
            val peerPublic = PairCrypto.decodePublic(stored.publicKey)
            if (!PairCrypto.verify(peerPublic, "link-ok:$nonceA:$nonceB", ok.getString("proof"))) {
                error("对方身份校验失败")
            }

            // 只有对方也回 aead1 才加密：老版本不认识这个字段，链路必须按明文跑完。
            val peerEnc = ok.optString("enc")
            val linkCrypto = if (peerEnc == LinkCrypto.FLAG) {
                runCatching {
                    LinkCrypto.derive(
                        identity.privateKey,
                        LinkCrypto.decodePeerKey(stored.publicKey),
                        nonceA,
                        nonceB,
                    )
                }.getOrNull()
            } else null

            val existing = links[stored.id]
            if (existing != null) {
                // 直连（局域网/P2P）遇到中继链路时顶替它；P2P 也能顶替中继，
                // 但局域网已经是一跳直达，不再被 P2P 换掉，避免来回抖动。
                val upgrading = rankOf(socketKind(socket)) > rankOf(socketKind(existing.socket))
                if (!upgrading) {
                    runCatching { socket.close() }
                    return
                }
                links.remove(stored.id, existing)
                runCatching { existing.close() }
                DLog.i(context, "upgrade relay -> lan peer=${stored.name}")
            }
            if (peerIp != null && peerPort > 0) {
                val isV6 = peerIp.contains(':')
                store.upsert(
                    if (isV6) stored.copy(lastIp6 = peerIp, lastPort6 = peerPort)
                    else stored.copy(lastIp = peerIp, lastPort = peerPort)
                )
                reloadPeers()
            }
            startLink(stored.id, socket, reader, writer, peerPort, linkCrypto)
            DLog.i(context, "link established peer=${stored.name} port=$peerPort relay=${peerIp == null} enc=${linkCrypto != null}")
        } catch (error: Exception) {
            if (!keepOnFailure) runCatching { socket.close() }
            DLog.i(context, "link handshake failed peer=${stored.name}: ${error.message}")
        }
    }

    // ---- 中继 ----

    private fun markRelay(socket: Socket) {
        runCatching { relaySockets.removeIf { it.isClosed } }
        relaySockets.add(socket)
        rememberSocketMode(socket, LinkMode.Relay)
    }

    /**
     * P2P 探针：多源端口问中继要公网映射，把“公网 + 内网网卡”候选发给对方，双方同时打洞。
     * 只探测不承载数据，失败也不影响现有链路。
     */
    private fun runP2pProbe(peerId: String) {
        if (p2pSessions.containsKey(peerId)) return
        val session = P2pProbeSession()
        p2pSessions[peerId] = session
        scope.launch {
            try {
                val publics = session.publicEndpoints()
                val hosts = session.hostCandidates()
                val v6 = session.v6Candidates()
                val message = JSONObject()
                    .put("type", "P2P_CANDIDATES")
                    .put("publics", org.json.JSONArray(publics))
                    .put("hosts", org.json.JSONArray(hosts))
                    .put("v6", org.json.JSONArray(v6))
                if (!sendToPeer(peerId, message)) return@launch
                val deadline = System.currentTimeMillis() + 6_000
                var targets: List<String>? = null
                while (System.currentTimeMillis() < deadline && targets == null) {
                    delay(150)
                    targets = peerCandidates[peerId]
                }
                if (targets == null) {
                    _p2pInfo.update { it + (peerId to "P2P 探测无回应（对端未回候选）") }
                    return@launch
                }
                val result = session.punch(targets, identity.id)
                val text = when {
                    result.hit != null -> "P2P 可直连 · ${result.hit}"
                    result.receivedAny -> "对称 NAT，回包换了端口（改用 UDP 中继）"
                    else -> "P2P 无回包，对端可能不在前台"
                }
                if (result.hit != null) establishTunnel(peerId, session)
                DLog.i(
                    context,
                    "p2p probe peer=$peerId publics=$publics hosts=$hosts v6=$v6 " +
                        "peer=$targets hit=${result.hit} receivedAny=${result.receivedAny}",
                )
                _p2pInfo.update { it + (peerId to text) }
            } catch (t: Throwable) {
                DLog.i(context, "p2p probe failed peer=$peerId: ${t.message}")
            } finally {
                session.close()
                p2pSessions.remove(peerId)
            }
        }
    }

    /**
     * UDP 中继：两端都主动往服务器发包，服务器按会话对转。
     * 对称 NAT 下打洞必失败，但这条路不要求任何一端能被外部主动连上。
     */
    private suspend fun tryTurnLink(peer: PairedPeer): Boolean {
        val stored = store.load().firstOrNull { it.id == peer.id } ?: return false
        val pair = TurnSession.open(identity.id, peer.id) ?: run {
            trace(peer.id, "UDP中继", "失败", "服务器没回 TURN OK")
            return false
        }
        val (socket, server) = pair
        val tunnel = UdpTunnel(socket, server, relayed = true)
        val previous = tunnels.remove(peer.id)
        tunnels[peer.id] = tunnel
        if (previous != null && links[peer.id]?.socket?.let { it is UdpTunnel.TunnelSocket } != true) {
            previous.close()
        }
        tunnel.onNewChannel = { channelId ->
            scope.launch {
                runCatching { handleTunnelData(peer.id, tunnel.openChannel(channelId)) }
            }
        }
        val linkSocket = tunnel.openChannel(0)
        turnSockets.add(linkSocket)
        rememberSocketMode(linkSocket, LinkMode.Turn)
        trace(peer.id, "UDP中继", "尝试", "等待对端也接入")
        // 对端可能还没上来，HELLO 会石沉大海，所以给三轮机会。
        repeat(3) { attempt ->
            if (attempt > 0) delay(1_200)
            runCatching {
                if (identity.id < peer.id) linkOver(linkSocket, stored, 0, null)
                else acceptRelayLink(peer.id, linkSocket)
            }
            if (links[peer.id] != null) {
                trace(peer.id, "UDP中继", "成功", "第 ${attempt + 1} 次握手通过")
                refreshLinkModes()
                return true
            }
            trace(peer.id, "UDP中继", "等待", "第 ${attempt + 1} 次没等到对端")
        }
        tunnels.remove(peer.id, tunnel)
        tunnel.close()
        return false
    }

    /**
     * 打洞成功后，把这条 UDP 通道升格成真正的数据通道。
     * 为什么不能直接 TCP：IPv6 没有 NAT，但路由器和运营商还有状态防火墙，
     * 只有先发出去的那个方向被放行，所以必须沿用打洞出来的 UDP。
     */
    private suspend fun establishTunnel(peerId: String, session: P2pProbeSession) {
        val pair = session.takeTunnel() ?: return
        val stored = store.load().firstOrNull { it.id == peerId } ?: return
        val (socket, remote) = pair
        runCatching { socket.soTimeout = 0 }
        val tunnel = UdpTunnel(socket, remote)
        // 旧隧道如果正扛着当前链路，先留着，等新通道真的接上再关，否则屏幕流会被打断。
        val previous = tunnels.remove(peerId)
        tunnels[peerId] = tunnel
        if (previous != null && links[peerId]?.socket?.let { it is UdpTunnel.TunnelSocket } != true) {
            previous.close()
        }
        tunnel.onNewChannel = { channelId ->
            scope.launch {
                runCatching { handleTunnelData(peerId, tunnel.openChannel(channelId)) }
            }
        }
        val linkSocket = tunnel.openChannel(0)
        p2pSockets.add(linkSocket)
        rememberSocketMode(linkSocket, LinkMode.P2p)
        trace(peerId, "P2P", "隧道就绪", "${remote.address?.hostAddress}:${remote.port}")
        // 角色只按 id 决定，和局域网直连那套一致：小的发 HELLO，大的读。
        // 隧道刚打通时对端可能还没建好，握手会落空，所以给几轮重试，失败也别关这条 socket。
        repeat(30) { attempt ->
            if (attempt > 0) delay(500)
            if (identity.id < peerId) {
                linkOver(linkSocket, stored, 0, null, keepOnFailure = true)
            } else {
                acceptRelayLink(peerId, linkSocket, keepOnFailure = true)
            }
            if (links[peerId] != null) {
                trace(peerId, "P2P", "握手成功", "第 ${attempt + 1} 轮")
                refreshLinkModes()
                return
            }
            if (attempt < 3) trace(peerId, "P2P", "握手重试", "第 ${attempt + 1} 轮无响应")
        }
    }

    /** 局域网链路正常时预建一条空闲中继管道；对端断网时会在这条管上直接开始握手。 */
    private fun keepStandby(peerId: String) {
        if (standby.containsKey(peerId) || links[peerId] == null) return
        if (isTunneled(links[peerId]?.socket ?: return)) return
        scope.launch {
            val socket = runCatching {
                RelayClient.openPair(identity.id, peerId, "standby", 8_000)
            }.getOrNull() ?: run {
                delay(15_000)
                keepStandby(peerId)
                return@launch
            }
            markRelay(socket)
            standby[peerId] = socket
            DLog.i(context, "standby relay pipe ready peer=$peerId")
            // 挂空等对方在断网瞬间从这条管发来 LINK_HELLO。
            try {
                socket.soTimeout = 0
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                val line = reader.readLine() ?: error("standby closed")
                val request = JSONObject(line)
                standby.remove(peerId)
                if (request.optString("type") != "LINK_HELLO") error("standby unexpected: ${request.optString("type")}")
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
                handleLinkIncoming(socket, reader, writer, request)
                DLog.i(context, "standby promoted (acceptor) peer=$peerId")
            } catch (t: Throwable) {
                standby.remove(peerId)
                runCatching { socket.close() }
                DLog.i(context, "standby dropped peer=$peerId: ${t.message}")
            }
        }
    }

    /** 本机断网/链路失效时，优先用待命管道，省掉重新连接中继的时间。 */
    private fun promoteStandby(peerId: String): Boolean {
        val socket = standby.remove(peerId) ?: return false
        val stored = store.load().firstOrNull { it.id == peerId } ?: return false
        if (socket.isClosed) return false
        DLog.i(context, "standby promoted (connector) peer=$peerId")
        scope.launch { linkOver(socket, stored, 0, null) }
        return true
    }

    private val tunnelChannel = java.util.concurrent.atomic.AtomicInteger(2)

    private fun nextTunnelChannel(): Int {
        val value = tunnelChannel.getAndIncrement()
        return 2 + (value % 200)
    }

    /** 这条 socket 是否来自中继（此时对端 IP 是服务器地址，不能拿来做地址校验）。 */
    fun isTunneled(socket: Socket): Boolean = relaySockets.contains(socket)

    /** 当前这条链路是局域网还是中继（给界面和编码参数用）。 */
    fun linkModeOf(peerId: String): LinkMode? = _linkModes.value[peerId]

    /** 这条链路是不是走端到端加密（双方都是新版本才会是 true）。 */
    fun isEncrypted(peerId: String): Boolean = links[peerId]?.encrypted == true

    private fun refreshLinkModes() {
        val previous = _linkModes.value
        runCatching { socketModes.keys.removeIf { it.isClosed } }
        val updated = links.mapValues { (_, session) -> socketKind(session.socket) }
        _linkModes.value = updated
        updated.forEach { (peerId, mode) ->
            if (previous[peerId] != mode) {
                DLog.i(context, "link mode peer=$peerId ${previous[peerId]} -> $mode")
                val name = _peers.value.firstOrNull { it.id == peerId }?.name.orEmpty()
                val detail = if (previous[peerId] == null) {
                    "建立连接 · ${mode.label}"
                } else {
                    "链路切换 ${previous[peerId]?.label} → ${mode.label}"
                }
                com.handemu.connect.history.ConnectionLog.add(
                    peerId, name, com.handemu.connect.history.ConnectionLog.Kind.Connect, detail,
                )
                linkModeListeners.forEach { runCatching { it(peerId, mode) } }
            }
        }
        // 掉线：上一轮有、这一轮没有的设备，记一条断开。
        previous.forEach { (peerId, mode) ->
            if (peerId !in updated) {
                val name = _peers.value.firstOrNull { it.id == peerId }?.name.orEmpty()
                com.handemu.connect.history.ConnectionLog.add(peerId, name, com.handemu.connect.history.ConnectionLog.Kind.Disconnect, "断开连接 · 原链路 ${mode.label}")
            }
        }
    }

    private fun isP2p(socket: Socket): Boolean = p2pSockets.contains(socket)

    private fun socketKind(socket: Socket): LinkMode =
        socketModes[socket] ?: when {
            p2pSockets.contains(socket) -> LinkMode.P2p
            turnSockets.contains(socket) -> LinkMode.Turn
            isTunneled(socket) -> LinkMode.Relay
            // 没登记过的裸 TCP：对端在同一私网才算局域网，公网地址那就是直连，
            // 绝不能默认成局域网。
            isPrivateRemote(socket) -> LinkMode.Lan
            else -> LinkMode.P2p
        }

    private fun isPrivateRemote(socket: Socket): Boolean = runCatching {
        val address = socket.inetAddress ?: return false
        address is Inet4Address && (address.isSiteLocalAddress || address.isLinkLocalAddress)
    }.getOrDefault(false)

    private fun rememberSocketMode(socket: Socket, mode: LinkMode) {
        socketModes[socket] = mode
    }

    /** 数值越大越好：局域网一跳直达，P2P 打洞，其次是 UDP 中继，最后才是 TCP 中继。 */
    private fun rankOf(mode: LinkMode): Int = when (mode) {
        LinkMode.Lan -> 4
        LinkMode.P2p -> 3
        LinkMode.Turn -> 2
        LinkMode.Relay -> 1
    }

    fun addLinkModeListener(listener: (String, LinkMode) -> Unit) {
        linkModeListeners.add(listener)
    }

    /**
     * 两端都可以发起：服务器按「设备对 + tag」配对，与方向无关，
     * 所以同时发起也只会配成一条，不会互相错过。
     */
    private fun tryRelayLink(stored: PairedPeer) {
        if (links[stored.id] != null) return
        val now = System.currentTimeMillis()
        if (now - (relayAttempts[stored.id] ?: 0L) < 6_000) return
        // 同一台设备同时只允许一条在途配对请求，否则每 5 秒重试一次会堆出十几条
        // 半死的等待连接（服务器上能看到单个来源 IP 挂二十多条 ESTAB）。
        if (!relayInFlight.add(stored.id)) return
        relayAttempts[stored.id] = now
        scope.launch {
            try {
                relayLink(stored)
            } finally {
                relayInFlight.remove(stored.id)
            }
        }
    }

    private suspend fun relayLink(stored: PairedPeer) {
        if (links[stored.id] != null) return
        // 对方还没在中继上露面时别死等 20 秒，尽快失败好让下一轮重试。
        val wait = if (_relayReachable.value.contains(stored.id)) 18_000 else 6_000
        val socket = try {
            RelayClient.openPair(identity.id, stored.id, RelayClient.LINK_TAG, wait)
        } catch (t: Throwable) {
            DLog.i(context, "relay link open failed peer=${stored.name}: ${t.message}")
            statusOf(stored.id, "中继等待对方回应")
            return
        }
        markRelay(socket)
        // 注意：这里只是“我这条配对请求被服务器收下了”，不代表对方在线。
        // 以前在这里把对方标成在线，就出现了永远停在「在线 · 中继待连接」的假在线。
        if (links[stored.id] != null) {
            runCatching { socket.close() }
            return
        }
        relayHandshake(socket, stored.id)
    }

    /**
     * 中继链路的角色只按 id 决定，与「谁发起配对」无关：
     * id 小的一端发 LINK_HELLO，大的一端读。
     * 之前发起方和被 EVENT WAIT 叫起来的一方各自按自己的角色走，
     * 结果两端都在等对方说话，链路永远建不起来（界面就是「在线·待连接」）。
     */
    private suspend fun relayHandshake(socket: Socket, peerId: String) {
        val stored = store.load().firstOrNull { it.id == peerId }
        if (stored == null) {
            runCatching { socket.close() }
            return
        }
        if (identity.id < peerId) {
            linkOver(socket, stored, 0, null)
        } else {
            acceptRelayLink(peerId, socket)
        }
    }

    /** 在中继链路上当应合方：读对方 LINK_HELLO，走与局域网完全一致的校验。 */
    private suspend fun acceptRelayLink(peerId: String, socket: Socket, keepOnFailure: Boolean = false) {
        try {
            socket.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
            val line = reader.readLine() ?: error("中继链路无握手")
            val request = JSONObject(line)
            if (request.optString("type") != "LINK_HELLO") error("中继链路握手类型无效")
            handleLinkIncoming(socket, reader, writer, request)
        } catch (t: Throwable) {
            DLog.i(context, "relay link rejected peer=$peerId: ${t.message}")
            if (!keepOnFailure) runCatching { socket.close() }
        }
    }

    /**
     * 常驻自愈：每 5 秒检查一次——
     * 1) socket 还在但对端 12 秒没吭声（两次心跳），判定假死并主动断开，界面立刻回到离线再自动重连；
     * 2) 没有链路的设备持续尝试（直连 + 中继并行），不需要用户退出页面来触发。
     */
    private fun startKeepAlive() {
        scope.launch {
            while (isActive) {
                delay(if (interactive()) 5_000L else 15_000L)
                val now = android.os.SystemClock.elapsedRealtime()
                links.forEach { (peerId, session) ->
                    val seen = lastSeen[peerId] ?: now
                    // 阈值必须比心跳间隔宽好几倍，否则一抖动就当成掉线反复重连。
                    // 亮屏 15 秒（心跳 3 秒，允许连丢 4 个）；息屏 90 秒（心跳 20 秒，可丢 4 个）。
                    // 宁可晚一点判死，也不能把好好的连接掐掉——「连不上」比「显示慢」严重得多。
                    if (now - seen > if (interactive()) 15_000L else 90_000L) {
                        DLog.i(context, "link stale, dropping peer=$peerId")
                        links.remove(peerId, session)
                        _connected.update { it - peerId }
                        lastSeen.remove(peerId)
                        statusOf(peerId, "")
                        refreshLinkModes()
                        session.close()
                    }
                }
                tunnels.forEach { (peerId, tunnel) ->
                    val carrying = links[peerId]?.socket?.let { it is UdpTunnel.TunnelSocket } == true &&
                        tunnels[peerId] === tunnel
                    val alive = if (carrying) tunnel.isAlive(30_000) else tunnel.isAlive(300_000)
                    if (!alive) {
                        tunnels.remove(peerId, tunnel)
                        tunnel.close()
                        trace(peerId, "P2P", "隧道失效", if (carrying) "30 秒没收到数据" else "备用通道 5 分钟无响应")
                        if (carrying) {
                            // 隧道死了就是真断了：立刻拆链路、清链路类型，并马上挑别的路重连。
                            // 以前只丢掉隧道，链路要再挂 15 秒才被判死，期间界面一直显示“直连在线”。
                            val session = links[peerId]
                            if (session != null && session.socket is UdpTunnel.TunnelSocket) {
                                links.remove(peerId, session)
                                lastSeen.remove(peerId)
                                _connected.update { it - peerId }
                                refreshLinkModes()
                                runCatching { session.close() }
                                store.load().firstOrNull { it.id == peerId }?.let { peer ->
                                    scope.launch { runCatching { connectNow(peer) } }
                                }
                            }
                        }
                    }
                }
                store.load().forEach { peer ->
                    // 兜底：正常情况靠 INFO_RES / 局域网发现 / 网络切换当场触发，
                    // 这里只是防止信号漏掉（比如对方 IP 换了但没推过来）。
                    if (links[peer.id] != null) rethinkLink(peer.id, "定期重估")
                    if (links[peer.id] != null && tunnels[peer.id] == null &&
                        System.currentTimeMillis() - (p2pAttempts[peer.id] ?: 0L) > 45_000
                    ) {
                        p2pAttempts[peer.id] = System.currentTimeMillis()
                        runP2pProbe(peer.id)
                    }
                    if (links[peer.id] != null &&
                        (_linkModes.value[peer.id] == LinkMode.Relay || _linkModes.value[peer.id] == LinkMode.Turn) &&
                        tunnels[peer.id] == null &&
                        System.currentTimeMillis() - (turnAttempts[peer.id] ?: 0L) > 20_000
                    ) {
                        turnAttempts[peer.id] = System.currentTimeMillis()
                        scope.launch { runCatching { tryTurnLink(peer) } }
                    }
                    if (links[peer.id] == null) {
                        if (_relayReachable.value.none { it == peer.id } && !isOnWifi()) {
                            statusOf(peer.id, "对方未连上中继，可能在飞行模式")
                        }
                        runCatching { connectNow(peer) }
                    }
                }
            }
        }
    }

    /**
     * 换网（关 Wi-Fi、切数据）时旧 socket 已经废了，等心跳超时就是十几秒的“假在线”。
     * 这里直接在网络事件上动手：断开旧链路、重建 presence、立刻重新连。
     */
    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onNetworkChanged("网络可用")
            override fun onLost(network: Network) = onNetworkChanged("网络断开")
            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: android.net.NetworkCapabilities,
            ) = Unit
        }
        networkCallback = callback
        runCatching { connectivity.registerDefaultNetworkCallback(callback) }
    }

    private fun onNetworkChanged(reason: String) {
        if (!started) return
        DLog.i(context, "network changed: $reason，立即切换链路")
        // 旧链路全部作废，界面马上回到“重连中”，而不是挂着假在线。
        links.values.forEach { session -> runCatching { session.close() } }
        links.clear()
        lastSeen.clear()
        // UDP 隧道和待命中继管道都绑在旧网络上（Wi-Fi → 蜂窝、或换了一张 Wi-Fi），
        // 留着只会打不通却仍被当成“直连/中继已就绪”，所以一起扔掉重建。
        tunnels.values.forEach { tunnel -> runCatching { tunnel.close() } }
        tunnels.clear()
        standby.values.forEach { socket -> runCatching { socket.close() } }
        standby.clear()
        socketModes.clear()
        _connected.value = emptySet()
        refreshLinkModes()
        // presence 也断掉重建，否则中继那边还以为连得上。
        presenceConn?.let { runCatching { it.close() } }
        presenceConn = null
        store.load().forEach { peer ->
            runCatching { sendToPeer(peer.id, localInfoPayload(peer.id)) }
            runCatching { connectNow(peer) }
        }
    }

    private fun startRelayPresence() {
        if (relayPresenceJob?.isActive == true) return
        relayPresenceJob = scope.launch {
            while (isActive) {
                var presence: RelayClient.Presence? = null
                var pingJob: Job? = null
                try {
                    presence = RelayClient.openPresence(identity.id)
                    presenceConn = presence
                    _selfRelay.value = true
                    presenceFailures = 0
                    DLog.i(context, "relay presence ${presence.firstLine}")
                    val active = presence
                    pingJob = launch {
                        while (isActive) {
                            delay(8_000)
                            runCatching { active.ping() }
                        }
                    }
                    while (isActive) {
                        val line = active.reader.readLine() ?: break
                        onRelayLine(line)
                    }
                } catch (t: Throwable) {
                    DLog.i(context, "relay presence lost: ${t.message}")
                } finally {
                    pingJob?.cancel()
                    presence?.close()
                    _selfRelay.value = false
                    // 只是这条连接断了，不代表对端下线：先留给保活循环去重连，
                    // 连续失败才清空，避免界面无谓地闪一下离线。
                    presenceFailures++
                    if (presenceFailures >= 3) _relayReachable.value = emptySet()
                }
                if (!isActive) break
                delay(2_000)
            }
        }
    }

    /** 打洞成功后的 UDP 隧道：真实数据通道，不再绕服务器。 */
    private val tunnels = ConcurrentHashMap<String, UdpTunnel>()
    private val linkModeListeners = java.util.concurrent.CopyOnWriteArrayList<(String, LinkMode) -> Unit>()
    private val turnAttempts = ConcurrentHashMap<String, Long>()
    private val p2pAttempts = ConcurrentHashMap<String, Long>()
    private val turnSockets: MutableSet<Socket> =
        java.util.Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private val p2pSockets: MutableSet<Socket> =
        java.util.Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    /**
     * 链路的“出身”在建立那一刻就写死。
     * 以前 refreshLinkModes 里 `else -> 局域网`，只要 socket 没被某个集合认领就一律显示局域网，
     * 跨网打洞成功的直连也会被写成“局域网”，界面跟着骗人。
     */
    private val socketModes = ConcurrentHashMap<Socket, LinkMode>()
    private val relayInFlight: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val connectingNow: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private var presenceFailures = 0
    @Volatile private var presenceConn: RelayClient.Presence? = null
    // 局域网正常时预先把一条中继管道握手好、挂空在这儿，
    // 真断网时直接在上面跑链路握手，不用等重新连接服务器。
    private val standby = ConcurrentHashMap<String, Socket>()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private fun onRelayLine(line: String) {
        val parts = line.trim().split(' ')
        if (parts.isEmpty() || parts[0] != "EVENT") return
        when {
            parts.size >= 3 && parts[1] == "ONLINE" -> {
                val peer = parts[2]
                _relayReachable.update { it + peer }
                DLog.i(context, "relay peer online $peer")
                store.load().firstOrNull { it.id == peer }?.let { tryRelayLink(it) }
            }
            parts.size >= 3 && parts[1] == "OFFLINE" -> {
                val peer = parts[2]
                _relayReachable.update { it - peer }
                DLog.i(context, "relay peer offline $peer")
            }
            parts.size >= 4 && parts[1] == "WAIT" -> {
                val peer = parts[2]
                val tag = parts[3]
                scope.launch { acceptRelay(peer, tag) }
            }
        }
    }

    /** 对方在中继上等一条通道：连过去配对，之后服务器盲转发字节。 */
    private suspend fun acceptRelay(peerId: String, tag: String) {
        val socket = try {
            RelayClient.openPair(identity.id, peerId, tag)
        } catch (t: Throwable) {
            DLog.i(context, "relay accept failed peer=$peerId tag=$tag: ${t.message}")
            return
        }
        markRelay(socket)
        if (tag == RelayClient.LINK_TAG) {
            _relayReachable.update { it + peerId }
            statusOf(peerId, "中继已上线，正在建立链路")
            relayHandshake(socket, peerId)
        } else {
            handleTunnelData(peerId, socket)
        }
    }

    /** 中继承载的数据通道（屏幕视频/控制、文件）：握手行之后就是裸字节。 */
    private suspend fun handleTunnelData(peerId: String, socket: Socket) {
        try {
            socket.soTimeout = 30_000
            socket.tcpNoDelay = true
            socket.receiveBufferSize = 1 shl 20
            val line = RelayClient.readLine(socket.getInputStream()) ?: error("中继数据通道无握手")
            val request = JSONObject(line)
            if (request.optString("type") !in listOf("FILE_DATA_CONNECT", "SCREEN_DATA_CONNECT")) {
                error("中继数据通道类型无效")
            }
            val handled = dataConnectionHandlers.any { handler ->
                runCatching { handler(socket, request) }.getOrDefault(false)
            }
            if (!handled) {
                val handler = dataConnectionHandler
                if (handler == null) socket.close() else handler(socket, request)
            }
            DLog.i(context, "relay data channel ${request.optString("type")} peer=$peerId")
        } catch (t: Throwable) {
            DLog.i(context, "relay data channel failed peer=$peerId: ${t.message}")
            runCatching { socket.close() }
        }
    }

    /** 链路是否已建立（中继链路没有可直连的端口，dataEndpoint 会是 null）。 */
    fun hasLink(peerId: String): Boolean = links[peerId] != null

    /**
     * 打开一条数据通道并写好握手行。先试局域网直连（同一网络时省服务器带宽），
     * 直连不通再走中继——对上层协议完全透明。
     */
    fun openDataStream(peerId: String, handshake: JSONObject): Socket {
        // 已经打洞成功：数据也走这条 UDP 隧道，不再绕服务器。
        val tunnel = tunnels[peerId]?.takeIf { it.isAlive() && _linkModes.value[peerId] == LinkMode.P2p }
        if (tunnel != null) {
            val channelId = nextTunnelChannel()
            val socket = tunnel.openChannel(channelId)
            socket.soTimeout = 20_000
            socket.getOutputStream().write((handshake.toString() + "\n").toByteArray())
            socket.getOutputStream().flush()
            return socket
        }
        val endpoint = dataEndpoint(peerId)
        if (endpoint != null) {
            val direct = Socket()
            try {
                direct.tcpNoDelay = true
                direct.sendBufferSize = 1 shl 20
                direct.receiveBufferSize = 1 shl 20
                direct.soTimeout = 20_000
                direct.connect(InetSocketAddress(endpoint.first, endpoint.second), 6_000)
                direct.getOutputStream().write((handshake.toString() + "\n").toByteArray())
                direct.getOutputStream().flush()
                return direct
            } catch (t: Throwable) {
                runCatching { direct.close() }
                DLog.i(context, "direct data channel failed peer=$peerId: ${t.message}")
            }
        }
        if (links[peerId] == null) throw IllegalStateException("对方已离线")
        val tag = "d:" + java.util.UUID.randomUUID().toString().replace("-", "").take(12)
        val socket = RelayClient.openPair(identity.id, peerId, tag)
        markRelay(socket)
        socket.tcpNoDelay = true
        socket.sendBufferSize = 1 shl 20
        socket.receiveBufferSize = 1 shl 20
        socket.soTimeout = 20_000
        socket.getOutputStream().write((handshake.toString() + "\n").toByteArray())
        socket.getOutputStream().flush()
        return socket
    }

    private suspend fun handleLinkIncoming(
        socket: Socket,
        reader: BufferedReader,
        writer: BufferedWriter,
        request: JSONObject,
    ) {
        val peerId = request.optString("id")
        val peerPublicText = request.optString("pub")
        val normalizedPeerKey = runCatching { PairCrypto.normalizePublic(peerPublicText) }.getOrNull()
        val stored = store.load().firstOrNull {
            it.id == peerId && runCatching {
                PairCrypto.normalizePublic(it.publicKey) == normalizedPeerKey
            }.getOrDefault(false)
        } ?: error("未配对设备")
        val nonceA = request.optString("nonce")
        val nonceB = PairCrypto.randomNonce()
        writer.write(
            JSONObject()
                .put("type", "LINK_CHALLENGE")
                .put("nonce", nonceB)
                .toString() + "\n"
        )
        writer.flush()

        val authLine = reader.readLine() ?: error("重连认证无响应")
        val auth = JSONObject(authLine)
        if (auth.optString("type") != "LINK_AUTH") error("重连认证无效")
        if (!PairCrypto.verify(
                PairCrypto.decodePublic(stored.publicKey),
                "link:$nonceA:$nonceB",
                auth.optString("proof"),
            )
        ) {
            error("重连签名校验失败")
        }
        val proof = PairCrypto.sign(identity.privateKey, "link-ok:$nonceA:$nonceB")
        val wantsEnc = request.optString("enc") == LinkCrypto.FLAG
        writer.write(
            JSONObject()
                .put("type", "LINK_OK")
                .put("proof", proof)
                // 只有对端也支持才回这个位，否则回空：两端必须对“是否加密”有一致结论。
                .put("enc", if (wantsEnc) LinkCrypto.FLAG else "")
                .toString() + "\n"
        )
        writer.flush()
        val linkCrypto = if (wantsEnc) {
            runCatching {
                LinkCrypto.derive(
                    identity.privateKey,
                    LinkCrypto.decodePeerKey(stored.publicKey),
                    nonceA,
                    nonceB,
                )
            }.getOrNull()
        } else null
        val peerPort = if (socket.inetAddress is Inet6Address) {
            request.optInt("port6", request.optInt("port"))
        } else {
            request.optInt("port")
        }
        // 对端的 iroh node id 就在握手报文里，顺手存下来：以后跨网就按这个公钥拨号，
        // 不用再等它把 IP/端口推过来。
        val peerNode = request.optString("node")
        if (peerNode.isNotBlank() && peerNode != stored.node) {
            store.upsert(stored.copy(node = peerNode))
            reloadPeers()
        }
        startLink(stored.id, socket, reader, writer, peerPort, linkCrypto)
        DLog.i(context, "trusted link accepted peer=${stored.name} enc=${linkCrypto != null}")
    }

    private fun startLink(
        peerId: String,
        socket: Socket,
        reader: BufferedReader,
        writer: BufferedWriter,
        peerPort: Int,
        crypto: LinkCrypto? = null,
    ) {
        socket.soTimeout = 0
        runCatching {
            socket.tcpNoDelay = true
            socket.sendBufferSize = 1 shl 20
        }
        val session = LinkSession(socket, reader, writer, peerPort, crypto)
        links.put(peerId, session)?.close()
        val endpoint = if (socket is IrohSocket) "iroh" else runCatching {
            "${socket.inetAddress?.hostAddress}:${socket.port}"
        }.getOrDefault("?")
        trace(peerId, "链路", "建立", "${socketKind(socket)} ← $endpoint")
        lastSeen[peerId] = android.os.SystemClock.elapsedRealtime()
        statusOf(peerId, "")
        refreshLinkModes()
        _connected.update { it + peerId }
        linkConnectedListeners.forEach { listener ->
            runCatching { listener(peerId) }
        }
        scope.launch {
            delay(150)
            requestDeviceInfo(peerId)
            // 链路一建立就把授权互推一次：对方界面上的「发送文件 / 屏幕控制」入口
            // 应该立刻变灰或变亮，而不是等 15 秒一轮的 INFO_REQ 才更新。
            pushGrants(peerId)
        }
        if (!isTunneled(socket) && socket !is IrohSocket) scope.launch { keepStandby(peerId) }
        if (socket !is IrohSocket) scope.launch { delay(3_000); runP2pProbe(peerId) }
        scope.launch {
            try {
                var lastInfoAt = 0L
                while (isActive) {
                    // 亮屏照旧 3 秒；息屏后 20 秒——这是唯一动的地方。
                    // 消息/通知是对方主动推过来的数据包，跟心跳快慢无关，
                    // 所以息屏降频只影响「发现对方静默掉线」的速度，不影响收消息。
                    delay(if (interactive()) HEARTBEAT_AWAKE_MS else HEARTBEAT_IDLE_MS)
                    session.send(JSONObject().put("type", "PING"))
                    val nowAt = android.os.SystemClock.elapsedRealtime()
                    if (nowAt - lastInfoAt >= 30_000) {
                        lastInfoAt = nowAt
                        session.send(JSONObject().put("type", "INFO_REQ"))
                    }
                }
            } catch (_: Exception) {
                session.close()
            }
        }
        scope.launch {
            try {
                while (isActive) {
                    val line = session.readLine() ?: break
                    lastSeen[peerId] = android.os.SystemClock.elapsedRealtime()
                    val message = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    when (message.optString("type")) {
                        "PING" -> session.send(JSONObject().put("type", "PONG"))
                        "INFO_REQ" -> session.send(localInfoPayload(peerId))
                        "INFO_RES" -> {
                            applyRemoteInfo(peerId, message)
                            applyPeerGrants(peerId, message.optJSONArray("grants"))
                            rememberAddress(peerId, message.optString("ip6"), message.optInt("port6"))
                            // 顺手把对方报的局域网地址落库：它换 Wi-Fi 之后旧地址就废了，
                            // 不更新的话“当场切局域网”会一直拨到一个打不通的地址。
                            val peerIp = message.optString("ip")
                            val peerPort = message.optInt("port")
                            if (peerIp.isNotBlank() && peerPort > 0 && NetAddresses.isPrivate(peerIp)) {
                                val stored = store.load().firstOrNull { it.id == peerId }
                                if (stored != null && (stored.lastIp != peerIp || stored.lastPort != peerPort)) {
                                    store.upsert(stored.copy(lastIp = peerIp, lastPort = peerPort))
                                    reloadPeers()
                                }
                            }
                            // 对方刚报了自己的局域网地址：统一重估一次，必要时当场切过去。
                            rethinkLink(peerId, "对方上报网络地址")
                        }
                        "GRANTS" -> applyPeerGrants(peerId, message.optJSONArray("grants"))
                        else -> linkMessageHandlers.forEach { handler ->
                            runCatching { handler(peerId, message) }
                                .onFailure { DLog.i(context, "link handler failed: ${it.message}") }
                        }
                    }
                }
            } catch (_: Exception) {
                // 对端断开
            } finally {
                val removed = links.remove(peerId, session)
                // 只有真的是「这条链路下线」才清心跳时间；
                // 换路时旧会话是被新链路顶替的，这时清掉会把新链路的心跳一起抹了。
                if (removed) {
                    lastSeen.remove(peerId)
                    if (links[peerId] == null) {
                        _connected.update { it - peerId }
                        statusOf(peerId, "")
                    }
                }
                refreshLinkModes()
                session.close()
                if (removed) {
                    linkDisconnectedListeners.forEach { listener ->
                        runCatching { listener(peerId) }
                    }
                    // 断链常见原因是换了网络，保存的局域网地址随即失效，马上用中继补一次。
                    scope.launch {
                        // 直连刚断，先看有没有现成的待命中继管道，能省掉一次完整握手。
                        if (promoteStandby(peerId)) return@launch
                        delay(1_200)
                        store.load().firstOrNull { it.id == peerId }?.let { connectNow(it) }
                    }
                }
            }
        }
    }

    /** 给上层协议发送一条消息；失败时关闭坏连接，不把异常抛给 UI。 */
    /** 文件数据通道的落点：对端监听地址 + 端口（控制仍走 JSON 长连接）。 */
    fun dataEndpoint(peerId: String): Pair<InetAddress, Int>? {
        val session = links[peerId] ?: return null
        // P2P 链路没有监听端口，数据走同一条隧道，这里给个占位端口即可。
        if (_linkModes.value[peerId] == LinkMode.P2p) {
            val tunnel = tunnels[peerId] ?: return null
            return tunnel.remoteAddress() to 1
        }
        if (session.peerPort <= 0) return null
        val address = runCatching { session.socket.inetAddress }.getOrNull() ?: return null
        return address to session.peerPort
    }

    /** 数据连接分发器：文件、屏幕流等不同协议各自认领，不认领的连接立即关闭。 */
    private val dataConnectionHandlers =
        java.util.concurrent.CopyOnWriteArrayList<(Socket, JSONObject) -> Boolean>()

    fun addDataConnectionHandler(handler: (Socket, JSONObject) -> Boolean) {
        dataConnectionHandlers.add(handler)
    }

    private var dataConnectionHandler: ((Socket, JSONObject) -> Unit)? = null

    fun setDataConnectionHandler(handler: (Socket, JSONObject) -> Unit) {
        dataConnectionHandler = handler
    }

    fun sendToPeer(peerId: String, message: JSONObject): Boolean {
        val session = links[peerId] ?: return false
        return runCatching { session.send(message); true }.getOrElse { error ->
            DLog.i(context, "send to peer failed peer=$peerId: ${error.message}")
            links.remove(peerId, session)
            if (links[peerId] == null) {
                _connected.update { it - peerId }
                statusOf(peerId, "")
            }
            // 链路已经废了，链路类型必须同步清掉：以前只清 connected，
            // 界面上就会出现“未连接 + 还写着直连”这种自相矛盾的状态。
            refreshLinkModes()
            session.close()
            false
        }
    }

    /**
     * 进入设备页或控制页时链路可能还没建立（刚从后台回来、刚开机、刚切网络）。
     * 这时直接发消息会被判成“对方不在线”，实际上对方一直在线。
     * 这里先等一会儿，同时按保存的地址主动补一次连接。
     */
    suspend fun awaitLink(peerId: String, timeoutMs: Long = 8_000): Boolean {
        if (links[peerId] != null) return true
        val deadline = System.currentTimeMillis() + timeoutMs
        var attempted = false
        while (System.currentTimeMillis() < deadline) {
            if (links[peerId] != null) return true
            if (!attempted) {
                attempted = true
                runCatching {
                    store.load().firstOrNull { it.id == peerId }?.let { peer ->
                        val address = runCatching { InetAddress.getByName(peer.lastIp) }.getOrNull()
                        if (address != null) {
                            // 绕过 5 秒节流：用户刚刚点了进入，应该立刻补连一次
                            reconnectAttempts.remove(peerId)
                            tryReconnect(
                                DiscoveredPeer(
                                    id = peer.id,
                                    name = peer.name,
                                    publicKey = peer.publicKey,
                                    ip = peer.lastIp,
                                    port = peer.lastPort,
                                    address = address,
                                )
                            )
                            // 直连和中继同时压，谁先通算谁。
                            relayAttempts.remove(peerId)
                            tryRelayLink(peer)
                        }
                    }
                }
            }
            delay(150)
        }
        return links[peerId] != null
    }

    fun requestDeviceInfo(peerId: String) {
        val session = links[peerId] ?: return
        // 在线时点击详情会直接走到这里；socket 可能刚好半关闭，
        // 写入异常不能抛到 Compose 主线程，否则就是“点一下闪退”。
        scope.launch {
            runCatching { session.send(JSONObject().put("type", "INFO_REQ")) }
                .onFailure { error ->
                    DLog.i(context, "request device info failed peer=$peerId: ${error.message}")
                    links.remove(peerId, session)
                    if (links[peerId] == null) _connected.update { it - peerId }
                    session.close()
                }
        }
    }

    private fun localInfoPayload(peerId: String): JSONObject {
        val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val battery = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 0
        val charging = batteryManager?.isCharging ?: false
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val capabilities = connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
        val network = when {
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "移动网络"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "以太网"
            else -> "未知网络"
        }
        val ip = runCatching {
            // 只报真正可直连的地址：装了 Tailscale 的设备会把 100.64/10 当成首选项，
            // 对端拿它直连必然失败。
            NetAddresses.preferred()
        }.getOrNull() ?: "未知"
        return JSONObject()
            .put("type", "INFO_RES")
            .put("battery", battery)
            .put("charging", charging)
            .put("network", network)
            .put("ip", ip)
            .put("port", serverPort)
            .put("ip6", NetAddresses.globalIPv6().firstOrNull().orEmpty())
            .put("port6", serverPort6)
            .put("model", identity.name)
            .put("deviceModel", identity.modelName)
            .put("brand", android.os.Build.BRAND)
            .put("os", "Android " + android.os.Build.VERSION.RELEASE)
            .put("sdk", android.os.Build.VERSION.SDK_INT)
            // 顺带上报本机对这台设备的授权：对端据此把用不了的入口提前变灰，
            // 而不是点下去再等一个拒绝。
            .put("grants", grantsPayload(peerId))
    }

    private fun rememberAddress(peerId: String, ip6: String, port6: Int) {
        if (ip6.isBlank()) return
        val stored = store.load().firstOrNull { it.id == peerId } ?: return
        if (stored.lastIp6 == ip6 && (port6 <= 0 || stored.lastPort6 == port6)) return
        store.upsert(stored.copy(lastIp6 = ip6, lastPort6 = if (port6 > 0) port6 else stored.lastPort6))
        reloadPeers()
        DLog.i(context, "peer v6 updated peer=$peerId ip6=$ip6 port6=$port6")
        // 现在挂着中继、又刚知道对方的新 IPv6：立刻试一次直连，能升就升。
        if (_linkModes.value[peerId] == LinkMode.Relay && NetAddresses.globalIPv6().isNotEmpty()) {
            val port = if (port6 > 0) port6 else stored.lastPort
            if (port > 0) {
                tryReconnect(
                    DiscoveredPeer(
                        id = peerId,
                        name = stored.name,
                        publicKey = stored.publicKey,
                        ip = stored.lastIp,
                        port = stored.lastPort,
                        port6 = port,
                        address = runCatching { InetAddress.getByName(ip6) }.getOrNull(),
                    ),
                )
            }
        }
    }

    private fun applyRemoteInfo(peerId: String, message: JSONObject) {
        val info = RemoteDeviceInfo(
            battery = message.optInt("battery"),
            charging = message.optBoolean("charging"),
            network = message.optString("network", "未知网络"),
            ip = message.optString("ip", "未知"),
            model = message.optString("model", "Android 设备"),
            deviceModel = message.optString("deviceModel"),
            brand = message.optString("brand"),
            os = message.optString("os"),
            sdk = message.optInt("sdk"),
            updatedAt = System.currentTimeMillis(),
        )
        _remoteInfo.update { it + (peerId to info) }
        persistRemoteInfo()
    }

    /** 详情页关机后仍要能看到上次的电量与机型，因此把信息落到本地。 */
    private fun persistRemoteInfo() {
        runCatching {
            val array = org.json.JSONArray()
            _remoteInfo.value.forEach { (peerId, info) ->
                array.put(
                    JSONObject()
                        .put("peerId", peerId)
                        .put("battery", info.battery)
                        .put("charging", info.charging)
                        .put("network", info.network)
                        .put("ip", info.ip)
                        .put("model", info.model)
                        .put("deviceModel", info.deviceModel)
                        .put("brand", info.brand)
                        .put("os", info.os)
                        .put("sdk", info.sdk)
                        .put("updatedAt", info.updatedAt)
                )
            }
            context.getSharedPreferences("demu_pairing", Context.MODE_PRIVATE)
                .edit()
                .putString("remote_info", array.toString())
                .apply()
        }
    }

    private fun loadRemoteInfo(): Map<String, RemoteDeviceInfo> = runCatching {
        val raw = context.getSharedPreferences("demu_pairing", Context.MODE_PRIVATE)
            .getString("remote_info", null) ?: return emptyMap()
        val array = org.json.JSONArray(raw)
        buildMap {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val peerId = item.optString("peerId")
                if (peerId.isBlank()) continue
                put(
                    peerId,
                    RemoteDeviceInfo(
                        battery = item.optInt("battery"),
                        charging = item.optBoolean("charging"),
                        network = item.optString("network", "未知网络"),
                        ip = item.optString("ip", "未知"),
                        model = item.optString("model", "Android 设备"),
                        deviceModel = item.optString("deviceModel"),
                        brand = item.optString("brand"),
                        os = item.optString("os"),
                        sdk = item.optInt("sdk"),
                        updatedAt = item.optLong("updatedAt"),
                    ),
                )
            }
        }
    }.getOrDefault(emptyMap())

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
            startUsbServer()
            if (serverPort == 0 && serverPort6 == 0) {
                _state.update {
                    it.copy(phase = PairPhase.Error, message = "无法启动配对服务：没有可用的监听端口")
                }
            }
        }
    }

    /**
     * 固定端口的第二个监听：只为 USB 数据线服务。
     *
     * 端口被占（极少数情况，比如别的 App 也在用）就安静放弃——
     * USB 只是额外一条路，不能因此让整个配对服务起不来。
     */
    private fun startUsbServer() {
        if (usbSocket != null) return
        runCatching { ServerSocket(USB_PORT) }.onSuccess { socket ->
            usbSocket = socket
            acceptLoop(socket)
            DLog.i(context, "usb listener on $USB_PORT")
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

    /** 逐字节读一行，绝不预读——留给后面的二进制数据。 */
    private fun readLineNaked(input: java.io.InputStream): String? {
        val out = java.io.ByteArrayOutputStream(256)
        while (true) {
            val value = input.read()
            if (value < 0) return if (out.size() == 0) null else out.toString("UTF-8").trim()
            if (value == '\n'.code) return out.toString("UTF-8").trim()
            out.write(value)
            if (out.size() > 64 * 1024) return null
        }
    }

    private suspend fun handleIncoming(socket: Socket) {
        try {
            socket.soTimeout = 60_000
            val raw = socket.getInputStream()
            // 首行逐字节读，不走 BufferedReader：缓冲流一次会多吞几 KB 下来，
            // 后面紧跟的视频首帧就被吃掉了（跨网链路上这个窗口期更长，更容易中招）。
            val line = readLineNaked(raw) ?: error("空配对请求")
            val request = JSONObject(line)
            val type = request.optString("type")
            if (type == "FILE_DATA_CONNECT" || type == "SCREEN_DATA_CONNECT") {
                // 只读取握手行；屏幕协议由各自实现等待 READY，绝不能用缓冲 reader 预读视频。
                socket.soTimeout = 30_000
                runCatching { socket.tcpNoDelay = true; socket.receiveBufferSize = 1 shl 20 }
                val handled = dataConnectionHandlers.any { handler ->
                    runCatching { handler(socket, request) }.getOrDefault(false)
                }
                if (!handled) {
                    val handler = dataConnectionHandler
                    if (handler == null) socket.close() else handler(socket, request)
                }
                return
            }
            val reader = BufferedReader(InputStreamReader(raw))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
            if (type == "LINK_HELLO") {
                // 旧配对记录/密钥不一致时对方会收到拒绝，但这不是“当前用户配对失败”。
                // 只记录日志并关闭连接，不能污染 PairPhase，否则会凭空弹出“配对失败”。
                runCatching { handleLinkIncoming(socket, reader, writer, request) }
                    .onFailure {
                        DLog.i(context, "link rejected peer=${request.optString("id")}: ${it.message}")
                        runCatching { socket.close() }
                    }
                return
            }
            if (session != null || !busy.compareAndSet(false, true)) {
                socket.close()
                return
            }
            if (type != "PAIR_REQ") error("配对请求类型无效")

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
                MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("::"), 0))
                    timeToLive = 1
                    loopbackMode = false
                }
            }.onFailure {
                DLog.i(context, "IPv6 sender bind failed: ${it.message}")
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
                bind(InetSocketAddress(InetAddress.getByName("::"), DISCOVERY_PORT_V6))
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
            network.isUp && !network.isLoopback && network.supportsMulticast() &&
                network.interfaceAddresses.any { it.address is Inet6Address }
        }
    }.getOrDefault(emptyList())

    private fun receiveLoop(socket: DatagramSocket) {
        while (true) {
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
        .put("ip6", NetAddresses.globalIPv6().firstOrNull().orEmpty())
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
        val peer = DiscoveredPeer(
            id = peerId,
            name = json.optString("name", "Android 设备"),
            publicKey = json.optString("pub"),
            ip = ip,
            port = port,
            port6 = port6,
            address = packet.address,
        )
        discovered[peerId] = peer
        publishNearby()
        val stored = store.load().firstOrNull { it.id == peerId }
        if (stored != null) {
            rememberAddress(peerId, json.optString("ip6"), json.optInt("port6"))
            // 广播里带的地址就是它现在真实的局域网地址，先落库再重估：
            // 拿过期 IP 去拨只会白等 3 秒。
            if (port > 0 && NetAddresses.sameSubnet(ip) &&
                (stored.lastIp != ip || stored.lastPort != port)
            ) {
                store.upsert(stored.copy(lastIp = ip, lastPort = port))
                reloadPeers()
            }
            tryReconnect(peer)
            // 收到对方的局域网广播，等于当场确认「就在同一个 Wi-Fi」。
            rethinkLink(peerId, "局域网发现")
        }
    }

    private fun publishNearby() {
        _state.update {
            it.copy(nearby = discovered.values.sortedBy { peer -> peer.name })
        }
    }

    private fun startNsd() {
        val manager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (manager == null) {
            DLog.i(context, "NSD unavailable")
            return
        }
        nsdManager = manager
        if (serverPort <= 0 && serverPort6 <= 0) {
            DLog.i(context, "NSD deferred: server ports not ready")
            scope.launch {
                delay(600)
                if (serverPort > 0 || serverPort6 > 0) startNsd()
            }
            return
        }
        if (serverPort > 0) registerNsd(manager, NSD_TYPE_V4, serverPort, "4")
        if (serverPort6 > 0) registerNsd(manager, NSD_TYPE_V6, serverPort6, "6")
        discoverNsd(manager, NSD_TYPE_V4)
        discoverNsd(manager, NSD_TYPE_V6)
    }

    private fun registerNsd(manager: NsdManager, type: String, port: Int, suffix: String) {
        val info = NsdServiceInfo().apply {
            serviceName = "Demu-${identity.id.take(10)}-$suffix"
            serviceType = type
            this.port = port
            setAttribute("id", identity.id)
            setAttribute("name", identity.name)
            setAttribute("pub", identity.publicKey)
            setAttribute("port", serverPort.toString())
            setAttribute("port6", serverPort6.toString())
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                DLog.i(context, "NSD registered ${serviceInfo.serviceName} $type:$port")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                DLog.i(context, "NSD register failed $type:$port code=$errorCode")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        nsdRegistrations += listener
        runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { DLog.i(context, "NSD register exception: ${it.message}") }
    }

    private fun discoverNsd(manager: NsdManager, type: String) {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                DLog.i(context, "NSD discovery started $serviceType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType != type) return
                runCatching {
                    manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                            DLog.i(context, "NSD resolve failed ${info.serviceName} code=$errorCode")
                        }

                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val address = info.host ?: return
                            val attrs = info.attributes
                            val peerId = attrs?.get("id")?.toString(Charsets.UTF_8)
                                ?.ifBlank { null }
                                ?: info.serviceName
                            if (peerId == identity.id) return
                            val port4 = attrs?.get("port")?.toString(Charsets.UTF_8)?.toIntOrNull()
                                ?: if (info.serviceType == NSD_TYPE_V4) info.port else 0
                            val port6 = attrs?.get("port6")?.toString(Charsets.UTF_8)?.toIntOrNull()
                                ?: if (info.serviceType == NSD_TYPE_V6) info.port else 0
                            discovered[peerId] = DiscoveredPeer(
                                id = peerId,
                                name = attrs?.get("name")?.toString(Charsets.UTF_8)
                                    ?: info.serviceName,
                                publicKey = attrs?.get("pub")?.toString(Charsets.UTF_8).orEmpty(),
                                ip = address.hostAddress ?: "",
                                port = port4,
                                port6 = port6,
                                address = address,
                            )
                            publishNearby()
                        }
                    })
                }.onFailure { DLog.i(context, "NSD resolve exception: ${it.message}") }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}

            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                DLog.i(context, "NSD start failed $serviceType code=$errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        nsdDiscoveries += listener
        runCatching { manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { DLog.i(context, "NSD discover exception: ${it.message}") }
    }

    private fun stopNsd() {
        val manager = nsdManager ?: return
        nsdRegistrations.forEach { runCatching { manager.unregisterService(it) } }
        nsdDiscoveries.forEach { runCatching { manager.stopServiceDiscovery(it) } }
        nsdRegistrations.clear()
        nsdDiscoveries.clear()
        nsdManager = null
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

    private class LinkSession(
        val socket: Socket,
        val reader: BufferedReader,
        val writer: BufferedWriter,
        val peerPort: Int,
        val crypto: LinkCrypto? = null,
    ) {
        fun send(message: JSONObject) {
            val codec = crypto
            val line = if (codec == null) {
                message.toString()
            } else {
                // 加密失败就是链路有问题，直接抛给 sendToPeer 的兜底去断链重连。
                codec.seal(message.toString())
            }
            synchronized(writer) {
                writer.write(line + "\n")
                writer.flush()
            }
        }

        /** 读一行并解密；解密失败返回 null，上层按断链处理，绝不把密文当正文。 */
        fun readLine(): String? {
            val line = reader.readLine() ?: return null
            val codec = crypto ?: return line
            return runCatching { codec.open(line) }.getOrNull()
        }

        val encrypted: Boolean get() = crypto != null

        fun close() {
            runCatching { socket.close() }
        }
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
