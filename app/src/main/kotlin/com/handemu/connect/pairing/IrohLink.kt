package com.handemu.connect.pairing

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Base64
import com.handemu.connect.DLog
import com.handemu.connect.NativeLink
import java.security.SecureRandom

/**
 * iroh 连接内核的宿主：持有本机 node 身份、按公钥拨号、读真实路径。
 *
 * 为什么另起一把密钥：iroh 的 node id 就是 Ed25519 公钥，而我们原来的配对密钥是
 * P-256（用来签名校验的），格式不通用。两把密钥各管各的，互不影响。
 */
object IrohLink {
    private const val PREFS = "demu_iroh"
    private const val KEY_SEED = "seed"
    private const val KEY_RELAYS = "relays"

    /** 没配置时用的自建中继（香港，Caddy 终止 TLS 后反代到 iroh-relay）。 */
    const val DEFAULT_RELAY = "http://122.51.16.195:21180"

    @Volatile private var nodeId: String? = null
    @Volatile private var started = false

    /** Android 收组播必须持有这把锁，否则 mDNS 基本收不到包。 */
    @Volatile private var multicastLock: WifiManager.MulticastLock? = null

    fun isReady(): Boolean = started && nodeId != null

    /** 本机 node id；没启动成功就是 null。 */
    fun nodeId(): String? = nodeId

    /** 后台线程启动。绝不能放主线程：nativeStart 要建 tokio 运行时并 bind 端点。 */
    fun startAsync(context: Context) {
        if (started) return
        Thread({ runCatching { start(context) } }, "iroh-boot").start()
    }

    /** 拿住组播锁；拿不到就只是 mDNS 效果差，不影响其它路径。 */
    private fun acquireMulticast(context: Context) {
        if (multicastLock?.isHeld == true) return
        runCatching {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lock = wifi.createMulticastLock("demu-iroh-mdns")
            lock.setReferenceCounted(false)
            lock.acquire()
            multicastLock = lock
            DLog.i(context, "mDNS 组播锁已持有")
        }.onFailure { DLog.i(context, "mDNS 组播锁获取失败: ${it.message}") }
    }

