package com.handemu.connect.messages

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Base64
import android.util.LruCache
import com.handemu.connect.DLog
import java.io.ByteArrayOutputStream

/**
 * 应用图标取用：
 * - 本机直接向 PackageManager 取原始 drawable，按目标像素绘制，避免 toBitmap 把自适应图标画糊；
 * - 取到的图标同时压成 192px 无损图随加密消息发给其他设备，接收端没装该应用也能显示同一个图标。
 */
object AppIcons {
    // 渲染尺寸提到 288px 后单张约 330 KB，缓存条数必须收紧，否则低内存机型容易吃紧。
    private val renderCache = LruCache<String, Bitmap>(40)
    // 一条无损图标 base64 最长 64 KB，缓存太多会白占内存。
    private val transferCache = LruCache<String, String>(32)

    fun bitmap(context: Context, packageName: String, sizePx: Int): Bitmap? {
        if (packageName.isBlank()) return null
        val key = "$packageName@$sizePx"
        renderCache.get(key)?.let { return it }
        val bitmap = runCatching {
            render(context.packageManager.getApplicationIcon(packageName), sizePx)
        }.onFailure { DLog.i(context, "icon load failed for $packageName: ${it.message}") }.getOrNull()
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
     * 随消息传输的图标：192px，**无损**。
     *
     * 两轮都栽在同一个地方：先是 72px/质量 80 被硬放大，看着糊；换成 192px 后仍然不够，
     * 因为 WebP 有损压缩会把细线条和渐变抹掉，小图上尤其明显。应用图标是纯色块加细边，
     * 无损压出来也就十几 KB，没必要为这点体积牺牲观感。
     * API 30 起用无损 WebP，再老的系统退回 PNG。
     * 原图压到 12KB 以内：base64 约 16K 字符，低于消息传输层的 24K 字符上限，
     * 不会被截成解不开的坏图；压不进去就放弃传输图，由本机渲染兜底。
     */
    fun transferable(context: Context, packageName: String): String {
        if (packageName.isBlank()) return ""
        transferCache.get(packageName)?.let { return it }
        val bitmap = bitmap(context, packageName, 192) ?: return ""
        return encode(bitmap)
    }

    /**
     * 通知自带大图（extras 里的 largeIcon）走这条：不经过包管理器，
     * 包可见性受限或应用图标取不到时，用通知自己带的图兜底。
     */
    fun transferableFromBitmap(src: Bitmap): String {
        val scaled = Bitmap.createScaledBitmap(src, 192, 192, true)
        return encode(scaled).also { if (scaled != src) scaled.recycle() }
    }

    private fun encode(bitmap: Bitmap): String {
        val out = ByteArrayOutputStream()
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSLESS
        } else {
            Bitmap.CompressFormat.PNG
        }
        runCatching { bitmap.compress(format, 100, out) }
        if (out.size() !in 1..12_000) return ""
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun render(drawable: Drawable, size: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        return bitmap
    }
}
