package com.handemu.connect.messages

import android.content.Context
import android.widget.Toast
import com.handemu.connect.DLog
import com.handemu.connect.account.DemuAccount
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** 消息中心展示项；所有正文都是在本机解密后的内容，不上传明文日志。 */
enum class FlowKind { USER_TEXT, IMAGE, SMS, APP_NOTIFICATION, CLIPBOARD }

/** 通知撤回事件：不是一条消息，不参与 FlowKind 解析。 */
private const val TYPE_NOTIFICATION_REMOVED = "notification_removed"

/** 剪贴板去重窗口：同一段内容 10 分钟内只算一条。 */
private const val ClipboardWindow = 10 * 60_000L

private fun normalizeForCompare(text: String): String =
    text.replace("\u200b", "").replace("\ufeff", "").trim().replace(Regex("\\s+"), " ")

private fun clipboardHash(text: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .take(8).joinToString("") { "%02x".format(it) }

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
    /** 来源设备随消息一起加密传输的 48px 图标（base64 PNG），接收端没装该应用也能显示。 */
    val icon: String = "",
    /**
     * 来源设备上这条通知的系统 key。
     * 收端点「打开对方 App」时把它回传，对方靠它找到自己缓存的 PendingIntent，
     * 执行一次真正的「点击通知」，从而进到对应会话而不是首页。
     */
    val notificationKey: String = "",
    /** 图片消息：本机缓存的缩略图文件路径（相对 filesDir），空表示还没拿到缩略图。 */
    val imagePath: String = "",
    /** 图片/文件消息对应的传输 id，用来在传输列表里找进度。 */
    val transferId: String = "",
    val own: Boolean = false,
    /**
     * 自己发出的消息在本端的发送状态：""=收到的/无需显示；pending=发送中；sent=已同步到云端；
     * failed=本轮发送失败、仍在待发队列等重试。只对 own 消息有意义。
     */
    val sendState: String = "",
)

data class MessageCenterState(
    val loggedIn: Boolean = false,
    val connection: String = "未登录",
    val pending: Int = 0,
    val needsKey: Boolean = false,
    val deviceCount: Int = 0,
    val lastSyncAt: Long = 0,
    val error: String = "",
    /** 本机令牌被云端判废（改过密码/重置过密码），账户本身正常，重新登录即可。 */
    val authStale: Boolean = false,
    /** 自检用：最后一次采集到通知的时间，以及最后一次成功上传的时间。 */
    val lastNotifyAt: Long = 0,
    val lastNotificationAt: Long = 0,
    val lastUploadAt: Long = 0,
)

