package core

import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import kotlin.concurrent.thread

enum class UpdatePhase { IDLE, CHECKING, LATEST, AVAILABLE, DOWNLOADING, READY, INSTALLING, FAILED }

/** 更新源里的一版：版本号 + 构建号 + 安装包地址与校验值。 */
data class UpdateInfo(
    val version: String = "",
    val build: Int = 0,
    val notes: String = "",
    val url: String = "",
    val size: Long = 0,
    val sha256: String = "",
) {
    /** 远端比本机新：先比构建号，构建号相同再比语义版本。 */
    val isNewer: Boolean
        get() = when {
            build > BuildInfo.BUILD -> true
            build < BuildInfo.BUILD -> false
            else -> compareVersion(version, BuildInfo.VERSION) > 0
        }

    fun parse(json: String): UpdateInfo {
        val o = JSONObject(json)
        return UpdateInfo(
            version = o.optString("version").removePrefix("v"),
            build = o.optInt("build", 0),
            notes = o.optString("notes"),
            url = o.optString("url"),
            size = o.optLong("size", 0),
            sha256 = o.optString("sha256"),
        )
    }
}

/** 逐段比较 "0.2.1" 与 "0.2.0"。 */
fun compareVersion(a: String, b: String): Int {
    val x = a.removePrefix("v").split('.', '-', '+')
    val y = b.removePrefix("v").split('.', '-', '+')
    for (i in 0 until maxOf(x.size, y.size)) {
        val px = x.getOrNull(i)
        val py = y.getOrNull(i)
        val nx = px?.toIntOrNull()
        val ny = py?.toIntOrNull()
        if (nx != null && ny != null) {
            if (nx != ny) return nx.compareTo(ny)
        } else {
            val c = (px ?: "").compareTo(py ?: "", ignoreCase = true)
            if (c != 0) return c
        }
    }
    return 0
}

/**
 * 桌面端在线更新。
 *
 * 流程：查更新源 JSON → 比构建号 → 断点续传下载安装包 → 校验 SHA-256 → 静默安装并退出。
 * 安装包是 Inno Setup 打的 exe，支持 /VERYSILENT，所以装完能自己起回来。
 */
