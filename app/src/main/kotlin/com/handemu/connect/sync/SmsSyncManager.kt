package com.handemu.connect.sync

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.util.Base64
import com.handemu.connect.DLog
import com.handemu.connect.pairing.DeviceIdentity
import com.handemu.connect.pairing.PairingManager
import com.handemu.connect.pairing.PeerPermission
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

/** 收到即本地入库，再分别通过局域网与账户密文云同步；入库不依赖对端在线。 */
data class SyncedSms(
    val id: String,
    val source: String,
    val sourceName: String,
    val address: String,
    val body: String,
    val date: Long,
    val direction: String,
)

data class SyncedCode(
    val id: String,
    val source: String,
    val sourceName: String,
    val text: String,
    val code: String,
    val date: Long,
)

data class SmsSyncDiagnostics(
    val lastScanAt: Long = 0,
    val lastBroadcastAt: Long = 0,
    val localCount: Int = 0,
    val cloudQueuedCount: Int = 0,
)

class SmsSyncManager(
    private val context: Context,
    private val pairing: PairingManager,
    private val onCloudSms: (stableId: String, address: String, body: String, occurredAt: Long) -> Unit,
) {
    private val prefs = context.getSharedPreferences("demu_sms_sync", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val localId = DeviceIdentity(context).id
    private val _messages = MutableStateFlow(loadMessages())
    val messages = _messages.asStateFlow()
    private val _codes = MutableStateFlow(loadCodes())
    val codes = _codes.asStateFlow()
    private val _enabled = MutableStateFlow(prefs.getBoolean("enabled", true))
    val enabled = _enabled.asStateFlow()
    private val _diagnostics = MutableStateFlow(SmsSyncDiagnostics())
    val diagnostics = _diagnostics.asStateFlow()
    private var started = false
    private val enabledAt = prefs.getLong("cloud_enabled_at", 0L).also {
        if (it == 0L) prefs.edit().putLong("cloud_enabled_at", System.currentTimeMillis()).apply()
    }.let { if (it == 0L) System.currentTimeMillis() else it }
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            // 广播到达时厂商短信库可能尚未落库，延迟后统一对账。
            scope.launch {
                delay(1_500)
                reconcile()
            }
        }
    }

    init {
        pairing.addLinkMessageHandler { peerId, json ->
            if (json.optString("type") != "SMS_SYNC") return@addLinkMessageHandler
            if (!_enabled.value) return@addLinkMessageHandler
            // 短信里全是验证码，属于最高敏感度：对方没被明确授权就不能写进本机库。
            if (!pairing.isAllowed(peerId, PeerPermission.Messages)) {
                DLog.i(context, "sms denied peer=$peerId")
                return@addLinkMessageHandler
            }
            val source = json.optString("source", peerId)
            val sourceName = json.optString("source_name", peerId)
            val address = json.optString("address")
            val body = json.optString("body")
            val date = json.optLong("date", System.currentTimeMillis())
            val direction = json.optString("direction", "incoming")
            if (address.isBlank() || body.isBlank()) return@addLinkMessageHandler
            val stableId = stableId(address, body, date)
            val id = "remote:$source:$stableId"
            if (!_messages.value.any { it.id == id }) {
                merge(SyncedSms(id, source, sourceName, address, body, date, direction))
            }
        }
        pairing.addLinkConnectedListener { peerId ->
            if (!_enabled.value) return@addLinkConnectedListener
            scope.launch {
                delay(400)
                val recent = _messages.value.filter { it.source == localId }.take(30)
                recent.forEach { sms -> sendToPeer(peerId, sms) }
            }
        }
    }

    fun start() {
        if (started) return
        started = true
        runCatching {
            context.contentResolver.registerContentObserver(
                Uri.parse("content://sms/inbox"), true, observer,
            )
        }
        scope.launch {
            while (true) {
                reconcile()
                delay(60_000)
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        _enabled.value = enabled
        prefs.edit().putBoolean("enabled", enabled).apply()
    }

    fun onSmsReceived(address: String, body: String, date: Long) {
        if (!_enabled.value) return
        _diagnostics.value = _diagnostics.value.copy(lastBroadcastAt = System.currentTimeMillis())
        merge(SyncedSms(UUID.randomUUID().toString(), localId, "本机", address, body, date, "incoming"))
        publishCloud(address, body, date)
    }

    fun onVerificationCode(source: String, text: String, code: String, date: Long) {
        if (!_enabled.value || code.isBlank()) return
        val id = "code:${source}:${code}:${date / 60_000}"
        val sourceName = if (source == localId) "本机" else source
        val item = SyncedCode(id, source, sourceName, text, code, date)
        if (_codes.value.any { it.id == id }) return
        val updated = (_codes.value.filterNot { it.id == id } + item)
            .sortedByDescending { it.date }.take(100)
        _codes.value = updated
        saveCodes(updated)
    }

    /** 广播只是唤醒信号，短信库对账负责补漏；新短信才自动进入云端。 */
    fun reconcile() {
        if (!_enabled.value || !hasPermission()) return
        readLocal()
        _diagnostics.value = _diagnostics.value.copy(lastScanAt = System.currentTimeMillis())
    }

    fun refresh() {
        reconcile()
    }

    private fun merge(sms: SyncedSms) {
        val duplicate = _messages.value.any {
            it.source == sms.source && it.address == sms.address &&
                it.body == sms.body && kotlin.math.abs(it.date - sms.date) < 60_000
        }
        if (duplicate) return
        val updated = (_messages.value.filterNot { it.id == sms.id } + sms)
            .sortedByDescending { it.date }.take(300)
        _messages.value = updated
        _diagnostics.value = _diagnostics.value.copy(localCount = updated.count { it.source == localId })
        saveMessages(updated)
        if (sms.source == localId) sendToAll(sms)
    }

    private fun readLocal() {
        val uri = Telephony.Sms.Inbox.CONTENT_URI
        val projection = arrayOf("_id", "address", "body", "date")
        val local = mutableListOf<SyncedSms>()
        try {
            context.contentResolver.query(uri, projection, null, null, "date DESC")?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow("_id")
                val addressCol = cursor.getColumnIndexOrThrow("address")
                val bodyCol = cursor.getColumnIndexOrThrow("body")
                val dateCol = cursor.getColumnIndexOrThrow("date")
                var count = 0
                while (cursor.moveToNext() && count < 100) {
                    val smsId = cursor.getLong(idCol)
                    val address = cursor.getString(addressCol) ?: "未知号码"
                    val body = cursor.getString(bodyCol) ?: ""
                    val date = cursor.getLong(dateCol)
                    if (body.isNotBlank()) {
                        val sms = SyncedSms(
                            id = "local:$smsId", source = localId, sourceName = "本机",
                            address = address, body = body, date = date, direction = "incoming",
                        )
                        local += sms
                        if (date >= enabledAt) publishCloud(address, body, date)
                    }
                    count++
                }
            }
        } catch (_: Exception) {
            return
        }
        val combined = (_messages.value.filter { it.source != localId } + local + _messages.value.filter {
            it.source == localId && !it.id.startsWith("local:")
        }).distinctBy { "${it.source}|${it.address}|${it.body}|${it.date / 60_000}" }
            .sortedByDescending { it.date }.take(300)
        _messages.value = combined
        _diagnostics.value = _diagnostics.value.copy(localCount = local.size)
        saveMessages(combined)
        local.forEach(::sendToAll)
    }

    private fun publishCloud(address: String, body: String, date: Long) {
        val stableId = stableId(address, body, date)
        val published = prefs.getStringSet("cloud_ids", emptySet()).orEmpty()
        if (stableId in published) return
        prefs.edit().putStringSet("cloud_ids", (published + stableId).toList().takeLast(1_000).toSet()).apply()
        onCloudSms(stableId, address, body, date)
        _diagnostics.value = _diagnostics.value.copy(cloudQueuedCount = published.size + 1)
    }

    private fun stableId(address: String, body: String, date: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$address|$body|${date / 60_000}".toByteArray())
        return Base64.encodeToString(digest.copyOf(18), Base64.NO_WRAP or Base64.URL_SAFE)
    }

    private fun sendToAll(sms: SyncedSms) {
        // 对账每分钟都会重扫收件箱，这里必须按稳定标识去重，否则同一批短信会被反复推到局域网对端。
        val key = stableId(sms.address, sms.body, sms.date)
        if (key in lanSent()) return
        val peers = pairing.connectedPeers()
        if (peers.isEmpty()) return
        markLanSent(key)
        peers.forEach { peerId -> sendToPeer(peerId, sms) }
    }

    private fun lanSent(): Set<String> = prefs.getStringSet("lan_sent", emptySet()).orEmpty()

    private fun markLanSent(key: String) {
        val ordered = prefs.getString("lan_sent_order", "")?.split('\n')?.filter { it.isNotBlank() }.orEmpty()
        val next = (ordered + key).takeLast(400)
        prefs.edit().putString("lan_sent_order", next.joinToString("\n"))
            .putStringSet("lan_sent", next.toSet()).apply()
    }

    private fun sendToPeer(peerId: String, sms: SyncedSms) {
        pairing.sendToPeer(peerId, JSONObject()
            .put("type", "SMS_SYNC").put("source", sms.source)
            .put("source_name", sms.sourceName).put("address", sms.address)
            .put("body", sms.body).put("date", sms.date).put("direction", sms.direction))
    }

    fun hasPermission(): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED

    private fun loadMessages(): List<SyncedSms> {
        val raw = prefs.getString("messages", null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    add(SyncedSms(
                        item.getString("id"), item.optString("source"), item.optString("sourceName"),
                        item.getString("address"), item.getString("body"),
                        item.optLong("date"), item.optString("direction", "incoming"),
                    ))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveMessages(items: List<SyncedSms>) {
        val array = JSONArray()
        items.forEach { sms ->
            array.put(JSONObject().put("id", sms.id).put("source", sms.source)
                .put("sourceName", sms.sourceName).put("address", sms.address)
                .put("body", sms.body).put("date", sms.date).put("direction", sms.direction))
        }
        prefs.edit().putString("messages", array.toString()).apply()
    }

    private fun loadCodes(): List<SyncedCode> {
        val raw = prefs.getString("codes", null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    add(SyncedCode(
                        item.getString("id"), item.optString("source"), item.optString("sourceName"),
                        item.optString("text"), item.getString("code"), item.optLong("date"),
                    ))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveCodes(items: List<SyncedCode>) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(JSONObject().put("id", item.id).put("source", item.source)
                .put("sourceName", item.sourceName).put("text", item.text)
                .put("code", item.code).put("date", item.date))
        }
        prefs.edit().putString("codes", array.toString()).apply()
    }

    fun close() {
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
        scope.cancel()
    }
}