class MessageCenter(
    private val context: Context,
    private val account: DemuAccount,
) {
    private val prefs = context.getSharedPreferences("demu_message_center", Context.MODE_PRIVATE)
    private val crypto = AccountMessageCrypto(context)
    /** 解不开的事件卡在第几个 sequence、已经重试多少轮，超过上限就跳过避免堵死。 */
    private var stuckSequence = 0L
    private var stuckCount = 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    private val _messages = MutableStateFlow(loadMessages())
    val messages = _messages.asStateFlow()
    private val _state = MutableStateFlow(MessageCenterState(pending = loadOutbox().size))
    val state = _state.asStateFlow()
    private var socket: WebSocket? = null
    private var accountJob: kotlinx.coroutines.Job? = null
    private var activeAccount = ""
    private var directory = listOf<SyncDevice>()
    private val lastNotification = mutableMapOf<String, String>()
    private val recentClipboard = mutableMapOf<String, Long>()
    private val publishLock = Any()
    private val syncRequested = AtomicLong(0)
    /** 上次设备目录注册时间：同步循环每轮都重注册是无效请求，节流到 60 秒一次。 */
    private var lastDirectoryRefresh = 0L
    /** 有新消息要发/要收时立刻叫醒同步循环，不用等下一轮 15 秒。 */
    private val syncSignal = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    var onClipboard: ((text: String, eventId: String) -> Unit)? = null

    init {
        // 历史消息里存的还是老的低清图标，升级后主动重取一次，否则用户翻旧记录只会觉得“没变化”。
        refreshIcons()
        scope.launch {
            account.state.collectLatest { state ->
                accountJob?.cancel()
                socket?.close(1000, "账户状态改变")
                socket = null
                activeAccount = ""
                _state.value = MessageCenterState(
                    loggedIn = state.loggedIn,
                    authStale = state.authStale,
                    connection = if (state.loggedIn) "正在连接" else "未登录",
                    pending = loadOutbox().size,
                )
                if (state.loggedIn && state.accountId.isNotBlank()) {
                    activeAccount = state.accountId
                    accountJob = launch { runAccount(state.accountId) }
                }
            }
        }
    }

    /**
     * 令牌失效/未登录时拒绝再上报：消息到不了对端，别在本地假装发出去。
     * 返回 true 表示这条消息直接丢弃。
     */
    private fun rejectIfStale(): Boolean {
        if (_state.value.authStale || !_state.value.loggedIn) {
            Toast.makeText(context, "登录凭证已失效，请先重新登录", Toast.LENGTH_LONG).show()
            return true
        }
        return false
    }

    fun sendText(text: String) {
        if (rejectIfStale()) return
        val clean = normalizeForCompare(text).take(8_000)
        if (clean.isEmpty()) return
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val payload = JSONObject().put("type", FlowKind.USER_TEXT.name).put("text", clean)
        // 本地群聊立即上屏；网络失败时密文留在待发队列，重连继续发送。
        accept(payload, id, crypto.deviceId, crypto.deviceName, now, true, "pending")
        enqueue(id, now, payload)
        requestSync()
    }

    /**
     * 发图片：先在本地压一张长边 1280、≤60KB 的缩略图随消息走账户通道（几十毫秒就到另一端），
     * 原图由 FileTransferManager 走 P2P 慢慢补，对方点开永远是清晰的那张。
     */
    fun sendImage(peerId: String, uri: android.net.Uri, transferId: String) {
        if (rejectIfStale()) return
        scope.launch {
            val meta = imageMeta(uri) ?: return@launch
            val thumb = thumbnailBase64(uri) ?: return@launch
            val id = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val payload = JSONObject()
                .put("type", FlowKind.IMAGE.name)
                .put("text", meta.first)
                .put("size", meta.second)
                .put("thumb", thumb)
                .put("transferId", transferId)
                .put("peerId", peerId)
            accept(payload, id, crypto.deviceId, "本机", now, own = true, sendState = "pending")
            enqueue(id, now, payload)
            requestSync()
        }
    }

    /**
     * 网页端发图：浏览器已经压过一道，这里再按同样规格压成缩略图走账户通道，
     * 不依赖 P2P 传输，网页关掉也能在手机、桌面看到这张图。
     */
    fun sendImageBytes(name: String, bytes: ByteArray) {
        if (rejectIfStale()) return
        scope.launch {
            val thumb = thumbnailBase64FromBytes(bytes) ?: return@launch
            val id = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val payload = JSONObject()
                .put("type", FlowKind.IMAGE.name)
                .put("text", name.ifBlank { "图片" }.take(60))
                .put("size", bytes.size.toLong())
                .put("thumb", thumb)
            accept(payload, id, crypto.deviceId, "本机", now, own = true, sendState = "pending")
            enqueue(id, now, payload)
            requestSync()
        }
    }

    private fun imageMeta(uri: android.net.Uri): Pair<String, Long>? = runCatching {
        var name = "图片"
        var size = 0L
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                if (nameIndex >= 0) name = cursor.getString(nameIndex) ?: name
                if (sizeIndex >= 0) size = cursor.getLong(sizeIndex)
            }
        }
        name to size
    }.getOrNull()

    private fun thumbnailBase64FromBytes(bytes: ByteArray): String? = runCatching {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (bounds.outWidth / sample > 1600 || bounds.outHeight / sample > 1600) sample *= 2
        val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: return@runCatching null
        compressToBase64(raw)
    }.getOrNull()

    /** 缩到长边 1280 再逐档降质量，压到 40KB 就停。 */
    private fun compressToBase64(raw: android.graphics.Bitmap): String {
        val maxSide = maxOf(raw.width, raw.height)
        val scaled = if (maxSide > 1280) {
            val ratio = 1280f / maxSide
            android.graphics.Bitmap.createScaledBitmap(
                raw, (raw.width * ratio).toInt().coerceAtLeast(1), (raw.height * ratio).toInt().coerceAtLeast(1), true,
            ).also { if (it !== raw) raw.recycle() }
        } else raw
        var quality = 72
        var bytes: ByteArray? = null
        while (quality >= 30) {
            val buffer = java.io.ByteArrayOutputStream()
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, buffer)
            bytes = buffer.toByteArray()
            if (bytes.size <= 40 * 1024) break
            quality -= 12
        }
        if (scaled !== raw) scaled.recycle() else scaled.recycle()
        return android.util.Base64.encodeToString(bytes ?: ByteArray(0), android.util.Base64.NO_WRAP)
    }

    /** 压成 ≤60KB 的 JPEG base64：先缩到长边 1280，再逐档降质量，压到 40KB 就停。 */
    private fun thumbnailBase64(uri: android.net.Uri): String? = runCatching {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (bounds.outWidth / sample > 1600 || bounds.outHeight / sample > 1600) sample *= 2
        val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = context.contentResolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, options)
        } ?: return@runCatching null
        val maxSide = maxOf(raw.width, raw.height)
        val scaled = if (maxSide > 1280) {
            val ratio = 1280f / maxSide
            android.graphics.Bitmap.createScaledBitmap(
                raw, (raw.width * ratio).toInt().coerceAtLeast(1), (raw.height * ratio).toInt().coerceAtLeast(1), true,
            ).also { if (it !== raw) raw.recycle() }
        } else raw
        var quality = 72
        var bytes: ByteArray? = null
        while (quality >= 30) {
            val buffer = java.io.ByteArrayOutputStream()
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, buffer)
            bytes = buffer.toByteArray()
            if (bytes.size <= 40 * 1024) break
            quality -= 12
        }
        scaled.recycle()
        bytes?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
    }.getOrNull()

    fun publishNotification(
        notificationKey: String,
        packageName: String,
        appName: String,
        title: String,
        text: String,
        occurredAt: Long,
        icon: String = "",
    ) {
        if (packageName == context.packageName || (title.isBlank() && text.isBlank())) return
        _state.value = _state.value.copy(lastNotificationAt = System.currentTimeMillis())
        val fingerprint = "$title\n$text"
        synchronized(lastNotification) {
            if (lastNotification[notificationKey] == fingerprint) return
            lastNotification[notificationKey] = fingerprint
            if (lastNotification.size > 500) {
                lastNotification.keys.take(100).forEach(lastNotification::remove)
            }
        }
        enqueue(
            stableEventId("notification:$notificationKey:$fingerprint"), occurredAt,
            JSONObject().put("type", FlowKind.APP_NOTIFICATION.name)
                .put("packageName", packageName.take(180))
                .put("appName", appName.take(100))
                .put("title", title.take(1_000))
                .put("body", text.take(16_000))
                .put("notificationKey", notificationKey.take(200))
                .also { if (icon.isNotBlank()) it.put("icon", icon.take(24_000)) },
        )
        requestSync()
    }

    /**
     * 通知被对方划掉/自动消失时调用。
     * 只撤掉系统通知，历史消息保留 —— 用户回头还能在消息页看到它来过。
     */
    fun publishNotificationRemoved(notificationKey: String) {
        if (notificationKey.isBlank()) return
        enqueue(
            stableEventId("notification_removed:$notificationKey"),
            System.currentTimeMillis(),
            JSONObject().put("type", TYPE_NOTIFICATION_REMOVED)
                .put("notificationKey", notificationKey.take(200)),
        )
        requestSync()
    }

    /**
     * 验证码短信上报。
     *
     * 事件 id 用「号码 + 时间 + 正文摘要」算，provider 变化事件重复触发时不会重复入库。
     */
    fun publishSms(address: String, body: String, occurredAt: Long) {
        val clean = body.trim()
        if (clean.isEmpty()) return
        // 广播和 provider 两条路都会各触发一次，时间戳差几百毫秒很正常。
        // eventId 按「分钟 + 正文」归并，同一分钟的同一条只入库一次；跨分钟仍算两条，
        // 用户重发验证码时不会把后一条吞掉。
        val minute = occurredAt / 60_000L
        val fingerprint = clean.replace(Regex("\\s+"), " ").take(200)
        val eventId = stableEventId("sms:$address:$minute:$fingerprint")
        val payload = JSONObject().put("type", FlowKind.SMS.name)
            .put("address", address.take(60))
            .put("body", clean.take(16_000))
        // 发出设备自己也要在列表里看到这一条：之前只进 outbox，只有对端看得到，
        // 本机像是「什么都没发生」，用户没法判断到底转出去没有。
        accept(payload, eventId, crypto.deviceId, "本机", occurredAt, own = true, sendState = "pending")
        enqueue(eventId, occurredAt, payload)
        requestSync()
    }

    fun publishClipboard(text: String) {
        if (rejectIfStale()) return
        val clean = text.trim()
        // 单字符抖动（"1"、"%") 是输入法和广告 SDK 干的，不进群聊。
        if (clean.length < 2) return
        val hash = clipboardHash(clean)
        val now = System.currentTimeMillis()
        synchronized(recentClipboard) {
            recentClipboard.entries.removeAll { now - it.value > ClipboardWindow }
            if (recentClipboard.containsKey(hash)) return
            recentClipboard[hash] = now
        }
        enqueue(
            UUID.randomUUID().toString(), System.currentTimeMillis(),
            JSONObject().put("type", FlowKind.CLIPBOARD.name).put("text", clean.take(32_000)),
        )
        requestSync()
    }

    fun refresh() = requestSync()

    /** 设备列表移除后撤销云端成员资格并轮换密钥，阻止其读取后续消息。 */
    suspend fun revokeDevice(deviceId: String) {
        val accountId = activeAccount.ifBlank { return }
        if (deviceId == crypto.deviceId) return
        account.syncRequest(
            "/api/sync/devices/$deviceId?sourceDeviceId=${crypto.deviceId}",
            method = "DELETE",
        )
        crypto.rotateGroupKey(accountId)
        refreshDirectory(accountId)
        requestSync()
    }

    /** 当前账户是否已经用同步密码接管密钥。 */
    val passphraseProtected: Boolean
        get() = activeAccount.isNotBlank() && crypto.hasPassphrase(activeAccount)

    /**
     * 设置同步密码：之后新消息都用密码派生的密钥，服务端完全不参与密钥分发。
     * 两台设备必须输入同一个密码，否则互相解不开。
     */
    fun setPassphrase(passphrase: String): String {
        val accountId = activeAccount
        if (accountId.isBlank()) return "还没登录账户"
        if (passphrase.trim().length < 6) return "同步密码至少 6 位"
        return runCatching {
            if (crypto.hasPassphrase(accountId)) return "已经设置过了"
            crypto.adoptPassphrase(accountId, passphrase.trim())
            requestSync()
            "已启用 · 以后新消息都用这个密码派生，服务端解不开"
        }.getOrElse { "设置失败：${it.message ?: "未知错误"}" }
    }

    /**
     * 手动重拉：把拉取游标退回 0，重新扫一遍云端事件。
     * 旧版本会把「暂时解不开」的事件连游标一起跳过，那些消息只能靠重拉补回来。
     */
    /**
     * 把历史消息里的图标重取一遍（只做一次）。
     *
     * 0.1.199 之前的图标是 72px 有损图，已经固化在本地存储和云端记录里——光升级客户端，
     * 老消息不会自己变清晰。这里按包名重新取本机图标覆盖掉；本机没装的应用取不到，
     * 保持原样（那种只能等对方下次发新消息时带图过来）。
     */
    fun refreshIcons() {
        if (prefs.getInt("icon_refresh", 0) >= 3) return
        scope.launch {
            val current = _messages.value
            var changed = false
            val next = current.map { item ->
                val pkg = item.appPackage.ifBlank {
                    if (item.kind == FlowKind.SMS) {
                        runCatching { android.provider.Telephony.Sms.getDefaultSmsPackage(context) }
                            .getOrNull().orEmpty()
                    } else ""
                }
                if (pkg.isBlank()) return@map item
                val fresh = AppIcons.transferable(context, pkg)
                if (fresh.isNotBlank() && fresh != item.icon) {
                    changed = true
                    item.copy(icon = fresh)
                } else item
            }
            if (changed) {
                saveMessages(next)
                _messages.value = next
            }
            prefs.edit().putInt("icon_refresh", 3).apply()
        }
    }

    fun resyncAll() {
        val accountId = activeAccount
        if (accountId.isNotBlank()) {
            prefs.edit().putLong(cursorName(accountId), 0L).apply()
            stuckSequence = 0L
            stuckCount = 0
        }
        requestSync()
    }

    private fun requestSync() {
        syncRequested.incrementAndGet()
        // 只唤醒同步循环，别关实时连接：以前这里 close 一下，发得越勤，
        // 通道越在「断开→重连」之间抖，对端只能等兜底轮询，看起来就是两端不同步。
        syncSignal.trySend(Unit)
    }

    private suspend fun runAccount(accountId: String) = supervisorScope {
        launch {
            var previousRequest = -1L
            while (true) {
                try {
                    maybeRefreshDirectory(accountId)
                    flushHolding(accountId)
                    flushOutbox(accountId)
                    pull(accountId)
                    _state.value = _state.value.copy(error = "", pending = loadOutbox().size)
                } catch (error: Exception) {
                    val message = error.message ?: "同步失败"
                    if (message.contains("AUTH_STALE")) {
                        // 令牌被云端作废：直接退出本地登录态，回到未登录引导页；
                        // 历史消息留在本机，不受退出影响。
                        account.logout()
                        return@launch
                    } else {
                        _state.value = _state.value.copy(error = message)
                    }
                }
                val requested = syncRequested.get()
                // 有实时通道时 15 秒兜底；没连上实时通道时 4 秒轮一次，避免“发出去要等十几秒”。
                val fallback = if (socket != null) 15_000L else 4_000L
                if (requested != previousRequest) {
                    previousRequest = requested
                    delay(100L)
                } else {
                    kotlinx.coroutines.withTimeoutOrNull(fallback) { syncSignal.receive() }
                }
            }
        }
        launch {
            while (true) {
                try {
                    if (directory.none { it.id == crypto.deviceId }) refreshDirectory(accountId)
                    connectRealtime(accountId)
                } catch (_: Exception) {
                }
                delay(3_000)
            }
        }
    }

    /**
     * 同步循环里的常规注册走节流：目录为空、刚换设备或距上次满 60 秒才真正请求，
     * 避免每 4~15 秒就打一次 /api/sync/register。密钥轮换、吊销设备这类事件触发的刷新
     * 仍直接调 [refreshDirectory]，不受节流限制。
     */
    private suspend fun maybeRefreshDirectory(accountId: String) {
        val now = System.currentTimeMillis()
        if (directory.isEmpty() || now - lastDirectoryRefresh >= 60_000L) {
            refreshDirectory(accountId)
            lastDirectoryRefresh = now
        }
    }

    private suspend fun refreshDirectory(accountId: String) {
        val ownKey = crypto.groupKey(accountId)
        val ownVersion = crypto.currentVersion(accountId)
        val selfShare = if (ownKey != null) {
            JSONObject()
                .put("keyVersion", ownVersion)
                .put("envelope", crypto.wrapGroupKey(ownKey, SyncDevice(crypto.deviceId, crypto.deviceName, crypto.publicKey, null, 0), ownVersion))
        } else null
        val register = JSONObject()
            .put("deviceId", crypto.deviceId)
            .put("name", crypto.deviceName)
            .put("publicKey", crypto.publicKey)
            .also { if (selfShare != null) it.put("keyShare", selfShare) }
        var response = account.syncRequest("/api/sync/register", "POST", register)
        var devices = parseDevices(response)
        if (crypto.groupKey(accountId) == null && devices.size == 1) {
            val key = crypto.createGroupKey(accountId)
            val self = devices.first { it.id == crypto.deviceId }
            response = account.syncRequest(
                "/api/sync/register", "POST", register.put(
                    "keyShare", JSONObject().put("keyVersion", crypto.currentVersion(accountId))
                        .put("envelope", crypto.wrapGroupKey(key, self, crypto.currentVersion(accountId))),
                ),
            )
            devices = parseDevices(response)
        }
        directory = devices
        val me = devices.firstOrNull { it.id == crypto.deviceId }
        val keySource = devices.firstOrNull { it.id == me?.keySourceDeviceId }
        if (me != null && me.keyShare != null && keySource != null &&
            me.keyVersion >= crypto.currentVersion(accountId) &&
            crypto.groupKey(accountId, me.keyVersion) == null
        ) {
            crypto.unwrapGroupKey(accountId, keySource, me.keyShare, me.keyVersion)
        }
        val key = crypto.groupKey(accountId)
        val currentVersion = crypto.currentVersion(accountId)
        val shares = JSONArray()
        if (key != null) {
            devices.filter { it.keyVersion < currentVersion }.forEach { target ->
                shares.put(JSONObject()
                    .put("targetDeviceId", target.id)
                    .put("keyVersion", currentVersion)
                    .put("envelope", crypto.wrapGroupKey(key, target, currentVersion)))
            }
        }
        // 用密码派生后不再往外分发密钥：分发就等于又把服务端拉回密钥链上。
        if (shares.length() > 0 && !crypto.hasPassphrase(accountId)) {
            response = account.syncRequest(
                "/api/sync/key-shares", "POST",
                JSONObject().put("deviceId", crypto.deviceId).put("shares", shares),
            )
            directory = parseDevices(response)
        }
        _state.value = _state.value.copy(
            loggedIn = true,
            deviceCount = directory.size,
            needsKey = crypto.groupKey(accountId) == null,
            connection = if (key == null) "等待同账户设备加密授权" else "已开启端到端加密",
        )
    }

    private suspend fun flushOutbox(accountId: String) {
        if (crypto.groupKey(accountId) == null) return
        val pending = loadOutbox()
        var failedAny = false
        pending.forEach { item ->
            val event = CipherEvent.fromJson(item)
            try {
                account.syncRequest("/api/sync/events", "POST", event.toJson())
                removeOutbox(event.eventId)
                markSendState(event.eventId, "sent")
            } catch (error: Exception) {
                // 这一条没发出去：留在 outbox 下轮重试，先在消息上标失败，别让它看起来像已发出。
                failedAny = true
                markSendState(event.eventId, "failed")
            }
        }
        val left = loadOutbox().size
        _state.value = _state.value.copy(
            pending = left,
            lastUploadAt = if (left == 0 && pending.isNotEmpty() && !failedAny) System.currentTimeMillis() else _state.value.lastUploadAt,
        )
    }

    private suspend fun pull(accountId: String) {
        if (crypto.groupKey(accountId) == null) return
        var after = prefs.getLong(cursorName(accountId), 0)
        while (true) {
            val result = account.syncRequest("/api/sync/events?deviceId=${crypto.deviceId}&after=$after&limit=100")
            val events = result.optJSONArray("events") ?: JSONArray()
            for (index in 0 until events.length()) {
                val event = CipherEvent.fromJson(events.getJSONObject(index))
                // 解不开（密钥还没轮到本机）或来源设备暂时不在表里时，绝不能推进游标：
                // 推过去就永久跳过这条，表现就是「有的验证码到了、有的永远不到」。
                if (!processEvent(accountId, event)) {
                    // 同一条连续解不开就先停在这里等密钥；但真解不开的（旧密钥已作废）
                    // 不能让游标永远卡住，否则后面所有消息全堵。重试够次数就放弃这一条。
                    if (stuckSequence == event.sequence) stuckCount++ else {
                        stuckSequence = event.sequence
                        stuckCount = 1
                    }
                    if (stuckCount < 30) {
                        prefs.edit().putLong(cursorName(accountId), after).apply()
                        return
                    }
                    DLog.i(context, "flow event ${event.sequence} undecryptable, skipped")
                    stuckSequence = 0L
                    stuckCount = 0
                }
                after = maxOf(after, event.sequence)
            }
            prefs.edit().putLong(cursorName(accountId), after).apply()
            _state.value = _state.value.copy(lastSyncAt = System.currentTimeMillis(), pending = loadOutbox().size)
            if (events.length() < 100) break
        }
    }

    private suspend fun connectRealtime(accountId: String) {
        if (crypto.groupKey(accountId) == null) return
        val token = account.syncToken() ?: return
        val request = Request.Builder()
            .url("wss://account.handemu.com/api/sync/realtime?deviceId=${crypto.deviceId}")
            .header("Authorization", "Bearer $token")
            .build()
        val closed = kotlinx.coroutines.CompletableDeferred<Unit>()
        val webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                _state.value = _state.value.copy(connection = "实时同步中", error = "")
                // 连上就把断线期间漏掉的事件补回来，不用等下一轮兜底轮询。
                scope.launch { runCatching { pull(accountId) } }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                scope.launch {
                    val message = runCatching { JSONObject(text) }.getOrNull() ?: return@launch
                    val event = message.optJSONObject("event") ?: return@launch
                    processEvent(accountId, CipherEvent.fromJson(event))
                    pull(accountId)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed.complete(Unit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                closed.complete(Unit)
            }
        })
        socket = webSocket
        try {
            closed.await()
        } finally {
            if (socket === webSocket) socket = null
        }
    }

    /** true 表示这条已经处理完（含重复），false 表示暂时处理不了，游标不能往前走。 */
    private suspend fun processEvent(accountId: String, event: CipherEvent): Boolean {
        if (_messages.value.any { it.id == event.eventId }) return true
        // 对方用同步密码发的消息，本机没设密码就永远解不开：直接跳过，别把游标堵住。
        if (event.keyVersion == AccountMessageCrypto.DERIVED_VERSION && !crypto.hasPassphrase(accountId)) return true
        val source = directory.firstOrNull { it.id == event.deviceId }
            ?: run {
                refreshDirectory(accountId)
                directory.firstOrNull { it.id == event.deviceId }
            }
            ?: return false
        val payload = runCatching { crypto.open(accountId, event, source) }.getOrNull() ?: return false
        accept(payload, event.eventId, event.deviceId, source.name, event.createdAt, event.deviceId == crypto.deviceId)
        return true
    }

    private fun accept(
        payload: JSONObject,
        id: String,
        sourceId: String,
        sourceName: String,
        occurredAt: Long,
        own: Boolean,
        sendState: String = "",
    ) {
        // 自己发出的消息经云端同步回来时，来源设备就是本机——一律算“我发的”，
        // 否则同一条会既出现在发送侧又出现在接收侧，看着像两台设备各说一句。
        val mine = own || sourceId == crypto.deviceId
        // 对方把通知划掉了：本机通知栏里那条也撤掉，消息列表不动。
        if (payload.optString("type") == TYPE_NOTIFICATION_REMOVED) {
            if (!mine) FlowNotifier.cancel(context, payload.optString("notificationKey"))
            return
        }
        val kind = runCatching { FlowKind.valueOf(payload.getString("type")) }.getOrNull() ?: return
        val body = payload.optString(
            if (kind == FlowKind.USER_TEXT || kind == FlowKind.CLIPBOARD || kind == FlowKind.IMAGE) "text" else "body"
        )
        // 别人复制的东西只用来更新本机剪贴板，不再记一行：一次复制只该有一条记录（发起设备那条）。
        if (kind == FlowKind.CLIPBOARD && !mine) {
            onClipboard?.invoke(body, id)
            return
        }
        val item = FlowMessage(
            id = id,
            kind = kind,
            sourceDeviceId = sourceId,
            sourceName = sourceName,
            occurredAt = occurredAt,
            title = payload.optString("title").ifBlank { payload.optString("appName") },
            body = body,
            address = payload.optString("address"),
            appPackage = payload.optString("packageName"),
            icon = payload.optString("icon"),
            notificationKey = payload.optString("notificationKey"),
            imagePath = if (kind == FlowKind.IMAGE) saveThumbnail(id, payload.optString("thumb")) else "",
            transferId = payload.optString("transferId"),
            own = mine,
            sendState = sendState,
        )
        var updated = _messages.value.filterNot { it.id == id } + item
        val window = when (kind) {
            FlowKind.CLIPBOARD -> ClipboardWindow
            FlowKind.APP_NOTIFICATION -> 120_000L
            FlowKind.SMS -> 60_000L
            else -> 0L
        }
        if (window > 0) {
            // 同一条内容只留最新一条：剪贴板是“当前状态”，短信/通知是“同一件事被两台设备各抓了一次”。
            val cutoff = occurredAt - window
            updated = updated.filterNot { old ->
                old.id != id && old.kind == kind && old.occurredAt >= cutoff &&
                    normalizeForCompare(old.body) == normalizeForCompare(body) &&
                    (kind != FlowKind.APP_NOTIFICATION || old.appPackage == item.appPackage)
            }
        }
        updated = updated.sortedBy { it.occurredAt }.takeLast(500)
        _messages.value = updated
        saveMessages(updated)
        // 对方流转过来的通知、验证码，以及主动互发的文字/图片，直接投到本机通知栏，不要求用户先打开 Demu。
        if (!mine && (kind == FlowKind.APP_NOTIFICATION || kind == FlowKind.SMS ||
                kind == FlowKind.USER_TEXT || kind == FlowKind.IMAGE)) {
            runCatching { FlowNotifier.show(context, item) }
                .onFailure { DLog.i(context, "flow notify failed: ${it.message}") }
        }
    }

    /** 刷新某条本机发出消息的发送状态（发送中 / 已同步 / 失败），同步落盘避免重启后状态丢失。 */
    private fun markSendState(id: String, state: String) {
        val current = _messages.value
        if (current.none { it.id == id }) return
        val next = current.map { if (it.id == id) it.copy(sendState = state) else it }
        _messages.value = next
        saveMessages(next)
    }

    /** 缩略图存成文件，不塞进 SharedPreferences：500 条消息各带 40KB 会把偏好文件撑爆。 */
    private fun saveThumbnail(id: String, base64: String): String {
        if (base64.isBlank()) return ""
        return runCatching {
            val bytes = android.util.Base64.decode(base64, android.util.Base64.NO_WRAP)
            val dir = java.io.File(context.filesDir, "thumbs").apply { mkdirs() }
            val file = java.io.File(dir, "$id.jpg")
            file.writeBytes(bytes)
            "thumbs/$id.jpg"
        }.getOrDefault("")
    }

    private fun enqueue(id: String, occurredAt: Long, payload: JSONObject) {
        synchronized(publishLock) {
            if (loadOutbox().any { it.optString("eventId") == id }) return
            val accountId = activeAccount.ifBlank { return }
            // 还没拿到账户同步密钥时不能丢消息：先落本地待封存队列，拿到密钥后补加密。
            val event = runCatching { crypto.seal(accountId, id, occurredAt, payload) }.getOrNull()
            if (event == null) {
                val hold = loadHolding().filterNot { it.optString("eventId") == id } + JSONObject()
                    .put("eventId", id).put("occurredAt", occurredAt).put("payload", payload)
                saveHolding(hold.takeLast(300))
                return
            }
            val pending = loadOutbox() + event.toJson()
            saveOutbox(pending.takeLast(500))
        }
    }

    /** 密钥到位或切换账户后，把待封存事件补加密进 outbox。 */
    private fun flushHolding(accountId: String) {
        synchronized(publishLock) {
            val holding = loadHolding()
            if (holding.isEmpty()) return
            val remaining = mutableListOf<JSONObject>()
            val sealed = mutableListOf<JSONObject>()
            holding.forEach { item ->
                val event = runCatching {
                    crypto.seal(
                        accountId,
                        item.optString("eventId"),
                        item.optLong("occurredAt"),
                        item.optJSONObject("payload") ?: JSONObject(),
                    )
                }.getOrNull()
                if (event == null) remaining += item else sealed += event.toJson()
            }
            if (sealed.isEmpty()) return
            saveHolding(remaining)
            saveOutbox((loadOutbox() + sealed).takeLast(500))
        }
    }

    private fun loadHolding(): List<JSONObject> = parseArray(prefs.getString("holding", null))
    private fun saveHolding(items: List<JSONObject>) {
        prefs.edit().putString("holding", JSONArray(items).toString()).apply()
        _state.value = _state.value.copy(pending = loadOutbox().size + items.size)
    }

    private fun removeOutbox(id: String) {
        synchronized(publishLock) {
            saveOutbox(loadOutbox().filterNot { it.optString("eventId") == id })
        }
    }

    private fun stableEventId(value: String): String =
        UUID.nameUUIDFromBytes(value.toByteArray(Charsets.UTF_8)).toString()

    private fun parseDevices(json: JSONObject): List<SyncDevice> {
        val array = json.optJSONArray("devices") ?: JSONArray()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.getJSONObject(index)
                add(SyncDevice(
                    id = item.getString("deviceId"), name = item.optString("name", "Android 设备"),
                    publicKey = item.getString("publicKey"),
                    keyShare = item.optString("keyShare").takeIf { it.isNotBlank() && it != "null" },
                    keyVersion = item.optInt("keyVersion", 0),
                    keySourceDeviceId = item.optString("keySourceDeviceId").takeIf { it.isNotBlank() && it != "null" },
                ))
            }
        }
    }

    private fun loadOutbox(): List<JSONObject> = parseArray(prefs.getString("outbox", null))
    private fun saveOutbox(items: List<JSONObject>) {
        prefs.edit().putString("outbox", JSONArray(items).toString()).apply()
        _state.value = _state.value.copy(pending = items.size)
    }

    private fun loadMessages(): List<FlowMessage> = parseArray(prefs.getString("messages", null)).mapNotNull { json ->
        runCatching {
            FlowMessage(
                id = json.getString("id"), kind = FlowKind.valueOf(json.getString("kind")),
                sourceDeviceId = json.getString("sourceDeviceId"), sourceName = json.optString("sourceName"),
                occurredAt = json.getLong("occurredAt"), title = json.optString("title"),
                body = json.optString("body"), address = json.optString("address"),
                appPackage = json.optString("appPackage"), icon = json.optString("icon"),
                notificationKey = json.optString("notificationKey"),
                imagePath = json.optString("imagePath"),
                transferId = json.optString("transferId"),
                own = json.optBoolean("own"),
                sendState = json.optString("sendState"),
            )
        }.getOrNull()
    }.let(::cleanClipboardHistory)

    /** 老版本把输入法抖动的“1”“%”和重复内容都存进来了，读盘时顺手清一遍（同内容只留最新一条）。 */
    private fun cleanClipboardHistory(items: List<FlowMessage>): List<FlowMessage> {
        val seen = HashSet<String>()
        val keep = BooleanArray(items.size) { true }
        for (index in items.indices.reversed()) {
            val item = items[index]
            if (item.kind != FlowKind.CLIPBOARD) continue
            val key = normalizeForCompare(item.body)
            if (key.length < 2 || !seen.add(key)) keep[index] = false
        }
        return items.filterIndexed { index, _ -> keep[index] }
    }

    private fun saveMessages(items: List<FlowMessage>) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(JSONObject().put("id", item.id).put("kind", item.kind.name)
                .put("sourceDeviceId", item.sourceDeviceId).put("sourceName", item.sourceName)
                .put("occurredAt", item.occurredAt).put("title", item.title)
                .put("body", item.body).put("address", item.address)
                .put("appPackage", item.appPackage).put("own", item.own)
                .put("sendState", item.sendState)
                .put("notificationKey", item.notificationKey)
                .put("imagePath", item.imagePath).put("transferId", item.transferId)
                .put("icon", item.icon))
        }
        prefs.edit().putString("messages", array.toString()).apply()
    }

    private fun parseArray(raw: String?): List<JSONObject> {
        val array = runCatching { JSONArray(raw ?: "[]") }.getOrDefault(JSONArray())
        return buildList { for (index in 0 until array.length()) add(array.getJSONObject(index)) }
    }

    private fun cursorName(accountId: String) = "cursor_$accountId"

    fun close() {
        socket?.close(1000, null)
        client.dispatcher.executorService.shutdown()
        scope.cancel()
    }
}
