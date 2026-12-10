package com.handemu.connect.sync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.handemu.connect.DLog
import com.handemu.connect.pairing.PairingManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.security.MessageDigest

/** 前台读取＋Shizuku 后台增强；远端写入标记来源，避免多设备回声。 */
class ClipboardSyncManager(
    private val context: Context,
    private val pairing: PairingManager,
) {
    private val prefs = context.getSharedPreferences("demu_sync", Context.MODE_PRIVATE)
    private val _enabled = MutableStateFlow(prefs.getBoolean("clipboard_enabled", true))
    val enabled = _enabled.asStateFlow()
    private val _shizukuEnabled = MutableStateFlow(prefs.getBoolean("shizuku_clipboard", false))
    val shizukuEnabled = _shizukuEnabled.asStateFlow()
    private val _shizukuAvailable = MutableStateFlow(ShizukuClipboardBridge.isAvailable())
    val shizukuAvailable = _shizukuAvailable.asStateFlow()
    private val _shizukuAuthorized = MutableStateFlow(ShizukuClipboardBridge.hasPermission())
    val shizukuAuthorized = _shizukuAuthorized.asStateFlow()
    private var lastAppliedHash = ""
    private var lastObservedHash = prefs.getString("last_clipboard_hash", "") ?: ""
    private var lastShizukuHash = ""
    private var shizukuInitialized = false
    private val recentRemoteIds = ArrayDeque<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var cloudSync: ((String) -> Unit)? = null
    var cloudActive: () -> Boolean = { false }

    init {
        pairing.addLinkMessageHandler { _, message ->
            if (message.optString("type") == "CLIPBOARD_SET") {
                applyRemoteClipboard(message.optString("text"), "lan:${message.optLong("sentAt")}")
            }
        }
        scope.launch {
            while (true) {
                val available = ShizukuClipboardBridge.isAvailable()
                val authorized = ShizukuClipboardBridge.hasPermission()
                _shizukuAvailable.value = available
                _shizukuAuthorized.value = authorized
                // 账户云队列负责离线补发，不再要求局域网对端必须先在线。
                if (_enabled.value && _shizukuEnabled.value && authorized &&
                    (pairing.connectedPeers().isNotEmpty() || cloudActive())
                ) {
                    val text = ShizukuClipboardBridge.readText(context)
                    val hash = text?.let(::hash).orEmpty()
                    if (!shizukuInitialized) {
                        shizukuInitialized = true
                        lastShizukuHash = hash
                    } else if (!text.isNullOrBlank() && hash != lastShizukuHash) {
                        lastShizukuHash = hash
                        if (hash != lastAppliedHash && hash != lastObservedHash) onLocalClipboard(text)
                    }
                }
                if (!authorized) {
                    lastShizukuHash = ""
                    shizukuInitialized = false
                }
                delay(1_800)
            }
        }
    }

    fun setEnabled(value: Boolean) {
        prefs.edit().putBoolean("clipboard_enabled", value).apply()
        _enabled.value = value
    }

    fun setShizukuEnabled(value: Boolean) {
        prefs.edit().putBoolean("shizuku_clipboard", value).apply()
        _shizukuEnabled.value = value
        if (value) requestShizukuPermission()
    }

    fun requestShizukuPermission(): Boolean {
        val requested = ShizukuClipboardBridge.requestPermission()
        _shizukuAvailable.value = ShizukuClipboardBridge.isAvailable()
        _shizukuAuthorized.value = ShizukuClipboardBridge.hasPermission()
        return requested
    }

    fun onLocalClipboard(text: String) {
        if (!_enabled.value || text.isBlank()) return
        val hash = hash(text)
        if (hash == lastAppliedHash || hash == lastObservedHash) return
        lastObservedHash = hash
        prefs.edit().putString("last_clipboard_hash", hash).apply()
        val payload = text.take(32_000)
        pairing.sendToAll(JSONObject()
            .put("type", "CLIPBOARD_SET")
            .put("text", payload)
            .put("sentAt", System.currentTimeMillis()))
        if (cloudActive()) cloudSync?.invoke(payload)
    }

    /** 局域网与云端共用此入口，eventId 只用于抑制回环，不作为云端明文元数据。 */
    fun applyRemoteClipboard(text: String, eventId: String) {
        if (!_enabled.value || text.isBlank() || eventId in recentRemoteIds) return
        recentRemoteIds.addLast(eventId)
        while (recentRemoteIds.size > 100) recentRemoteIds.removeFirst()
        runCatching {
            lastAppliedHash = hash(text)
            lastObservedHash = lastAppliedHash
            lastShizukuHash = lastAppliedHash
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Demu 剪贴板", text))
            DLog.i(context, "clipboard applied from account, length=${text.length}")
        }.onFailure { DLog.i(context, "clipboard apply failed: ${it.message}") }
    }

    private fun hash(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
