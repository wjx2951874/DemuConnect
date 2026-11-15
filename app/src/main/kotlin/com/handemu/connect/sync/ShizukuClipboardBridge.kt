package com.handemu.connect.sync

import android.content.ClipData
import android.content.Context
import android.os.Build
import android.os.Parcel
import com.handemu.connect.DLog
import rikka.shizuku.Shizuku
import rikka.shizuku.SystemServiceHelper

/**
 * 通过 Shizuku 的 shell 身份读取剪贴板。
 *
 * Android 10+ 的普通 App 只能在获得焦点时读剪贴板；shell 持有
 * READ_CLIPBOARD_IN_BACKGROUND，因此这里用 com.android.shell 作为调用包名，
 * 走系统 IClipboard 的 binder，在 App 退到后台时也能拿到当前文本。
 *
 * 没有 Shizuku / 未授权 / 厂商额外拦截时返回 null，由调用方回退到前台监听。
 */
object ShizukuClipboardBridge {
    const val REQUEST_CODE = 4210
    private const val SHELL_PACKAGE = "com.android.shell"

    fun isAvailable(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean =
        runCatching { isAvailable() && Shizuku.checkSelfPermission() == 0 }.getOrDefault(false)

    /** 返回 true 表示已发出授权请求或本来就有权限。 */
    fun requestPermission(): Boolean {
        if (!isAvailable()) return false
        if (hasPermission()) return true
        return runCatching {
            Shizuku.requestPermission(REQUEST_CODE)
            true
        }.getOrDefault(false)
    }

    fun readText(context: Context): String? {
        if (!hasPermission()) return null
        val transaction = runCatching {
            SystemServiceHelper.getTransactionCode("clipboard", "getPrimaryClip")
        }.getOrNull() ?: return null

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("android.content.IClipboard")
            // shell 包名让 ClipboardService 走 READ_CLIPBOARD_IN_BACKGROUND 豁免。
            data.writeString(SHELL_PACKAGE)
            if (Build.VERSION.SDK_INT >= 34) {
                data.writeString(null)
                data.writeInt(0)
                data.writeInt(0)
            } else {
                data.writeInt(0)
            }
            Shizuku.transactRemote(data, reply, transaction)
            reply.readException()
            if (reply.readInt() == 0) return null
            val clip = ClipData.CREATOR.createFromParcel(reply)
            val text = clip.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(context)
                ?.toString()
                .orEmpty()
            text.takeIf { it.isNotBlank() }
        } catch (t: Throwable) {
            DLog.i(context, "shizuku clipboard read failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