    /** 等端点起来（给握手用：赶在 iroh 就绪前发的 hello 会带空的 node）。 */
    suspend fun awaitNode(timeoutMs: Long = 3_000): String? {
        nodeId?.let { return it }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            nodeId?.let { return it }
            kotlinx.coroutines.delay(100)
        }
        return nodeId
    }

    /**
     * 自建中转地址（逗号分隔）。
     *
     * 默认是空 = 用 n0 官方 relay；国内网络连不上官方 relay 时，跨网会一直停在「打洞中」，
     * 这种时候必须配自己的 iroh-relay 地址。
     */
    fun relayConfig(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY_RELAYS, null)?.takeIf { it.isNotBlank() }?.let { return it.trim() }
        val file = java.io.File(context.applicationContext.filesDir, "relay.txt")
        if (!file.isFile) return DEFAULT_RELAY
        return runCatching {
            file.readLines()
                .map { it.substringBefore('#').trim() }
                .filter { it.isNotEmpty() }
                .joinToString(",")
        }.getOrDefault("").ifBlank { DEFAULT_RELAY }
    }

    /** 保存自建中转；下次启动内核时生效。 */
    fun saveRelays(context: Context, urls: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_RELAYS, urls.trim()).apply()
    }

    /** 内核自检报告，失败时一并弹给用户看。 */
    fun diagnose(): String = runCatching { NativeLink.nativeDiagnose() }.getOrNull().orEmpty()

    /** 内核上一次失败的原因，给界面显示用；没失败过是空串。 */
    fun lastError(): String = runCatching { NativeLink.nativeLastError() }.getOrNull().orEmpty()

    @Synchronized
    fun start(context: Context) {
        if (started) return
        if (!NativeLink.available) return
        acquireMulticast(context)
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var seed = prefs.getString(KEY_SEED, null)
        if (seed.isNullOrBlank() || seed.length != 64) {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            seed = bytes.joinToString("") { "%02x".format(it) }
            prefs.edit().putString(KEY_SEED, seed).apply()
        }
        // 自建中转：设置页保存的值优先，其次看 filesDir/relay.txt（一行一个 URL）。
        // 必须在 nativeStart 之前：端点 bind 时就把 relay 定下来了。
        // 配了多台时先实测挑最快的，避免抽到劣化线路。
        val candidates = RelayPick.split(relayConfig(context))
        val (picked, latencies) = RelayPick.fastest(candidates)
        if (latencies.isNotEmpty()) {
            DLog.i(context, "中继实测：" + latencies.entries.sortedBy { it.value }
                .joinToString(" · ") { "${it.key} ${it.value}ms" })
        }
        runCatching { NativeLink.nativeSetRelays(picked ?: candidates.firstOrNull().orEmpty()) }
        val id = runCatching { NativeLink.nativeStart(seed) }.getOrNull() ?: return
        nodeId = id
        started = true
        DLog.i(context, "iroh endpoint up node=${id.take(12)}…")
        // 起来之后立刻开收连接循环，否则对方拨进来没人接。
        startAcceptLoop()
    }

    /**
     * 拨一次试试，只为了知道「现在能不能直连、走的是哪条路」。
     *
     * 注意这里**不能一看到 relay 就返回**：iroh 刚连上的头一两秒只有中继路径，
     * 直连要等打洞完成才会被选中。早期版本在这里 break，导致局域网也被报成 relay。
     * 所以策略是：全程只认 direct，等满 [timeoutMs] 仍只有中继才算 relay。
     */
    fun probe(context: Context, peerNode: String, timeoutMs: Long = 15_000): String? {
        if (peerNode.isBlank()) return null
        if (!isReady()) runCatching { start(context) }
        if (!isReady()) return null
        val handle = runCatching { NativeLink.nativeDial(peerNode) }.getOrDefault(0L)
        if (handle == 0L) return null
        return try {
            val deadline = System.currentTimeMillis() + timeoutMs
            var sawRelay = false
            var result: String? = null
            while (System.currentTimeMillis() < deadline) {
                val path = runCatching { NativeLink.nativePath(handle) }.getOrNull()
                if (path != null && path.startsWith("direct")) {
                    result = path
                    break
                }
                if (path == "relay") sawRelay = true
                Thread.sleep(300)
            }
            result ?: if (sawRelay) "relay（${timeoutMs / 1000} 秒内没打洞成功）" else null
        } finally {
            runCatching { NativeLink.nativeClose(handle) }
        }
    }

    /**
     * 主动拨号，拿一条能直接当 Socket 用的控制链路。
     *
     * 以前 iroh 只做了入站：桌面端连得进来，手机之间永远走 TCP 或中继。
     * dial 成功后内核已经把通道 0 开好，这里直接包成 IrohSocket 交给上层做同一个握手。
     */
    fun dialSocket(peerNode: String): IrohSocket? {
        if (peerNode.isBlank() || !isReady()) return null
        val handle = runCatching { NativeLink.nativeDial(peerNode) }.getOrDefault(0L)
        if (handle == 0L) return null
        val chan = runCatching { NativeLink.nativeChan(handle, 0) }.getOrDefault(0L)
        if (chan == 0L) {
            runCatching { NativeLink.nativeClose(handle) }
            return null
        }
        return IrohSocket(chan, handle, ownsConnection = true)
    }

    /** 把 32 字节种子转成 hex，给 Rust 侧恢复密钥用（内部用，保留给以后换存法）。 */
    fun seedHint(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SEED, null)

    // ------------------------------------------------------------------
    // 阶段 2 的起点：把控制通道（通道 0）的收发循环跑起来。
    // 这一层只做 echo（收到 PING 回 PONG），用来验证「收连接 + 开通道 + 双向读写」
    // 这条链路是通的，顺便量 RTT。屏幕/文件/短信的搬迁都建立在这之上。
    // ------------------------------------------------------------------

    /**
     * 控制通道（通道 0）的交出点。
     *
     * 以前这里只做 PING/PONG echo，等于把「能连上」和「能用」混为一谈：
     * 桌面端以为连上了，跨网业务却一条也跑不通。现在由 PairingManager 接管，
     * 把 iroh 通道当成一条真正的链路处理（握手、心跳、屏幕分发）。
     * 回调为空时仍保留 echo 兜底，方便单独做连通性自检。
     */
    @Volatile
    var controlHandler: ((chan: Long, handle: Long) -> Unit)? = null

    /**
     * 对端在已建立的连接上现开出来的新流（画面/文件/短信）。
     * 桌面端要画面时会自己 open_bi，被控端在这里被叫醒。
     */
    var streamHandler: ((handle: Long, chan: Long) -> Unit)? = null

    /** 逻辑通道号上限，和内核 MAX_CHANNEL 保持一致。 */
    private const val MAX_CHANNEL = 15

    private val accepted = java.util.concurrent.atomic.AtomicInteger(0)
    private val acceptLoopStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 收连接循环：懒启动一次，之后一直在后台等着对方连进来。 */
    fun startAcceptLoop() {
        if (!acceptLoopStarted.compareAndSet(false, true)) return
        Thread({
            while (true) {
                val handle = runCatching { NativeLink.nativeTakeIncoming() }.getOrDefault(0L)
                if (handle == 0L) {
                    Thread.sleep(500)
                    continue
                }
                val ok = runCatching { NativeLink.nativePrepareIncoming(handle) }.getOrDefault(false)
                if (!ok) {
                    runCatching { NativeLink.nativeClose(handle) }
                    continue
                }
                accepted.incrementAndGet()
                Thread({ serveControl(handle) }, "iroh-ctrl-$handle").start()
                Thread({ watchStreams(handle) }, "iroh-streams-$handle").start()
            }
        }, "iroh-accept").start()
    }

    /**
     * 盯着这条连接上除控制流之外的新流。
     *
     * iroh 的流是被动 accept 出来的，内核已经把通道号和流都登记好了，
     * 这里只需要把「新出现的通道」翻成一条 Socket 交给上层。
     */
    private fun watchStreams(handle: Long) {
        val seen = HashSet<Int>()
        while (true) {
            val path = runCatching { NativeLink.nativePath(handle) }.getOrNull()
            if (path == null || path == "closed") return
            for (index in 1..MAX_CHANNEL) {
                if (!seen.add(index)) continue
                val chan = runCatching { NativeLink.nativeChan(handle, index) }.getOrDefault(0L)
                if (chan == 0L) {
                    seen.remove(index)
                    continue
                }
                val handler = streamHandler
                if (handler == null) {
                    seen.remove(index)
                    continue
                }
                runCatching { handler(handle, chan) }
            }
            Thread.sleep(200)
        }
    }

    /** 被动方：通道 0 交给上层当链路处理，没有上层时才退回 echo。 */
    private fun serveControl(handle: Long) {
        val chan = runCatching { NativeLink.nativeChan(handle, 0) }.getOrDefault(0L)
        if (chan == 0L) return
        val handler = controlHandler
        if (handler != null) {
            runCatching { handler(chan, handle) }.onFailure {
                runCatching { NativeLink.nativeClose(handle) }
            }
            return
        }
        val channel = IrohChannel(chan)
        try {
            while (true) {
                val line = channel.readLine() ?: break
                when {
                    line.startsWith("PING ") -> channel.writeLine("PONG " + line.removePrefix("PING "))
                    line == "BYE" -> break
                }
            }
        } catch (_: Throwable) {
            // 对端直接断了就算了，交给上层重连。
        } finally {
            channel.close()
            runCatching { NativeLink.nativeClose(handle) }
        }
    }

    /**
     * 拨过去，在通道 0 上发 [count] 个 PING，返回「路径 + 每个 RTT（毫秒）」。
     * 拨不通时 path 为 null，rtts 为空。
     */
    fun ping(
        context: Context,
        peerNode: String,
        count: Int = 5,
        probeMs: Long = 10_000,
    ): Pair<String?, List<Long>> {
        if (peerNode.isBlank()) return null to emptyList()
        if (!isReady()) runCatching { start(context) }
        if (!isReady()) return null to emptyList()
        startAcceptLoop()
        val handle = runCatching { NativeLink.nativeDial(peerNode) }.getOrDefault(0L)
        if (handle == 0L) return null to emptyList()
        val rtts = ArrayList<Long>(count)
        var path: String? = null
        try {
            val chan = runCatching { NativeLink.nativeChan(handle, 0) }.getOrDefault(0L)
            if (chan == 0L) return null to emptyList()
            val channel = IrohChannel(chan)
            // 先路径判定：给打洞留时间，只认 direct。
            val deadline = System.currentTimeMillis() + probeMs
            var sawRelay = false
            while (System.currentTimeMillis() < deadline) {
                val now = runCatching { NativeLink.nativePath(handle) }.getOrNull()
                if (now != null && now.startsWith("direct")) {
                    path = now
                    break
                }
                if (now == "relay") sawRelay = true
                Thread.sleep(200)
            }
            if (path == null && sawRelay) path = "relay（10 秒内没打洞成功）"

            for (i in 1..count) {
                val sentAt = System.nanoTime()
                if (!channel.writeLine("PING $i")) break
                var got = false
                val waitUntil = System.currentTimeMillis() + 3_000
                while (System.currentTimeMillis() < waitUntil) {
                    val line = channel.readLine() ?: break
                    if (line == "PONG $i") {
                        got = true
                        break
                    }
                }
                if (!got) break
                rtts.add((System.nanoTime() - sentAt) / 1_000_000)
            }
            runCatching { channel.writeLine("BYE") }
        } finally {
            runCatching { NativeLink.nativeClose(handle) }
        }
        return path to rtts
    }

    /** 诊断展示用：内核版本和 node id 摘要。 */
    fun summary(): String = runCatching { NativeLink.nativeSelfTest() }.getOrDefault("不可用")

    fun base64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
}