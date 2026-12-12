package com.demu.account.ui

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap

/** 头像解码：data URL（base64）→ ImageBitmap；空串 / 解码失败返回 null，界面回退默认人形图标。 */
object DemuAvatarDecoder {
    fun decode(url: String?): ImageBitmap? {
        if (url.isNullOrBlank()) return null
        return runCatching {
            val comma = url.indexOf(',')
            val b64 = if (comma >= 0) url.substring(comma + 1) else url
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }.getOrNull()
    }
}
