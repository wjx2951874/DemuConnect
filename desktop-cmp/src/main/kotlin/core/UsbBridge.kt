package core

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * USB 数据线通道。
 *
 * 不碰 USB 端点，也不写 WinUSB 驱动——走的是 adb 的端口转发：
 * `adb forward tcp:47822 tcp:47822` 把手机的固定监听口映射成本机 127.0.0.1:47822，
 * 之后整条链路就是普通 TCP，现有的握手、分发、屏幕协议全部原样复用。
 *
 * 参考了 nectarlink 的做法（core/usb.rs），它同样只用 adb forward。
 */
object UsbBridge {

    /** 和手机端 PairingManager.USB_PORT 必须一致。 */
    const val LOCAL_PORT = 47822

    data class AdbDevice(val serial: String, val state: String, val model: String) {
        val usable: Boolean get() = state == "device"
    }

    private val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")

    @Volatile private var cachedAdb: String? = null
    @Volatile private var probed = false

    /**
     * 找 adb：SDK 环境变量 → Android Studio 默认目录 → PATH。
     * 找不到就返回 null，界面提示用户装 platform-tools，绝不自作主张去下载。
     */
    fun adbPath(): String? {
        if (probed) return cachedAdb
        synchronized(this) {
            if (probed) return cachedAdb
            cachedAdb = locate()
            probed = true
            return cachedAdb
        }
    }

    private fun locate(): String? {
        val exe = if (isWindows) "adb.exe" else "adb"
        val candidates = buildList {
            listOf("ANDROID_HOME", "ANDROID_SDK_ROOT").forEach { key ->
                System.getenv(key)?.takeIf { it.isNotBlank() }?.let {
                    add(File(File(it, "platform-tools"), exe))
                }
            }
            if (isWindows) {
                System.getenv("LOCALAPPDATA")?.let {
                    add(File(File(File(it, "Android"), "Sdk"), "platform-tools/$exe"))
                }
            } else {
                add(File(System.getProperty("user.home"), "Android/Sdk/platform-tools/$exe"))
            }
        }
        candidates.firstOrNull { it.isFile && it.canExecute() }?.let { return it.absolutePath }

        // PATH：用一条无害的子命令确认它能跑起来。
        val inPath = exec(listOf(exe, "version"), 8_000)
        return if (inPath != null) exe else null
    }

    /** 跑一条 adb 命令，返回合并后的输出；超时或进程起不来返回 null。 */
    private fun exec(command: List<String>, timeoutMs: Long): String? {
        return runCatching {
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                return null
            }
            output
        }.getOrNull()
    }

    private fun adb(vararg args: String): String? {
        val path = adbPath() ?: return null
        return exec(listOf(path) + args.toList(), 20_000)
    }

    /** `adb devices -l` 的输出解析成列表。 */
    fun devices(): List<AdbDevice> {
        val output = adb("devices", "-l") ?: return emptyList()
        return output.lineSequence()
            .map { it.trim() }
            // adb 会在首行前面插空行，还会打印 "List of devices attached"、
            // "adb server version..." 这类提示。以前只丢第一行，结果把标题当成了一台设备。
            .filter { line ->
                line.isNotBlank() &&
                    !line.startsWith("*") &&
                    !line.startsWith("List of devices") &&
                    !line.startsWith("adb ") &&
                    !line.contains("daemon") &&
                    !line.contains("adb server")
            }
            .mapNotNull { line ->
                val parts = line.split(Regex("\\s+"))
                if (parts.size < 2) return@mapNotNull null
                val state = parts[1]
                if (state !in STATES) return@mapNotNull null
                val model = parts.firstOrNull { it.startsWith("model:") }?.removePrefix("model:") ?: ""
                AdbDevice(parts[0], state, model)
            }
            .toList()
    }

    /** adb 认得的设备状态；不在这张表里的一律不是设备行。 */
    private val STATES = setOf(
        "device", "offline", "unauthorized", "recovery", "sideload", "bootloader",
        "host", "no", "connecting", "authorizing",
    )

    /** 把手机的 47822 映射到本机 47822。重复调用是幂等的。 */
    fun forward(serial: String): Boolean {
        if (serial.isBlank()) return false
        // 先清掉可能残留的同端口规则，避免指向一台已经拔掉的设备。
        adb("-s", serial, "forward", "--remove", "tcp:$LOCAL_PORT")
        val output = adb("-s", serial, "forward", "tcp:$LOCAL_PORT", "tcp:$LOCAL_PORT")
        return output != null && !output.contains("error", ignoreCase = true) &&
            !output.contains("cannot", ignoreCase = true)
    }

    fun cancel(serial: String) {
        if (serial.isBlank()) return
        adb("-s", serial, "forward", "--remove", "tcp:$LOCAL_PORT")
    }

    /** 给界面看的一句话状态。 */
    fun describe(): String {
        val path = adbPath() ?: return "没找到 adb，装一个 platform-tools 就能用数据线"
        val list = devices()
        if (list.isEmpty()) return "adb 已就绪，插上数据线并打开 USB 调试即可"
        val ready = list.filter { it.usable }
        if (ready.isEmpty()) {
            val waiting = list.firstOrNull()
            return "检测到设备但不可用（${waiting?.state ?: "unknown"}），手机上点一下「允许调试」"
        }
        return "数据线已连上 ${ready.size} 台"
    }
}