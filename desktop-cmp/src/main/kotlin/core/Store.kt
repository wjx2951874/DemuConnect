package core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.PrivateKey
import java.security.PublicKey

data class PairedPeer(
    val id: String,
    val name: String,
    val publicKey: String,
    val lastIp: String,
    val lastPort: Int,
    val lastIp6: String = "",
    val lastPort6: Int = 0,
    val node: String = "",
    val pairedAt: Long = System.currentTimeMillis(),
    val owner: String = "local",
)

data class DiscoveredPeer(
    val id: String,
    val name: String,
    val publicKey: String,
    val ip: String,
    val port: Int,
    val port6: Int = 0,
)

/** 落盘位置：Windows 走 %APPDATA%\DemuConnect，其它系统走 ~/.demuconnect。 */
fun dataDir(): File {
    val appData = System.getenv("APPDATA")
    val base = if (!appData.isNullOrBlank()) File(appData, "DemuConnect") else File(System.getProperty("user.home"), ".demuconnect")
    base.mkdirs()
    return base
}

/**
 * 自建中转配置。
 *
 * 读取顺序：环境变量 DEMU_IROH_RELAYS → 数据目录下的 relay.txt。
 * 文件里一行一个 https URL，可以写多行，也支持逗号分隔，# 开头是注释。
 * 空值表示继续用 n0 官方 relay（国内网络下通常连不上，跨网会表现为「一直打洞」）。
 */
/** 没配置时用的自建中继：国内（低延迟，兜底）+ 香港（大带宽，https 反代）。 */
const val DEFAULT_RELAY = "http://122.51.16.195:21180,https://relay.handemu.com/"

fun relayConfigText(): String {
    System.getenv("DEMU_IROH_RELAYS")?.takeIf { it.isNotBlank() }?.let { return it.trim() }
    val file = File(dataDir(), "relay.txt")
    if (!file.isFile) return DEFAULT_RELAY
    return runCatching {
        file.readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }
            .joinToString(",")
    }.getOrDefault("").ifBlank { DEFAULT_RELAY }
}

/** 保存自建中转；空串表示恢复官方 relay。下次启动内核时生效。 */
fun saveRelayConfig(text: String) {
    runCatching {
        val file = File(dataDir(), "relay.txt")
        if (text.isBlank()) file.delete() else file.writeText(text.trim() + "\n")
    }
}

/**
 * 身份与已配对设备。存成单个 JSON 文件，字段名与 Android 端 SharedPreferences 里的键保持一致，
 * 方便以后做「从手机导出一份配置」这种迁移。
 */
class Store(private val dir: File = dataDir()) {

    /** 数据目录，账号文件等旁路数据放在同一处。 */
    val home: File get() = dir

    private val file = File(dir, "identity.json")
    private val peersFile = File(dir, "peers.json")

    var publicKey: String = ""
        private set
    lateinit var privateKey: PrivateKey
        private set
    var id: String = ""
        private set
    var name: String = defaultName()
        private set
    var receiveDir: String = File(System.getProperty("user.home"), "Downloads").absolutePath
        private set

    /** iroh 的 32 字节种子（64 位 hex）。与配对用的 P-256 密钥分开：node id 是 Ed25519 公钥。 */
    var irohSeed: String = ""
        private set

    init {
        load()
    }

    private fun load() {
        val json = runCatching { JSONObject(file.readText()) }.getOrNull()
        val storedPrivate = json?.optString("private_key")?.takeIf { it.isNotBlank() }
        val storedPublic = json?.optString("public_key")?.takeIf { it.isNotBlank() }
        if (storedPrivate != null && storedPublic != null) {
            privateKey = Crypto.decodePrivate(storedPrivate)
            publicKey = storedPublic
            id = json.optString("device_id").takeIf { it.isNotBlank() } ?: Crypto.fingerprint(publicKey)
        } else {
            val pair = Crypto.newKeyPair()
            privateKey = pair.private
            publicKey = Crypto.encodePublic(pair.public)
            id = Crypto.fingerprint(publicKey)
        }
        name = json?.optString("device_name")?.takeIf { it.isNotBlank() } ?: defaultName()
        receiveDir = json?.optString("receive_dir")?.takeIf { it.isNotBlank() }
            ?: File(System.getProperty("user.home"), "Downloads").absolutePath
        irohSeed = json?.optString("iroh_seed")?.takeIf { it.length == 64 } ?: run {
            val bytes = ByteArray(32)
            java.security.SecureRandom().nextBytes(bytes)
            bytes.joinToString("") { "%02x".format(it) }
        }
        saveIdentity()
    }

    fun rename(newName: String) {
        if (newName.isBlank()) return
        name = newName.trim()
        saveIdentity()
    }

    fun setReceiveDir(path: String) {
        if (path.isBlank()) return
        receiveDir = path
        saveIdentity()
    }

    private fun saveIdentity() {
        val json = JSONObject()
            .put("private_key", Crypto.encodePrivate(privateKey))
            .put("public_key", publicKey)
            .put("device_id", id)
            .put("device_name", name)
            .put("receive_dir", receiveDir)
            .put("iroh_seed", irohSeed)
        runCatching { file.writeText(json.toString(2)) }
    }

    fun peers(): List<PairedPeer> = runCatching {
        val array = JSONArray(peersFile.readText())
        buildList {
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                add(
                    PairedPeer(
                        id = o.getString("id"),
                        name = o.optString("name"),
                        publicKey = o.getString("public_key"),
                        lastIp = o.optString("last_ip"),
                        lastPort = o.optInt("last_port"),
                        lastIp6 = o.optString("last_ip6"),
                        lastPort6 = o.optInt("last_port6"),
                        node = o.optString("node"),
                        pairedAt = o.optLong("paired_at"),
                        owner = o.optString("owner", "local"),
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    fun upsert(peer: PairedPeer) = save(peers().filterNot { it.id == peer.id } + peer)

    fun remove(peerId: String) = save(peers().filterNot { it.id == peerId })

    fun peer(peerId: String): PairedPeer? = peers().firstOrNull { it.id == peerId }

    fun publicKeyOf(peerId: String): PublicKey? =
        peer(peerId)?.let { runCatching { Crypto.decodePublic(it.publicKey) }.getOrNull() }

    private fun save(peers: List<PairedPeer>) {
        val array = JSONArray()
        peers.forEach { p ->
            array.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("public_key", p.publicKey)
                    .put("last_ip", p.lastIp)
                    .put("last_port", p.lastPort)
                    .put("last_ip6", p.lastIp6)
                    .put("last_port6", p.lastPort6)
                    .put("node", p.node)
                    .put("paired_at", p.pairedAt)
                    .put("owner", p.owner),
            )
        }
        runCatching { peersFile.writeText(array.toString(2)) }
    }

    private fun defaultName(): String = runCatching {
        val host = java.net.InetAddress.getLocalHost().hostName.substringBefore('.')
        if (host.isBlank()) "Windows 电脑" else host
    }.getOrDefault("Windows 电脑")
}