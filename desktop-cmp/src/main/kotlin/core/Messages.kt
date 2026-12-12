package core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** 同账户设备的公开身份 + 只能由目标私钥解开的群钥封装。 */
data class SyncDevice(
    val id: String,
    val name: String,
    val publicKey: String,
    val keyShare: String?,
    val keyVersion: Int,
    val keySourceDeviceId: String? = null,
)

data class CipherEvent(
    val sequence: Long = 0,
    val eventId: String,
    val deviceId: String,
    val createdAt: Long,
    val nonce: String,
    val ciphertext: String,
    val signature: String,
    val keyVersion: Int = 1,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("eventId", eventId)
        .put("deviceId", deviceId)
        .put("createdAt", createdAt)
        .put("nonce", nonce)
        .put("ciphertext", ciphertext)
        .put("signature", signature)
        .put("keyVersion", keyVersion)
        .also { if (sequence > 0) it.put("sequence", sequence) }

    companion object {
        fun fromJson(json: JSONObject) = CipherEvent(
            sequence = json.optLong("sequence"),
            eventId = json.getString("eventId"),
            deviceId = json.getString("deviceId"),
            createdAt = json.getLong("createdAt"),
            nonce = json.getString("nonce"),
            ciphertext = json.getString("ciphertext"),
            signature = json.getString("signature"),
            keyVersion = json.optInt("keyVersion", 1),
        )
    }
}

/** 必须与手机端 `messages/MessageCenter.kt` 的枚举同名，valueOf 直接按名字解析。 */
enum class FlowKind { USER_TEXT, IMAGE, SMS, APP_NOTIFICATION, CLIPBOARD }

data class FlowMessage(
    val id: String,
    val kind: FlowKind,
    val sourceDeviceId: String,
    val sourceName: String,
    val occurredAt: Long,
    val title: String = "",
    val body: String = "",
    val address: String = "",
    val appPackage: String = "",
    /** 应用显示名。安卓端用 PackageManager 取 label，缺失时回落到包名。 */
    val appName: String = "",
    /** 应用图标（base64 PNG，手机端已缩到 96px 内），通知列表直接渲染。 */
    val appIcon: String = "",
    val notificationKey: String = "",
    /** 图片消息的缩略图（base64，手机端已压到长边 1280、≤60KB）。 */
    val thumb: String = "",
    val size: Long = 0,
    val own: Boolean = false,
)

/**
 * 消息中心（桌面端）：同账号设备之间同步短信、通知与手动发的文本。
 *
 * 服务器只存密文，密钥由客户端自己生成并用各设备 ECDH 公钥逐个封装，
 * 所以这里必须和手机端 `AccountMessageCrypto` 逐字节对齐：
 * AES-256-GCM、AAD `demu-message-v1|id|source|createdAt|version`、
 * 签名文本 `…|nonce|cipher|version`、封装 AAD `wrap-v1:target:version`。
 */
