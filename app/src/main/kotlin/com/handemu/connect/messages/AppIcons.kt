package com.handemu.connect.messages

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.util.Base64
import android.util.LruCache
import java.io.ByteArrayOutputStream

/**
 * 应用图标取用：
 * - 本机直接向 PackageManager 取原始 drawable，按目标像素绘制，避免 toBitmap 把自适应图标画糊；
 * - 取到的图标同时压成 72px WebP 随加密消息发给其他设备，接收端没装该应用也能显示同一个图标。
 */
object AppIcons {
    private val renderCache = LruCache<String, Bitmap>(96)
    private val transferCache = LruCache<String, String>(96)

    fun bitmap(context: Context, packageName: String, sizePx: Int): Bitmap? {
        if (packageName.isBlank()) return null
        val key = "$packageName@$sizePx"
        renderCache.get(key)?.let { return it }
        val bitmap = runCatching {
            render(context.packageManager.getApplicationIcon(packageName), sizePx)
        }.getOrNull()
        if (bitmap != null) renderCache.put(key, bitmap)
        return bitmap
    }

    fun decode(base64: String): Bitmap? {
        if (base64.isBlank()) return null
        return runCatching {
            val bytes = Base64.decode(base64, Base64.NO_WRAP)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }

    /**
     * 随消息传输的图标：192px WebP（质量 92）。
     *
     * 以前是 72px / 质量 80，上限 12 KB——在 3x 屏上图标按 42dp 显示需要 126px，
     * 72px 等于被硬拉大将近一倍，边缘全是糊的，和系统通知栏里那个图标完全不是一个档次。
     * 应用图标大多是扁平色块，192px 照样压得很小，实测 3–10 KB，不会明显撑大密文。
     */
    fun transferable(context: Context, packageName: String): String {
        if (packageName.isBlank()) return ""
        transferCache.get(packageName)?.let { return it }
        val bitmap = bitmap(context, packageName, 192) ?: return ""
        val out = ByteArrayOutputStream()
        runCatching { bitmap.compress(Bitmap.CompressFormat.WEBP, 92, out) }
        if (out.size() !in 1..32_000) return ""
        val text = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        if (text.isNotEmpty()) transferCache.put(packageName, text)
        return text
    }

    private fun render(drawable: Drawable, size: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        return bitmap
    }
}
