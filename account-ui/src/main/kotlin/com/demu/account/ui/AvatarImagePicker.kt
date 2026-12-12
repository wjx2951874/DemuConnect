package com.demu.account.ui

import android.content.Context
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import java.io.ByteArrayOutputStream

/**
 * 头像图片处理：从相册选图 → 缩放到 320px 内 → JPEG 82% → base64 data URL。
 * 与账户 Worker 单图 200KB 上限对齐。
 */
object AvatarImage {
    private const val MAX_SIDE = 320
    private const val JPEG_QUALITY = 82

    fun readScaled(context: Context, uri: Uri): String? {
        val raw = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
        val scale = minOf(MAX_SIDE.toFloat() / bmp.width, MAX_SIDE.toFloat() / bmp.height, 1f)
        val out = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * scale).toInt().coerceAtLeast(1),
                (bmp.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else bmp
        val bos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, bos)
        val b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        return "data:image/jpeg;base64,$b64"
    }
}

/**
 * 记住一个相册选图触发器：调用返回的 lambda 打开系统相册；
 * 选中且压缩成功回调 data URL，取消 / 失败回调 null（调用方据此判断是否上传）。
 */
@Composable
fun rememberAvatarPicker(onPicked: (String?) -> Unit): () -> Unit {
    val context = androidx.compose.ui.platform.LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        onPicked(uri?.let { runCatching { AvatarImage.readScaled(context, it) }.getOrNull() })
    }
    return { launcher.launch("image/*") }
}