class MessageCenter(
    private val store: Store,
    private val account: Account,
    private val onChange: () -> Unit,
) {
    @Volatile var messages: List<FlowMessage> = emptyList()
        private set

    @Volatile var connection: String = "未连接"
        private set

    @Volatile var lastError: String = ""
        private set

    @Volatile var keyReady: Boolean = false
        private set

    @Volatile var deviceCount: Int = 0
        private set

    @Volatile var lastSyncAt: Long = 0
        private set

    /** 收到一条新消息（不是历史补拉重复的）时回调，通知中心靠它落库。 */
    @Volatile
    var onMessageReceived: ((FlowMessage) -> Unit)? = null

    private val file = File(store.home, "messages.json")
    private val keys = linkedMapOf<Int, ByteArray>()
    private var keyVersion = 1
    private var cursor = 0L
    private var directory: List<SyncDevice> = emptyList()
    private val running = AtomicBoolean(false)
    private var socket: WebSocket? = null

    private val deviceId: String get() = store.id
    private val deviceName: String get() = store.name
    private val publicKey: String get() = store.publicKey

    init {
        load()
    }

    // ---------------- 持久化 ----------------

    private fun load() {
        val json = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return
        cursor = json.optLong("cursor")
        keyVersion = json.optInt("version", 1)
        json.optJSONObject("keys")?.let { map ->
            map.keys().forEach { key ->
                val version = key.toIntOrNull() ?: return@forEach
                runCatching { unb64(map.getString(key)) }.getOrNull()
                    ?.takeIf { it.size == 32 }?.let { keys[version] = it }
            }
        }
        runCatching {
            val array = json.optJSONArray("messages") ?: JSONArray()
            messages = buildList {
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    val kind = runCatching { FlowKind.valueOf(item.getString("kind")) }.getOrNull() ?: continue
                    add(
                        FlowMessage(
                            id = item.getString("id"),
                            kind = kind,
                            sourceDeviceId = item.optString("sourceDeviceId"),
                            sourceName = item.optString("sourceName"),
                            occurredAt = item.optLong("occurredAt"),
                            title = item.optString("title"),
                            body = item.optString("body"),
                            address = item.optString("address"),
                            appPackage = item.optString("appPackage"),
                            notificationKey = item.optString("notificationKey"),
                            thumb = item.optString("thumb"),
                            size = item.optLong("size"),
                            own = item.optBoolean("own"),
                        ),
                    )
                }
            }
        }
        keyReady = groupKey() != null
    }

    private fun persist() {
        val map = JSONObject()
        keys.forEach { (version, key) -> map.put(version.toString(), b64(key)) }
        val array = JSONArray()
        messages.takeLast(300).forEach { item ->
            array.put(
                JSONObject()
                    .put("id", item.id)
                    .put("kind", item.kind.name)
                    .put("sourceDeviceId", item.sourceDeviceId)
                    .put("sourceName", item.sourceName)
                    .put("occurredAt", item.occurredAt)
                    .put("title", item.title)
                    .put("body", item.body)
                    .put("address", item.address)
                    .put("appPackage", item.appPackage)
                    .put("notificationKey", item.notificationKey)
                    .also { if (item.thumb.isNotBlank()) it.put("thumb", item.thumb) }
                    .put("size", item.size)
                    .put("own", item.own),
            )
        }
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(
                JSONObject()
                    .put("cursor", cursor)
                    .put("version", keyVersion)
                    .put("keys", map)
                    .put("messages", array)
                    .toString(),
            )
        }
    }

    // ---------------- 生命周期 ----------------

    fun start() {
        if (!account.loggedIn) {
            connection = "登录后开启同步"
            onChange()
            return
        }
        if (!running.compareAndSet(false, true)) return
        thread(isDaemon = true, name = "demu-messages") {
            var previous = 0L
            while (running.get()) {
                runCatching {
                    refreshDirectory()
                    pull()
                    lastError = ""
                }.onFailure { lastError = it.message ?: "同步失败" }
                onChange()
                Thread.sleep(if (socket != null) 15_000 else 5_000)
            }
        }
        connectRealtime()
    }

    fun stop() {
        running.set(false)
        runCatching { socket?.abort() }
        socket = null
        connection = "未连接"
        onChange()
    }

    /** 立即同步一次（配对/登录/手动刷新时调用）。 */
    fun refresh() {
        if (!account.loggedIn) return
        if (!running.get()) start() else thread(isDaemon = true) { runCatching { refreshDirectory(); pull(); onChange() } }
    }

    // ---------------- 目录与密钥 ----------------

    private fun groupKey(version: Int = keyVersion): ByteArray? = keys[version]?.takeIf { it.size == 32 }

    private fun createGroupKey(): ByteArray {
        groupKey()?.let { return it }
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        keys[keyVersion] = key
        keyReady = true
        persist()
        return key
    }

    private fun wrapGroupKey(groupKey: ByteArray, target: SyncDevice, version: Int): String {
        val secret = Crypto.sharedSecret(store.privateKey, Crypto.decodePublic(target.publicKey))
        val wrappingKey = Crypto.deriveSecret(
            secret,
            "demu-account-group-v1:$deviceId:${target.id}",
            "demu-message-key-wrap-v1",
        )
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val encrypted = encrypt(wrappingKey, nonce, groupKey, "wrap-v1:${target.id}:$version".toByteArray())
        return JSONObject().put("nonce", b64(nonce)).put("ciphertext", b64(encrypted)).toString()
    }

    private fun unwrapGroupKey(source: SyncDevice, envelope: String, version: Int): Boolean = runCatching {
        val json = JSONObject(envelope)
        val secret = Crypto.sharedSecret(store.privateKey, Crypto.decodePublic(source.publicKey))
        val wrappingKey = Crypto.deriveSecret(
            secret,
            "demu-account-group-v1:${source.id}:$deviceId",
            "demu-message-key-wrap-v1",
        )
        val plain = decrypt(
            wrappingKey,
            unb64(json.getString("nonce")),
            unb64(json.getString("ciphertext")),
            "wrap-v1:$deviceId:$version".toByteArray(),
        )
        require(plain.size == 32)
        keys[version] = plain
        if (version > keyVersion) keyVersion = version
        keyReady = true
        persist()
        true
    }.getOrDefault(false)

    private fun refreshDirectory() {
        val ownKey = groupKey()
        val selfShare = ownKey?.let {
            JSONObject().put("keyVersion", keyVersion).put("envelope", wrapGroupKey(it, selfDevice(), keyVersion))
        }
        val register = JSONObject()
            .put("deviceId", deviceId)
            .put("name", deviceName)
            .put("publicKey", publicKey)
            .also { if (selfShare != null) it.put("keyShare", selfShare) }

        var (code, text) = account.api("/api/sync/register", "POST", register.toString())
        if (code !in 200..299) {
            lastError = "注册同步设备失败（HTTP $code）"
            connection = "同步不可用"
            return
        }
        var devices = parseDevices(JSONObject(text))

        // 账号下只有自己：生成群钥，并用自己公钥封装一份传上去，其它设备靠它接管。
        if (groupKey() == null && devices.size == 1) {
            val key = createGroupKey()
            val self = devices.first { it.id == deviceId }
            register.put("keyShare", JSONObject().put("keyVersion", keyVersion).put("envelope", wrapGroupKey(key, self, keyVersion)))
            val retry = account.api("/api/sync/register", "POST", register.toString())
            code = retry.first
            text = retry.second
            if (code in 200..299) devices = parseDevices(JSONObject(text))
        }

        directory = devices
        deviceCount = devices.size

        // 别人已经给我封装过密钥：解出来即可，不需要重新协商。
        val me = devices.firstOrNull { it.id == deviceId }
        val source = devices.firstOrNull { it.id == me?.keySourceDeviceId }
        if (me?.keyShare != null && source != null && me.keyVersion >= keyVersion && groupKey(me.keyVersion) == null) {
            unwrapGroupKey(source, me.keyShare, me.keyVersion)
        }

        // 有新设备加入：把当前版本群钥逐个封给它们。
        val key = groupKey()
        if (key != null) {
            val shares = JSONArray()
            devices.filter { it.keyVersion < keyVersion }.forEach { target ->
                shares.put(
                    JSONObject()
                        .put("targetDeviceId", target.id)
                        .put("keyVersion", keyVersion)
                        .put("envelope", wrapGroupKey(key, target, keyVersion)),
                )
            }
            if (shares.length() > 0) {
                val res = account.api(
                    "/api/sync/key-shares",
                    "POST",
                    JSONObject().put("deviceId", deviceId).put("shares", shares).toString(),
                )
                if (res.first in 200..299) directory = parseDevices(JSONObject(res.second))
            }
        }

        keyReady = groupKey() != null
        connection = if (keyReady) "已开启端到端加密" else "等待同账户设备授权密钥"
    }

    private fun selfDevice() = SyncDevice(deviceId, deviceName, publicKey, null, 0)

    private fun parseDevices(json: JSONObject): List<SyncDevice> {
        val array = json.optJSONArray("devices") ?: JSONArray()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("deviceId").takeIf { it.isNotBlank() } ?: continue
                val pub = item.optString("publicKey").takeIf { it.isNotBlank() } ?: continue
                add(
                    SyncDevice(
                        id = id,
                        name = item.optString("name", "设备"),
                        publicKey = pub,
                        keyShare = item.optString("keyShare").takeIf { it.isNotBlank() && it != "null" },
                        keyVersion = item.optInt("keyVersion", 0),
                        keySourceDeviceId = item.optString("keySourceDeviceId").takeIf { it.isNotBlank() && it != "null" },
                    ),
                )
            }
        }
    }

    // ---------------- 收 ----------------

    private fun pull() {
        val key = groupKey() ?: return
        while (true) {
            val (code, text) = account.api("/api/sync/events?deviceId=$deviceId&after=$cursor&limit=100")
            if (code !in 200..299) {
                lastError = if (code == 401 || code == 403) "登录已过期" else "拉取消息失败（HTTP $code）"
                return
            }
            val events = runCatching { JSONObject(text).optJSONArray("events") }.getOrNull() ?: JSONArray()
            for (index in 0 until events.length()) {
                val item = events.optJSONObject(index) ?: continue
                val event = runCatching { CipherEvent.fromJson(item) }.getOrNull() ?: continue
                processEvent(event)
                cursor = maxOf(cursor, event.sequence)
            }
            lastSyncAt = System.currentTimeMillis()
            persist()
            if (events.length() < 100) break
        }
        if (key.size != 32) return
    }

    private fun processEvent(event: CipherEvent) {
        if (messages.any { it.id == event.eventId }) return
        var source: SyncDevice? = directory.firstOrNull { it.id == event.deviceId }
        if (source == null) {
            runCatching { refreshDirectory() }
            source = directory.firstOrNull { it.id == event.deviceId }
        }
        val from = source ?: return
        val payload = runCatching { open(event, from) }.getOrNull() ?: return
        val kind = runCatching { FlowKind.valueOf(payload.optString("type")) }.getOrNull() ?: return
        // 图片把文件名放在 text 里，正文为空；文本/剪贴板也用 text。
        val body = payload.optString(if (kind == FlowKind.USER_TEXT || kind == FlowKind.CLIPBOARD) "text" else "body")
        val item = FlowMessage(
            id = event.eventId,
            kind = kind,
            sourceDeviceId = event.deviceId,
            sourceName = from.name,
            occurredAt = event.createdAt,
            title = payload.optString("title").ifBlank {
                if (kind == FlowKind.IMAGE) payload.optString("text") else payload.optString("appName")
            },
            body = body,
            address = payload.optString("address"),
            appPackage = payload.optString("packageName"),
            appName = payload.optString("appName"),
            appIcon = payload.optString("icon"),
            notificationKey = payload.optString("notificationKey"),
            thumb = payload.optString("thumb"),
            size = payload.optLong("size"),
            own = event.deviceId == deviceId,
        )
        messages = (messages.filterNot { it.id == item.id } + item).sortedByDescending { it.occurredAt }
        persist()
        onChange()
        onMessageReceived?.invoke(item)
    }

    private fun open(event: CipherEvent, source: SyncDevice): JSONObject {
        val publicKey = Crypto.decodePublic(source.publicKey)
        val signed = "demu-message-v1|${event.eventId}|${event.deviceId}|${event.createdAt}|${event.nonce}|${event.ciphertext}|${event.keyVersion}"
        require(Crypto.verify(publicKey, signed, event.signature)) { "事件签名无效" }
        val key = groupKey(event.keyVersion) ?: error("尚未获得该版本同步密钥")
        val plain = decrypt(
            key,
            unb64(event.nonce),
            unb64(event.ciphertext),
            "demu-message-v1|${event.eventId}|${event.deviceId}|${event.createdAt}|${event.keyVersion}".toByteArray(),
        )
        return JSONObject(String(plain, Charsets.UTF_8))
    }

    // ---------------- 发 ----------------

    fun sendText(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        val key = groupKey()
        if (key == null) {
            lastError = "还没拿到账户同步密钥，先让手机端同步一次"
            onChange()
            return false
        }
        val payload = JSONObject().put("type", FlowKind.USER_TEXT.name).put("text", clean.take(32_000))
        val event = seal(payload)
        val (code, _) = account.api("/api/sync/events", "POST", event.toJson().toString())
        if (code !in 200..299) {
            lastError = "发送失败（HTTP $code）"
            onChange()
            return false
        }
        val item = FlowMessage(
            id = event.eventId,
            kind = FlowKind.USER_TEXT,
            sourceDeviceId = deviceId,
            sourceName = deviceName,
            occurredAt = event.createdAt,
            body = clean,
            own = true,
        )
        messages = (messages.filterNot { it.id == item.id } + item).sortedByDescending { it.occurredAt }
        persist()
        lastError = ""
        onChange()
        return true
    }

    /**
     * 把电脑这边的一条通知推给手机（电脑 → 手机方向）。
     * 走账户通道，手机端按 APP_NOTIFICATION 处理，会出现在系统通知栏里。
     */
    fun sendNotification(app: String, title: String, body: String): Boolean {
        val key = groupKey()
        if (key == null) {
            lastError = "还没拿到账户同步密钥，手机端先同步一次"
            onChange()
            return false
        }
        val payload = JSONObject()
            .put("type", FlowKind.APP_NOTIFICATION.name)
            .put("packageName", "com.handemu.connect")
            .put("appName", app.ifBlank { "Demu 电脑" })
            .put("title", title.take(200))
            .put("body", body.take(2000))
            .put("notificationKey", "demu-pc-${UUID.randomUUID()}")
        val event = seal(payload)
        val (code, _) = account.api("/api/sync/events", "POST", event.toJson().toString())
        if (code !in 200..299) {
            lastError = "推送电脑通知失败（HTTP $code）"
            onChange()
            return false
        }
        val item = FlowMessage(
            id = event.eventId,
            kind = FlowKind.APP_NOTIFICATION,
            sourceDeviceId = deviceId,
            sourceName = deviceName,
            occurredAt = event.createdAt,
            title = title,
            body = body,
            appPackage = "com.handemu.connect",
            own = true,
        )
        messages = (messages.filterNot { it.id == item.id } + item).sortedByDescending { it.occurredAt }
        persist()
        lastError = ""
        onChange()
        return true
    }

    /** 加密 + 签名一条事件；身份就是本机。 */
    private fun seal(payload: JSONObject): CipherEvent {
        val key = groupKey() ?: error("尚未获得账户同步密钥")
        val eventId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipherText = b64(
            encrypt(
                key,
                nonce,
                payload.toString().toByteArray(),
                "demu-message-v1|$eventId|$deviceId|$now|$keyVersion".toByteArray(),
            ),
        )
        val nonceText = b64(nonce)
        return CipherEvent(
            eventId = eventId,
            deviceId = deviceId,
            createdAt = now,
            nonce = nonceText,
            ciphertext = cipherText,
            signature = Crypto.sign(
                store.privateKey,
                "demu-message-v1|$eventId|$deviceId|$now|$nonceText|$cipherText|$keyVersion",
            ),
            keyVersion = keyVersion,
        )
    }

    // ---------------- 自测钩子 ----------------

    internal fun testPrepareKey(): SyncDevice {
        if (groupKey() == null) createGroupKey()
        return selfDevice()
    }

    internal fun testDevice(): SyncDevice = selfDevice()

    internal fun testWrapFor(target: SyncDevice): String =
        wrapGroupKey(groupKey() ?: error("没有群钥"), target, keyVersion)

    internal fun testUnwrap(source: SyncDevice, envelope: String): Boolean =
        unwrapGroupKey(source, envelope, keyVersion)

    internal fun testSeal(payload: JSONObject): CipherEvent = seal(payload)

    internal fun testOpen(event: CipherEvent, source: SyncDevice): JSONObject = open(event, source)

    // ---------------- 实时 ----------------

    private fun connectRealtime() {
        if (!account.loggedIn) return
        if (groupKey() == null) return
        val token = account.token
        if (token.isBlank()) return
        val client = HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(10))
            .build()
        connection = "正在连接实时通道…"
        onChange()
        runCatching {
            client.newWebSocketBuilder()
                .header("Authorization", "Bearer $token")
                .connectTimeout(java.time.Duration.ofSeconds(12))
                .buildAsync(
                    URI.create("wss://account.handemu.com/api/sync/realtime?deviceId=$deviceId"),
                    object : WebSocket.Listener {
                        private val buffer = StringBuilder()

                        override fun onOpen(webSocket: WebSocket) {
                            socket = webSocket
                            connection = "实时同步中"
                            lastError = ""
                            onChange()
                            // 连上先补一次断线期间漏掉的事件。
                            webSocket.request(1)
                            thread(isDaemon = true) { runCatching { pull(); onChange() } }
                        }

                        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                            buffer.append(data)
                            if (last) {
                                val text = buffer.toString()
                                buffer.setLength(0)
                                thread(isDaemon = true) {
                                    runCatching {
                                        val json = JSONObject(text)
                                        val event = json.optJSONObject("event")?.let { CipherEvent.fromJson(it) }
                                        if (event != null) processEvent(event)
                                        pull()
                                    }
                                    onChange()
                                }
                            }
                            webSocket.request(1)
                            return null
                        }

                        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
                            connection = "实时通道已断开，改用轮询"
                            if (socket === webSocket) socket = null
                            onChange()
                            return null
                        }

                        override fun onError(webSocket: WebSocket, error: Throwable) {
                            lastError = "实时通道失败：${error.message}"
                            connection = "实时通道不可用，正在轮询"
                            if (socket === webSocket) socket = null
                            onChange()
                        }
                    },
                )
                .get(15, TimeUnit.SECONDS)
        }.onFailure {
            connection = "实时通道不可用，正在轮询"
            onChange()
        }
    }

    // ---------------- 加密原语 ----------------

    private fun encrypt(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(aad)
            doFinal(plain)
        }

    private fun decrypt(key: ByteArray, nonce: ByteArray, cipherText: ByteArray, aad: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(aad)
            doFinal(cipherText)
        }

    private fun b64(value: ByteArray): String = Base64.getEncoder().encodeToString(value)

    private fun unb64(value: String): ByteArray = Base64.getDecoder().decode(value)
}