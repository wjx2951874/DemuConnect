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

/**
 * 跨设备剪贴板：只同步文本。
 *
 * Android 10 起后台应用读剪贴板会被系统拦截，所以写入端由前台 Activity 的
 * 剪贴板监听驱动；接收端在任意已连接状态下写入系统剪贴板。
 */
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
    private var lastApplied = ""
    private var lastSent = ""
    private var lastSentAt = 0L
    private var lastShizukuText = ""
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        pairing.addLinkMessageHandler { _, message ->
            if (message.optString("type") == "CLIPBOARD_SET") {
                applyRemote(message.optString("text"))
            }
        }
        // Shizuku 模式用轮询读取；普通模式仍由 Activity 的前台监听触发。
        scope.launch {
            while (true) {
                val available = ShizukuClipboardBridge.isAvailable()
                val authorized = ShizukuClipboardBridge.hasPermission()
                _shizukuAvailable.value = available
                _shizukuAuthorized.value = authorized
                if (_shizukuEnabled.value && authorized && pairing.connectedPeers().isNotEmpty()) {
                    val text = ShizukuClipboardBridge.readText(context)
                    if (!text.isNullOrBlank() && text != lastShizukuText) {
                        lastShizukuText = text
                        if (text == lastApplied) {
                            lastApplied = ""
                        } else {
                            onLocalClipboard(text)
                        }
                    }
                }
                if (!authorized) lastShizukuText = ""
                delay(900)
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

    /** 由 MainActivity 的前台剪贴板监听调用。 */
    fun onLocalClipboard(text: String) {
        if (!_enabled.value || text.isBlank()) return
        if (text == lastApplied) {
            // 这是刚刚由远端写入引起的回调，不要原样回声。
            lastApplied = ""
            return
        }
        val now = System.currentTimeMillis()
        if (text == lastSent && now - lastSentAt < 1500) return
        lastSent = text
        lastSentAt = now
        val payload = text.take(100_000)
        pairing.sendToAll(
            JSONObject()
                .put("type", "CLIPBOARD_SET")
                .put("text", payload)
                .put("sentAt", System.currentTimeMillis())
        )
    }

    private fun applyRemote(text: String) {
        if (!_enabled.value || text.isBlank()) return
        runCatching {
            lastApplied = text
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Demu 剪贴板", text))
            DLog.i(context, "clipboard applied from peer, length=${text.length}")
        }.onFailure { DLog.i(context, "clipboard apply failed: ${it.message}") }
    }
}
