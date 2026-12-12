package com.handemu.connect.privilege

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.handemu.connect.DLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 提权通道。两条通道互不依赖，各自单独授权。 */
enum class PrivilegeChannel(val key: String, val label: String) {
    Shizuku("shizuku", "Shizuku"),
    Root("root", "Root");

    companion object {
        fun from(key: String?): PrivilegeChannel =
            entries.firstOrNull { it.key == key } ?: Shizuku
    }
}

enum class ShizukuRequestResult {
    Authorized,
    Requested,
    NeedsStart,
    NotInstalled,
}

data class PrivilegeState(
    val primary: PrivilegeChannel = PrivilegeChannel.Shizuku,
    /** 主通道不可用时是否自动改用另一条。 */
    val fallback: Boolean = true,
    /** 安装状态与服务连接状态必须分开，pingBinder 只能检测后者。 */
    val shizukuInstalled: Boolean = false,
    val shizukuAvailable: Boolean = false,
    val shizukuAuthorized: Boolean = false,
    val rootAvailable: Boolean = false,
    val rootChecked: Boolean = false,
    /** 最近一次真正跑命令用的通道。 */
    val active: PrivilegeChannel? = null,
    val lastMessage: String = "",
    /** 权限自检的真实结果，用来确认“已授权”是不是真能跑命令。 */
    val selfTestOutput: String = "",
    /** Root 探测逐条实录：试了哪个 su、返回了什么。给用户看，不靠猜。 */
    val rootDetail: String = "",
    val testing: Boolean = false,
) {
    fun ready(channel: PrivilegeChannel): Boolean = when (channel) {
        PrivilegeChannel.Shizuku -> shizukuAvailable && shizukuAuthorized
        PrivilegeChannel.Root -> rootAvailable
    }

    val anyReady: Boolean get() = ready(PrivilegeChannel.Shizuku) || ready(PrivilegeChannel.Root)
}

data class ExecResult(
    val code: Int,
    val output: String,
    val channel: PrivilegeChannel?,
) {
    val ok: Boolean get() = code == 0
}

/**
 * 统一的高级权限入口：屏幕控制、静默短信、后台剪贴板都走这里。
 *
 * Shizuku 以 shell 身份执行（等价 adb shell），Root 走 su。两条通道各自授权、
 * 可指定主通道，主通道不可用时按 [PrivilegeState.fallback] 决定是否切另一条。
 */
class PrivilegeManager(private val context: Context) {
    private val prefs = context.getSharedPreferences("demu_privilege", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val checkingRoot = AtomicBoolean(false)

    private val _state = MutableStateFlow(
        PrivilegeState(
            primary = PrivilegeChannel.from(prefs.getString(KEY_PRIMARY, PrivilegeChannel.Shizuku.key)),
            fallback = prefs.getBoolean(KEY_FALLBACK, true),
            rootAvailable = prefs.getBoolean(KEY_ROOT_OK, false),
            rootChecked = prefs.getBoolean(KEY_ROOT_CHECKED, false),
        )
    )
    val state = _state.asStateFlow()

    init {
        refresh()
        runCatching {
            Shizuku.addBinderReceivedListenerSticky { refresh() }
            Shizuku.addBinderDeadListener { refresh() }
            Shizuku.addRequestPermissionResultListener { _, grantResult ->
                if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED) refresh()
            }
        }
    }

    fun setPrimary(channel: PrivilegeChannel) {
        prefs.edit().putString(KEY_PRIMARY, channel.key).apply()
        _state.update { it.copy(primary = channel) }
    }

