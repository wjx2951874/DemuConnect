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
        val id = runCatching { NativeLink.nativeStart(seed) }.getOrNull() ?: return
        nodeId = id
        started = true
        DLog.i(context, "iroh endpoint up node=${id.take(12)}…")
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

    /** 把 32 字节种子转成 hex，给 Rust 侧恢复密钥用（内部用，保留给以后换存法）。 */
    fun seedHint(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SEED, null)

    /** 诊断展示用：内核版本和 node id 摘要。 */
    fun summary(): String = runCatching { NativeLink.nativeSelfTest() }.getOrDefault("不可用")

    fun base64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
}