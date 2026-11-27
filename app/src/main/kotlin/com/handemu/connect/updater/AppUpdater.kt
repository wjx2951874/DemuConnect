package com.handemu.connect.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 应用内更新：客户端只认一份 latest.json，谁发布就把谁的最新包放上去。
 * 双端（Connect / Steps 以后）都读同一套协议，字段保持一致。
 */
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val url: String,
    val fallbackUrl: String,
    val size: Long,
    val sha256: String,
    val notes: String,
    val force: Boolean,
)

object AppUpdater {

    /** R2 公共桶 handemu-app-releases 的 r2.dev 域名，connect/ 前缀下放 latest.json 与 APK */
    private const val ENDPOINT = "https://pub-0d14ad5292154fe3b7beebfdf38d72f4.r2.dev/connect/latest.json"

    /** 自定义域名兜底（同一桶） */
    private const val ENDPOINT_FALLBACK = "https://dl.handemu.com/connect/latest.json"

    /** 返回比当前版本新的版本信息；已是最新或检查失败返回 null。 */
    suspend fun check(currentVersionCode: Int): UpdateInfo? = withContext(Dispatchers.IO) {
        val body = fetchText(ENDPOINT) ?: fetchText(ENDPOINT_FALLBACK) ?: return@withContext null
        val info = parse(body) ?: return@withContext null
        if (info.versionCode > currentVersionCode) info else null
    }

    /** 下载到 cache/updates 并做 sha256 校验；下载源失败会自动换兜底地址。 */
    suspend fun download(
        context: Context,
        info: UpdateInfo,
        onProgress: (Int) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "DemuConnect-${info.versionName}.apk")
        if (target.exists() && info.sha256.isNotBlank() && sha256(target) == info.sha256) {
            return@withContext target
        }
        // 只保留当前要装的那一份，避免缓存里堆旧包
        dir.listFiles()?.forEach { if (it != target) it.delete() }

        val part = File(dir, "download.part")
        val sources = listOfNotNull(
            info.url.takeIf { it.isNotBlank() },
            info.fallbackUrl.takeIf { it.isNotBlank() },
        )
        var reason = ""
        for (src in sources) {
            val got = runCatching { downloadTo(src, part, info.size, onProgress) }.isSuccess
            if (got) {
                val okSum = info.sha256.isBlank() || sha256(part) == info.sha256
                if (okSum) {
                    if (!part.renameTo(target)) {
                        part.copyTo(target, overwrite = true)
                        part.delete()
                    }
                    return@withContext target
                }
                reason = "安装包校验失败"
            } else {
                reason = "下载失败"
            }
            part.delete()
        }
        throw IllegalStateException(reason.ifBlank { "下载失败" })
    }

    /**
     * 拉起系统安装器。返回 null 表示已经拉起；返回文案表示需要用户先处理。
     */
    fun install(context: Context, file: File): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return "已打开「安装未知应用」设置，允许 DemuConnect 后回来再点一次安装"
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent); null }
            .getOrElse { "无法打开安装器：${it.message}" }
    }

    private fun fetchText(rawUrl: String): String? = runCatching {
        val conn = (URL("$rawUrl?t=${System.currentTimeMillis()}").openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 15000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Cache-Control", "no-cache")
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun parse(body: String): UpdateInfo? = runCatching {
        val o = JSONObject(body)
        UpdateInfo(
            versionCode = o.optInt("versionCode"),
            versionName = o.optString("versionName"),
            url = o.optString("url"),
            fallbackUrl = o.optString("fallbackUrl"),
            size = o.optLong("size"),
            sha256 = o.optString("sha256"),
            notes = o.optString("notes"),
            force = o.optBoolean("force", false),
        )
    }.getOrNull()?.takeIf { it.versionCode > 0 && it.versionName.isNotBlank() }

    private fun downloadTo(rawUrl: String, part: File, expected: Long, onProgress: (Int) -> Unit) {
        val conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 30000
            setRequestProperty("Cache-Control", "no-cache")
        }
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            val total = if (conn.contentLengthLong > 0) conn.contentLengthLong else expected
            var done = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    out.flush()
                }
            }
            if (done <= 0) error("空文件")
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { String.format("%02x", it) }
    }
}
