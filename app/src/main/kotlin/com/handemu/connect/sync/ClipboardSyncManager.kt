package com.handemu.connect.sync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.handemu.connect.DLog
import com.handemu.connect.pairing.PairingManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private var lastApplied = ""

    init {
        pairing.addLinkMessageHandler { _, message ->
            if (message.optString("type") == "CLIPBOARD_SET") {
                applyRemote(message.optString("text"))
            }
        }
    }

    fun setEnabled(value: Boolean) {
        prefs.edit().putBoolean("clipboard_enabled", value).apply()
        _enabled.value = value
    }

    /** 由 MainActivity 的前台剪贴板监听调用。 */
    fun onLocalClipboard(text: String) {
        if (!_enabled.value || text.isBlank()) return
        if (text == lastApplied) {
            // 这是刚刚由远端写入引起的回调，不要原样回声。
            lastApplied = ""
            return
        }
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