    fun setFallback(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FALLBACK, enabled).apply()
        _state.update { it.copy(fallback = enabled) }
    }

    /** 分别刷新安装状态、运行状态和授权状态。 */
    fun refresh() {
        val installed = isShizukuInstalled()
        val available = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val authorized = runCatching {
            available && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        _state.update {
            it.copy(
                shizukuInstalled = installed,
                shizukuAvailable = available,
                shizukuAuthorized = authorized,
            )
        }
    }

    private fun isShizukuInstalled(): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(
                SHIZUKU_PACKAGE,
                PackageManager.PackageInfoFlags.of(0),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        }
        true
    }.getOrDefault(false)

    /**
     * 后台恢复后 Binder 可能稍晚于 Application/网络请求到达。
     * 屏幕共享不能只看一次缓存状态：刷新、短暂等待，再真实执行 id。
     */
    suspend fun awaitReady(timeoutMs: Long = 4_000): ExecResult {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = ExecResult(-1, "没有可用的提权通道", null)
        var rootProbe: ExecResult? = null
        do {
            refresh()
            if (_state.value.anyReady) {
                last = exec("id", TIMEOUT_SHORT)
                if (last.ok) return last
            }
            // rootAvailable=false 可能只是上次超时/拒绝留下的缓存。
            // 共享请求必须重新调用 su，不能让历史结果永久屏蔽已授权的 KernelSU。
            if (rootProbe == null &&
                (!_state.value.ready(PrivilegeChannel.Shizuku) || last.channel == PrivilegeChannel.Shizuku)
            ) {
                rootProbe = probeRoot()
                if (rootProbe.ok) return rootProbe
                last = rootProbe
            }
            delay(200)
        } while (System.currentTimeMillis() < deadline)
        refresh()
        val current = _state.value
        val details = mutableListOf<String>()
        if (current.shizukuInstalled && !current.shizukuAvailable) {
            details += "Shizuku 服务未连接"
        } else if (current.shizukuAvailable && !current.shizukuAuthorized) {
            details += "Shizuku 已连接，但 Demu 未获授权"
        }
        rootProbe?.takeIf { !it.ok }?.let {
            val output = it.output.ifBlank { "无错误输出" }.take(120)
            details += "Root 实测失败（${it.code}）：$output"
        }
        val detail = details.joinToString("；").ifBlank {
            last.output.ifBlank { "未检测到可用的 Shizuku 或 Root" }
        }
        return ExecResult(-1, detail, last.channel)
    }

    /** 已安装但未运行时直接打开 Shizuku，避免把服务未启动误报为未安装。 */
    fun openShizuku(): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return false
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    /**
     * 打开已安装的 Root 管理器。
     * 用户说「点授权没反应」的根因是之前只做探测：su 被拒后没有任何界面。
     * 这里直接拉起 KernelSU / KernelSU Next / SukiSU / APatch / Magisk 的管理界面。
     */
    fun openRootManager(): String? {
        val candidates = listOf(
            "me.weishu.kernelsu",
            "com.rifsxd.ksunext",
            "com.sukisu.ultra",
            "me.bmax.apatch",
            "com.topjohnwu.magisk",
        )
        for (pkg in candidates) {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: continue
            val ok = runCatching {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
            if (ok) return pkg
        }
        return null
    }

    /**
     * 轻量复核已授权的 Root：只跑一次已知路径的 `su -c id`。
     * 用于页面停留期间自动发现「授权被撤销」，不能让用户永远看到旧的对勾。
     */
    suspend fun verifyRoot(): Boolean = withContext(Dispatchers.IO) {
        val path = suPath ?: "su"
        val r = execArgv(listOf(path, "-c", "id"), 1_500, PrivilegeChannel.Root)
        val ok = r.code == 0 && r.output.contains("uid=0")
        if (!ok) {
            prefs.edit().putBoolean(KEY_ROOT_OK, false).apply()
            _state.update { it.copy(rootAvailable = false, rootChecked = true) }
        }
        ok
    }

    /** 真去要一次 Root 权限：发 su 请求（未决时会弹授权框），而不是只检测。 */
    suspend fun requestRoot(): ExecResult = withContext(Dispatchers.IO) {
        val paths = buildList {
            suPath?.let { add(it) }
            addAll(
                listOf(
                    "su",
                    "/data/adb/ksu/bin/su",
                    "/data/adb/magisk/su",
                    "/system/bin/su",
                    "/system/xbin/su",
                ),
            )
        }.distinct()
        var last = ExecResult(-1, "没有可用的 su", PrivilegeChannel.Root)
        for (path in paths) {
            val r = execArgv(listOf(path, "-c", "id"), 20_000, PrivilegeChannel.Root)
            if (r.code == 0 && r.output.contains("uid=0")) {
                suPath = path
                prefs.edit().putBoolean(KEY_ROOT_OK, true).putBoolean(KEY_ROOT_CHECKED, true).apply()
                _state.update { it.copy(rootAvailable = true, rootChecked = true) }
                return@withContext r
            }
            last = r
        }
        prefs.edit().putBoolean(KEY_ROOT_OK, false).putBoolean(KEY_ROOT_CHECKED, true).apply()
        _state.update { it.copy(rootAvailable = false, rootChecked = true) }
        last
    }

    fun requestShizuku(): ShizukuRequestResult {
        refresh()
        val current = _state.value
        if (current.shizukuAuthorized) return ShizukuRequestResult.Authorized
        if (current.shizukuAvailable) {
            return runCatching {
                Shizuku.requestPermission(REQUEST_CODE)
                ShizukuRequestResult.Requested
            }.onFailure {
                DLog.i(context, "shizuku request failed: ${it.message}")
            }.getOrDefault(ShizukuRequestResult.NeedsStart)
        }
        if (current.shizukuInstalled) {
            openShizuku()
            return ShizukuRequestResult.NeedsStart
        }
        return ShizukuRequestResult.NotInstalled
    }

    /**
     * 实测当前权限是否真能执行命令。
     *
     * checkSelfPermission 只代表 Shizuku 记录里授过权，不代表进程能起来
     * （被回收、binder 半死、selinux 拦截都会失败），所以这里真的跑一次 id。
     */
    fun selfTest() {
        if (_state.value.testing) return
        _state.update { it.copy(testing = true, selfTestOutput = "检测中…") }
        scope.launch {
            val result = exec("id", TIMEOUT_SHORT)
            val channel = result.channel?.label ?: "无可用通道"
            val message = if (result.ok) {
                "$channel 可用 · ${result.output.take(80)}"
            } else {
                "$channel 失败（${result.code}）· ${result.output.take(80)}"
            }
            _state.update { it.copy(testing = false, selfTestOutput = message) }
            DLog.i(context, "privilege self test: $message")
        }
    }

    /** 检测 root 是否可用（会真的跑一次 su，结果缓存到偏好里）。 */
    fun checkRoot() {
        if (!checkingRoot.compareAndSet(false, true)) return
        scope.launch {
            probeRoot()
            checkingRoot.set(false)
        }
    }

    /** 直接实测 KernelSU/Magisk，不允许历史失败缓存阻止本次检测。 */
    private suspend fun probeRoot(): ExecResult = withContext(Dispatchers.IO) {
        val attempts = mutableListOf<String>()
        var success: ExecResult? = null
        val paths = listOf(
            "su",
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/debug_ramdisk/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/magisk/su",
        )
        for (path in paths) {
            if (success != null) break
            val r = execArgv(listOf(path, "-c", "id"), 2_500, PrivilegeChannel.Root)
            attempts += "$path -c id -> ${r.code}: ${r.output.ifBlank { "(无输出)" }.replace("\n", " ").take(46)}"
            if (r.code == 0 && r.output.contains("uid=0")) {
                suPath = path
                success = r
                continue
            }
            if (r.code != -1) {
                // su 存在但换了参数形式（有的临时 root 只认 `su 0 cmd`）。
                val alt = execArgv(listOf(path, "0", "id"), 2_500, PrivilegeChannel.Root)
                attempts += "$path 0 id -> ${alt.code}: ${alt.output.ifBlank { "(无输出)" }.replace("\n", " ").take(46)}"
                if (alt.code == 0 && alt.output.contains("uid=0")) {
                    suPath = path
                    success = alt
                }
            }
        }
        // 临时 root 之后 adbd 可能就是 root，Shizuku 的 shell 直接是 uid=0。
        if (success == null && shizukuReady()) {
            val r = runCommand("id", 4_000, PrivilegeChannel.Shizuku)
            attempts += "shizuku: id -> ${r.code}: ${r.output.replace("\n", " ").take(46)}"
            if (r.ok && r.output.contains("uid=0")) success = r
        }
        val ok = success != null
        val detail = attempts.joinToString("\n").take(800)
        prefs.edit().putBoolean(KEY_ROOT_OK, ok).putBoolean(KEY_ROOT_CHECKED, true).apply()
        _state.update {
            it.copy(
                rootAvailable = ok,
                rootChecked = true,
                rootDetail = detail,
                lastMessage = if (ok) "Root 已就绪（${suPath ?: "shizuku shell"}）" else "Root 不可用，实测记录见下方",
            )
        }
        DLog.i(context, "root probe ok=$ok su=$suPath detail=${detail.replace("\n", " | ").take(300)}")
        success ?: ExecResult(-1, detail, PrivilegeChannel.Root)
    }

    /**
     * 按顺序挑一条可用通道执行命令。主通道失败时，只有开了兜底才会换另一条。
     */
    /**
     * 提权通道的自动优先级，用户不需要也不应该手动选：
     * Root 权限上限更高（不受 shell 的 SELinux 限制），也不用等 Shizuku 服务；
     * Root 不可用或这次执行失败，自动落到 Shizuku；两条都不通才报错。
     */
    private fun autoOrder(current: PrivilegeState): List<PrivilegeChannel> = buildList {
        if (current.rootAvailable) add(PrivilegeChannel.Root)
        if (current.ready(PrivilegeChannel.Shizuku)) add(PrivilegeChannel.Shizuku)
        // 两个缓存都过期时仍然两条都试一次，别让旧状态把可用通道排除在外。
        if (isEmpty()) {
            add(PrivilegeChannel.Root)
            add(PrivilegeChannel.Shizuku)
        } else if (size == 1) {
            add(PrivilegeChannel.entries.first { it != this[0] })
        }
    }

    suspend fun exec(
        command: String,
        timeoutMs: Long = TIMEOUT_NORMAL,
        /**
         * 系统设置类命令优先走 Root：Shizuku 只有 shell(uid 2000) 权限，
         * 像 svc data、部分 dumpsys 在定制 ROM 上会被拦或读不全，Root 才是同一套权限的上限。
         */
        preferRoot: Boolean = false,
    ): ExecResult =
        withContext(Dispatchers.IO) {
            refresh()
            val current = _state.value
            // 通道不再由用户选：能拿到 Root 就先 Root，拿不到再 Shizuku。
            val order = autoOrder(current)
            var last = ExecResult(-1, "没有可用的提权通道", null)
            for (channel in order) {
                // Shizuku 必须先有 Binder + 授权；Root 则直接实测 su。
                // rootAvailable 只是 UI 缓存，绝不能作为执行门禁，否则一次历史失败
                // 或 Shizuku 中途失效都会把已授权的 KernelSU 错误排除。
                if (channel == PrivilegeChannel.Shizuku && !_state.value.ready(channel)) continue

                // 先走常驻会话：省掉每条命令 fork su 的开销，这是面板「同步中」变慢的主因。
                val shell = ShellPool.get(channel)
                if (shell != null) {
                    val startedAt = System.currentTimeMillis()
                    val (code, output) = shell.run(command, timeoutMs)
                    val cost = System.currentTimeMillis() - startedAt
                    val result = ExecResult(code, output, channel)
                    DLog.i(context, "exec[${channel.label}] ${cost}ms code=$code out=${output.take(60)}")
                    if (result.ok) {
                        if (channel == PrivilegeChannel.Root) {
                            prefs.edit().putBoolean(KEY_ROOT_OK, true).putBoolean(KEY_ROOT_CHECKED, true).apply()
                            _state.update { it.copy(rootAvailable = true, rootChecked = true) }
                        }
                        _state.update { it.copy(active = channel, lastMessage = "") }
                        return@withContext result
                    }
                    if (!shell.alive) {
                        // 会话在命令执行期间断了：命令到底跑没跑无法判断，
                        // 绝不换通道重放（重启、卸载这类重放一次就是事故）。
                        ShellPool.reset(channel)
                        _state.update { it.copy(lastMessage = "${channel.label} 会话中断") }
                        return@withContext ExecResult(
                            -1,
                            "会话中断，命令状态未知：${output.take(80)}",
                            channel,
                        )
                    }
                    // 会话还活着，说明是这条命令自己失败，按原逻辑换下一条通道。
                    last = result
                    continue
                }

                val result = runCommand(command, timeoutMs, channel)
                if (result.ok) {
                    if (channel == PrivilegeChannel.Root) {
                        prefs.edit().putBoolean(KEY_ROOT_OK, true).putBoolean(KEY_ROOT_CHECKED, true).apply()
                        _state.update { it.copy(rootAvailable = true, rootChecked = true) }
                    }
                    _state.update { it.copy(active = channel, lastMessage = "") }
                    return@withContext result
                }
                // Root 通道被拒绝就标记掉，下次不再白等
                if (channel == PrivilegeChannel.Root && result.output.contains("denied", true)) {
                    prefs.edit().putBoolean(KEY_ROOT_OK, false).apply()
                    _state.update { it.copy(rootAvailable = false) }
                }
                if (channel == PrivilegeChannel.Shizuku &&
                    result.output.contains("SecurityException", true)
                ) {
                    _state.update { it.copy(shizukuAuthorized = false) }
                }
                last = result
            }
            _state.update { it.copy(lastMessage = last.output.take(120)) }
            last
        }

    /** 打开一个保活的提权进程，不向它聚合输出；生命周期由调用方管理。 */
    fun openProcess(command: String): PrivilegedProcess {
        refresh()
        val current = _state.value
        val order = autoOrder(current)
        var error = "没有可用的提权通道"
        for (channel in order) {
            if (channel == PrivilegeChannel.Shizuku && !_state.value.ready(channel)) continue
            try {
                val process = when (channel) {
                    PrivilegeChannel.Shizuku ->
                        rikka.shizuku.DemuShizukuExec.newProcess(arrayOf("sh", "-c", command))
                    PrivilegeChannel.Root -> ProcessBuilder(rootArgv(command))
                        .redirectErrorStream(true).start()
                }
                if (channel == PrivilegeChannel.Root) {
                    prefs.edit().putBoolean(KEY_ROOT_OK, true).putBoolean(KEY_ROOT_CHECKED, true).apply()
                    _state.update { it.copy(rootAvailable = true, rootChecked = true) }
                }
                _state.update { it.copy(active = channel) }
                return PrivilegedProcess(process, channel)
            } catch (t: Throwable) {
                error = "${channel.label}: ${t.message}"
            }
        }
        throw IllegalStateException(error)
    }

    /** Shizuku 是否可用。它以 shell(uid 2000) 执行，只有这条通道能抓系统播放声音。 */
    fun shizukuReady(): Boolean {
        refresh()
        return _state.value.ready(PrivilegeChannel.Shizuku)
    }

    /** 强制走 Shizuku；不可用时返回 null，由调用方降级。 */
    fun openProcessAsShell(command: String): PrivilegedProcess? {
        if (!shizukuReady()) return null
        return runCatching {
            rikka.shizuku.DemuShizukuExec.newProcess(arrayOf("sh", "-c", command)).let { process ->
                _state.update { it.copy(active = PrivilegeChannel.Shizuku) }
                PrivilegedProcess(process, PrivilegeChannel.Shizuku)
            }
        }.getOrNull()
    }

    /** 实测可用的 su 路径。临时 root / Magisk / KernelSU 各不相同，探测一次后缓存。 */
    @Volatile private var suPath: String? = null

    private fun rootArgv(command: String): List<String> = listOf(suPath ?: "su", "-c", command)

    private fun awaitProcess(process: Process, timeoutMs: Long, channel: PrivilegeChannel): ExecResult {
        val output = StringBuilder()
        val reader = Thread {
            runCatching { process.inputStream.bufferedReader().use { it.readText() } }
                .onSuccess { output.append(it) }
        }.apply { isDaemon = true; start() }
        val latch = CountDownLatch(1)
        Thread { runCatching { process.waitFor() }; latch.countDown() }
            .apply { isDaemon = true; start() }
        val finished = runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!finished) {
            runCatching { process.destroy() }
            return ExecResult(-1, "${channel.label} 执行超时", channel)
        }
        reader.join(1_000)
        val code = runCatching { process.exitValue() }.getOrDefault(-1)
        return ExecResult(code, output.toString().trim(), channel)
    }

    private fun execArgv(argv: List<String>, timeoutMs: Long, channel: PrivilegeChannel): ExecResult {
        val process = runCatching { ProcessBuilder(argv).redirectErrorStream(true).start() }
            .getOrElse { error ->
                val raw = error.message ?: ""
                // error=13 是 exec 被拒：su 文件在，但系统不让本应用执行它——
                // 通常是 Root 管理器没给 Demu 授权，或临时 root 已经失效。
                val friendly = when {
                    raw.contains("error=13") || raw.contains("Permission denied", true) ->
                        "su 拒绝执行（Root 管理器没给 Demu 授权，或临时 root 已失效）"
                    raw.contains("error=2") || raw.contains("No such file", true) -> "没有这个路径"
                    else -> raw
                }
                return ExecResult(-1, "启动失败：$friendly", channel)
            }
        return awaitProcess(process, timeoutMs, channel)
    }

    /** 指定通道打开一条持久的提权进程；Root 走实测到的 su 路径。 */
    fun openProcessAs(channel: PrivilegeChannel, command: String): PrivilegedProcess? = runCatching {
        val process = when (channel) {
            PrivilegeChannel.Shizuku ->
                rikka.shizuku.DemuShizukuExec.newProcess(arrayOf("sh", "-c", command))
            PrivilegeChannel.Root ->
                ProcessBuilder(rootArgv(command)).redirectErrorStream(true).start()
        }
        _state.update { it.copy(active = channel) }
        PrivilegedProcess(process, channel)
    }.getOrNull()

    fun runCommand(command: String, timeoutMs: Long, channel: PrivilegeChannel): ExecResult {
        val process: Process = runCatching<Process> {
            when (channel) {
                PrivilegeChannel.Shizuku -> rikka.shizuku.DemuShizukuExec.newProcess(arrayOf("sh", "-c", command))
                PrivilegeChannel.Root -> ProcessBuilder(rootArgv(command))
                    .redirectErrorStream(true)
                    .start()
            }
        }.getOrElse { error ->
            return ExecResult(-1, "${channel.label} 启动失败：${error.message}", channel)
        }

        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().use { it.readText() }
            }.onSuccess { output.append(it) }
        }.apply {
            isDaemon = true
            start()
        }

        val latch = CountDownLatch(1)
        Thread {
            runCatching { process.waitFor() }
            latch.countDown()
        }.apply {
            isDaemon = true
            start()
        }

        val finished = runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!finished) {
            runCatching { process.destroy() }
            return ExecResult(-1, "${channel.label} 执行超时", channel)
        }
        reader.join(1_000)
        val code = runCatching { process.exitValue() }.getOrDefault(-1)
        return ExecResult(code, output.toString().trim(), channel)
    }

    private companion object {
        const val KEY_PRIMARY = "primary"
        const val KEY_FALLBACK = "fallback"
        const val KEY_ROOT_OK = "root_ok"
        const val KEY_ROOT_CHECKED = "root_checked"
        const val REQUEST_CODE = 4321
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        const val TIMEOUT_SHORT = 4_000L
        const val TIMEOUT_NORMAL = 20_000L
    }
}