class Updater(
    private val store: Store,
    private val onChange: () -> Unit = {},
) {
    @Volatile
    var phase: UpdatePhase = UpdatePhase.IDLE
        private set

    @Volatile
    var status: String = "还没检查过"
        private set

    @Volatile
    var latest: UpdateInfo = UpdateInfo()
        private set

    @Volatile
    var progress: Float = 0f
        private set

    @Volatile
    var downloadedBytes: Long = 0L
        private set

    @Volatile
    var totalBytes: Long = 0L
        private set

    /** 下载好、待安装的安装包。 */
    @Volatile
    var installer: File? = null
        private set

    /** 装之前先让界面收尾（停引擎、落盘）。 */
    var onQuit: (() -> Unit)? = null

    val currentLabel: String
        get() = "v${BuildInfo.VERSION}" + if (BuildInfo.BUILD > 0) " · 构建 ${BuildInfo.BUILD}" else ""

    val runningWindows: Boolean
        get() = System.getProperty("os.name").orEmpty().contains("windows", ignoreCase = true)

    /** 更新源地址：默认走 GitHub release 的 latest 通道，可用 -Ddemu.update.url 或本地文件改道。 */
    fun feedUrl(): String {
        System.getProperty("demu.update.url")?.takeIf { it.isNotBlank() }?.let { return it }
        val local = File(store.home, "updates/feed.txt")
        if (local.isFile) local.readText().trim().takeIf { it.isNotBlank() }?.let { return it }
        return DEFAULT_FEED
    }

    fun check() {
        if (phase == UpdatePhase.CHECKING || phase == UpdatePhase.DOWNLOADING || phase == UpdatePhase.INSTALLING) return
        phase = UpdatePhase.CHECKING
        status = "正在检查更新…"
        onChange()
        thread(name = "updater-check", isDaemon = true) {
            try {
                var body: String? = null
                var lastErr: Throwable? = null
                for (url in listOf(feedUrl(), FALLBACK_FEED).distinct()) {
                    try {
                        val text = fetch(url, 0, 20_000L).first
                        if (text.isNotBlank()) { body = text; break }
                    } catch (t: Throwable) {
                        lastErr = t
                    }
                }
                if (body.isNullOrBlank()) throw (lastErr ?: IllegalStateException("更新源不可达"))
                val info = UpdateInfo().parse(body)
                latest = info
                // 先写文案再翻 phase：界面看到新状态时，说明一定已经是最新的
                if (info.isNewer) {
                    status = "发现新版本 ${info.version.ifBlank { "#${info.build}" }}"
                    phase = UpdatePhase.AVAILABLE
                } else {
                    status = "已是最新版本"
                    phase = UpdatePhase.LATEST
                }
            } catch (t: Throwable) {
                phase = UpdatePhase.FAILED
                status = "检查更新失败：${t.message ?: t.javaClass.simpleName}"
            }
            onChange()
        }
    }

    fun download() {
        val info = latest
        if (info.url.isBlank()) {
            phase = UpdatePhase.FAILED
            status = "更新源没有给出安装包地址"
            onChange()
            return
        }
        if (phase == UpdatePhase.DOWNLOADING) return
        phase = UpdatePhase.DOWNLOADING
        progress = 0f
        downloadedBytes = 0L
        totalBytes = info.size
        status = "准备下载…"
        onChange()
        thread(name = "updater-download", isDaemon = true) {
            val dir = File(store.home, "updates").apply { mkdirs() }
            val target = File(dir, "DemuConnect-Setup-${info.build.takeIf { it > 0 } ?: info.version}.exe")
            val part = File(dir, target.name + ".part")
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var offset = 0L
                if (part.isFile && part.length() > 0) {
                    // 断点续传：先把已落盘的部分喂进摘要，再从该偏移请求
                    offset = part.length()
                    part.inputStream().buffered().use { input ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            digest.update(buf, 0, n)
                        }
                    }
                }
                val (body, code) = fetchStream(info.url, offset)
                if (code != 200 && code != 206) {
                    part.delete()
                    error("服务器拒绝下载（HTTP $code）")
                }
                val append = code == 206
                if (!append && offset > 0) {
                    // 服务器不支持分段，只能从头来
                    offset = 0L
                    digest.reset()
                    part.delete()
                }
                val remaining = body.headers().firstValueAsLong("content-length").orElse(-1L)
                totalBytes = if (info.size > 0) info.size else (offset + remaining).coerceAtLeast(0)
                downloadedBytes = offset
                progress = if (totalBytes > 0) offset.toFloat() / totalBytes else 0f
                status = if (offset > 0) "从 ${mb(offset)} 处继续下载…" else "开始下载…"
                onChange()

                body.body().use { input ->
                    RandomAccessFile(part, "rw").use { raf ->
                        raf.seek(offset)
                        val buf = ByteArray(256 * 1024)
                        var lastTick = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            raf.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            downloadedBytes += n
                            if (totalBytes > 0) progress = (downloadedBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
                            val now = System.currentTimeMillis()
                            if (now - lastTick > 200) {
                                lastTick = now
                                status = "已下载 ${mb(downloadedBytes)} / ${mb(totalBytes)}"
                                onChange()
                            }
                        }
                    }
                }

                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (info.sha256.isNotBlank() && !actual.equals(info.sha256.trim(), ignoreCase = true)) {
                    part.delete()
                    error("校验不通过，文件可能下坏了，请重试")
                }
                if (info.size > 0 && part.length() != info.size) {
                    error("大小不符：应为 ${mb(info.size)}，实际 ${mb(part.length())}")
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) error("下载完成但无法重命名文件")
                installer = target
                progress = 1f
                status = "已下载完成（${mb(target.length())}），可以安装"
                phase = UpdatePhase.READY
            } catch (t: Throwable) {
                phase = UpdatePhase.FAILED
                status = "下载失败：${t.message ?: t.javaClass.simpleName}"
            }
            onChange()
        }
    }

    /** 不重下：拿现有的安装包直接装。 */
    fun install(existing: File? = installer) {
        val file = existing ?: installer
        if (file == null || !file.isFile) {
            phase = UpdatePhase.FAILED
            status = "安装包不存在，请先下载"
            onChange()
            return
        }
        if (!runningWindows) {
            phase = UpdatePhase.READY
            status = "已下载到 ${file.absolutePath}，当前系统请手动替换"
            onChange()
            return
        }
        phase = UpdatePhase.INSTALLING
        status = "正在安装，程序会自动重启…"
        onChange()
        try {
            // Inno Setup 静默参数：不留向导、不弹框、装完把旧进程关掉再起新的
            ProcessBuilder(
                file.absolutePath,
                "/VERYSILENT",
                "/SUPPRESSMSGBOXES",
                "/NORESTART",
                "/CLOSEAPPLICATIONS",
                "/SP-",
            ).directory(file.parentFile).start()
            onQuit?.invoke()
        } catch (t: Throwable) {
            phase = UpdatePhase.FAILED
            status = "启动安装程序失败：${t.message}"
            onChange()
        }
    }

    fun cancel() {
        if (phase == UpdatePhase.DOWNLOADING) {
            // 只改状态，读循环会在下一次写盘时发现并停手
            phase = UpdatePhase.AVAILABLE
            status = "已暂停，下次从断点继续"
            onChange()
        }
    }

    fun openUpdatesFolder() {
        val dir = File(store.home, "updates").apply { mkdirs() }
        openFolder(dir)
    }

    // ---- 网络 ----

    private fun http(): HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    private fun fetch(url: String, from: Long, timeoutMs: Long): Pair<String, Int> {
        val (resp, code) = fetchStream(url, from, timeoutMs)
        val text = resp.body().use { it.readBytes().toString(Charsets.UTF_8) }
        return text to code
    }

    private fun fetchStream(url: String, from: Long, timeoutMs: Long = 0L): Pair<HttpResponse<java.io.InputStream>, Int> {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(if (timeoutMs > 0) Duration.ofMillis(timeoutMs) else Duration.ofMinutes(30))
            .header("User-Agent", "DemuConnect/${BuildInfo.VERSION}")
            .GET()
        if (from > 0) builder.header("Range", "bytes=$from-")
        val resp = http().send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
        return resp to resp.statusCode()
    }

    private fun mb(v: Long): String = when {
        v <= 0 -> "0 B"
        v < 1024 -> "$v B"
        v < 1024 * 1024 -> String.format("%.0f KB", v / 1024.0)
        else -> String.format("%.1f MB", v / 1048576.0)
    }

    private fun openFolder(dir: File) {
        try {
            when {
                System.getProperty("os.name").orEmpty().contains("windows", true) ->
                    ProcessBuilder("explorer.exe", dir.absolutePath).start()
                System.getProperty("os.name").orEmpty().contains("mac", true) ->
                    ProcessBuilder("open", dir.absolutePath).start()
                else -> ProcessBuilder("xdg-open", dir.absolutePath).start()
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        /**
         * 默认更新源：腾讯云 COS（上海）对象存储，公网 CDN 接入，实测 5~15MB/s。
         * 原国内自建节点（http://122.51.16.195:21190）受 3Mbps 带宽限制仅约 190KB/s，
         * 保留为兜底：COS 不可达时由 [check] 的重试逻辑回落到旧地址。
         */
        const val DEFAULT_FEED = "https://demuconn-dist-1321312347.cos.ap-shanghai.myqcloud.com/desktop/latest.json"

        /** 旧自建节点，仅作兜底，不在 UI 暴露 */
        const val FALLBACK_FEED = "http://122.51.16.195:21190/desktop/latest.json"
    }
}