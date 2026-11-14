package com.handemu.connect.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Telephony
import com.handemu.connect.DLog
import com.handemu.connect.MainActivity
import com.handemu.connect.R
import com.handemu.connect.pairing.PairingManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class SyncedSms(
    val id: String,
    val address: String,
    val body: String,
    val date: Long,
    val peerId: String,
    val sourceName: String,
    val incoming: Boolean = true,
)

/**
 * 短信同步：读取本机 Inbox，配对设备之间交换最近记录，并在新短信到达时实时推送。
 * 不代发短信，只做收件箱/新短信的跨设备可见。
 */
class SmsSyncManager(
    private val context: Context,
    private val pairing: PairingManager,
) {
    private val prefs = context.getSharedPreferences("demu_sync", Context.MODE_PRIVATE)
    private val _enabled = MutableStateFlow(prefs.getBoolean("sms_enabled", true))
    val enabled = _enabled.asStateFlow()
    private val _messages = MutableStateFlow(loadMessages())
    val messages = _messages.asStateFlow()

    init {
        pairing.addLinkMessageHandler { peerId, message -> onMessage(peerId, message) }
        pairing.addLinkConnectedListener { peerId -> requestHistory(peerId) }
    }

    fun setEnabled(value: Boolean) {
        prefs.edit().putBoolean("sms_enabled", value).apply()
        _enabled.value = value
    }

    fun hasPermission(): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

    /** 打开页面/授权后主动拉取一次，已连接设备会回传最近记录。 */
    fun refresh() {
        if (!_enabled.value) return
        pairing.connectedPeers().forEach { requestHistory(it) }
        if (hasPermission()) {
            mergeLocal(readLocalSms(100), notify = false)
        }
    }

    /** 收到本机新短信：写入本机列表，并推给所有已连接设备。 */
    fun onSmsReceived(address: String, body: String, date: Long) {
        if (!_enabled.value) return
        val record = SyncedSms(
            id = keyOf(address, date, body),
            address = address.ifBlank { "未知号码" },
            body = body,
            date = date,
            peerId = "",
            sourceName = "本机",
        )
        mergeLocal(listOf(record), notify = false)
        val payload = JSONObject()
            .put("type", "SMS_EVENT")
            .put("address", record.address)
            .put("body", record.body)
            .put("date", record.date)
            .put("sourceName", Build.MODEL ?: "本机")
        pairing.sendToAll(payload)
    }

    private fun requestHistory(peerId: String) {
        if (!_enabled.value) return
        pairing.sendToPeer(peerId, JSONObject().put("type", "SMS_REQ").put("limit", 100))
    }

    private fun onMessage(peerId: String, message: JSONObject) {
        if (!_enabled.value) return
        when (message.optString("type")) {
            "SMS_REQ" -> sendHistory(peerId)
            "SMS_LIST" -> {
                val list = message.optJSONArray("messages") ?: return
                val peerName = pairing.peers.value.firstOrNull { it.id == peerId }?.name ?: "已配对设备"
                val records = buildList {
                    for (index in 0 until list.length()) {
                        val item = list.optJSONObject(index) ?: continue
                        add(
                            SyncedSms(
                                id = keyOf(
                                    item.optString("address"),
                                    item.optLong("date"),
                                    item.optString("body"),
                                ),
                                address = item.optString("address", "未知号码"),
                                body = item.optString("body"),
                                date = item.optLong("date"),
                                peerId = peerId,
                                sourceName = peerName,
                            )
                        )
                    }
                }
                mergeLocal(records, notify = false)
            }
            "SMS_EVENT" -> {
                val peerName = pairing.peers.value.firstOrNull { it.id == peerId }?.name ?: "已配对设备"
                val record = SyncedSms(
                    id = keyOf(
                        message.optString("address"),
                        message.optLong("date"),
                        message.optString("body"),
                    ),
                    address = message.optString("address", "未知号码"),
                    body = message.optString("body"),
                    date = message.optLong("date"),
                    peerId = peerId,
                    sourceName = message.optString("sourceName", peerName),
                )
                mergeLocal(listOf(record), notify = true)
            }
        }
    }

    private fun sendHistory(peerId: String) {
        if (!hasPermission()) return
        val local = readLocalSms(100)
        val array = JSONArray()
        local.forEach { record ->
            array.put(
                JSONObject()
                    .put("address", record.address)
                    .put("body", record.body)
                    .put("date", record.date)
            )
        }
        pairing.sendToPeer(
            peerId,
            JSONObject()
                .put("type", "SMS_LIST")
                .put("messages", array)
                .put("sourceName", Build.MODEL ?: "本机")
        )
    }

    private fun readLocalSms(limit: Int): List<SyncedSms> {
        if (!hasPermission()) return emptyList()
        return runCatching {
            val rows = mutableListOf<SyncedSms>()
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                null,
                null,
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                while (cursor.moveToNext() && rows.size < limit) {
                    val address = cursor.getString(0) ?: "未知号码"
                    val body = cursor.getString(1) ?: ""
                    val date = cursor.getLong(2)
                    rows += SyncedSms(
                        id = keyOf(address, date, body),
                        address = address,
                        body = body,
                        date = date,
                        peerId = "",
                        sourceName = "本机",
                    )
                }
            }
            rows
        }.onFailure {
            DLog.i(context, "read sms failed: ${it.message}")
        }.getOrDefault(emptyList())
    }

    private fun mergeLocal(newRecords: List<SyncedSms>, notify: Boolean) {
        if (newRecords.isEmpty()) return
        val existing = _messages.value
        val merged = (newRecords + existing)
            .distinctBy { it.id }
            .sortedByDescending { it.date }
            .take(300)
        _messages.value = merged
        persist(merged)
        if (notify) {
            newRecords
                .filter { it.peerId.isNotBlank() }
                .take(3)
                .forEach { postNotification(it) }
        }
    }

    private fun postNotification(record: SyncedSms) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                val channel = NotificationChannel(
                    "demu_sms",
                    "短信同步",
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
                manager.createNotificationChannel(channel)
            }
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pending = PendingIntent.getActivity(
                context,
                7001,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                Notification.Builder(context, "demu_sms")
            } else {
                Notification.Builder(context)
            }
            builder
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("${record.sourceName} · ${record.address}")
                .setContentText(record.body.take(120))
                .setStyle(Notification.BigTextStyle().bigText(record.body))
                .setContentIntent(pending)
                .setAutoCancel(true)
            manager.notify(record.id.hashCode(), builder.build())
        }.onFailure { DLog.i(context, "sms notification failed: ${it.message}") }
    }

    private fun keyOf(address: String, date: Long, body: String): String =
        "${address.trim()}|$date|${body.hashCode()}"

    private fun persist(records: List<SyncedSms>) {
        val array = JSONArray()
        records.take(200).forEach { record ->
            array.put(
                JSONObject()
                    .put("id", record.id)
                    .put("address", record.address)
                    .put("body", record.body)
                    .put("date", record.date)
                    .put("peerId", record.peerId)
                    .put("sourceName", record.sourceName)
            )
        }
        prefs.edit().putString("sms_records", array.toString()).apply()
    }

    private fun loadMessages(): List<SyncedSms> = runCatching {
        val raw = prefs.getString("sms_records", null) ?: return emptyList()
        val array = JSONArray(raw)
        buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                add(
                    SyncedSms(
                        id = item.optString("id"),
                        address = item.optString("address"),
                        body = item.optString("body"),
                        date = item.optLong("date"),
                        peerId = item.optString("peerId"),
                        sourceName = item.optString("sourceName"),
                    )
                )
            }
        }
    }.getOrDefault(emptyList())
}
