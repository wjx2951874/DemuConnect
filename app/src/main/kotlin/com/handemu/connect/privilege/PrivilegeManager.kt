package com.handemu.connect.privilege

import android.content.Context
import com.handemu.connect.DLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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

data class PrivilegeState(
    val primary: PrivilegeChannel = PrivilegeChannel.Shizuku,
    /** 主通道不可用时是否自动改用另一条。 */
    val fallback: Boolean = true,
    val shizukuAvailable: Boolean = false,
    val shizukuAuthorized: Boolean = false,
    val rootAvailable: Boolean = false,
    val rootChecked: Boolean = false,
    /** 最近一次真正跑命令用的通道。 */
    val active: PrivilegeChannel? = null,
    val lastMessage: String = "",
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

    /** Shizuku 是否装了并且在跑。 */
    fun refresh() {
        val available = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val authorized = runCatching {
            available && Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        _state.update { it.copy(shizukuAvailable = available, shizukuAuthorized = authorized) }
    }

    /** 发出 Shizuku 授权请求；返回 false 表示没装 Shizuku。 */
    fun requestShizuku(): Boolean {
        refresh()
        val current = _state.value
        if (!current.shizukuAvailable) return false
        if (current.shizukuAuthorized) return true
        return runCatching {
            Shizuku.requestPermission(REQUEST_CODE)
            true
        }.onFailure { DLog.i(context, "shizuku request failed: ${it.message}") }.getOrDefault(false)
    }

    /** 检测 root 是否可用（会真的跑一次 su，结果缓存到偏好里）。 */
    fun checkRoot() {
        if (!checkingRoot.compareAndSet(false, true)) return
        scope.launch {
            val result = runCommand("id", TIMEOUT_SHORT, PrivilegeChannel.Root)
            val ok = result.ok && result.output.contains("uid=0")
            prefs.edit().putBoolean(KEY_ROOT_OK, ok).putBoolean(KEY_ROOT_CHECKED, true).apply()
            _state.update {
                it.copy(
                    rootAvailable = ok,
                    rootChecked = true,
                    lastMessage = if (ok) "Root 已就绪" else "Root 不可用：${result.output.take(60)}",
                )
            }
            checkingRoot.set(false)
            DLog.i(context, "root check ok=$ok output=${result.output.take(80)}")
        }
    }

    /**
     * 按顺序挑一条可用通道执行命令。主通道失败时，只有开了兜底才会换另一条。
     */
    suspend fun exec(command: String, timeoutMs: Long = TIMEOUT_NORMAL): ExecResult =
        withContext(Dispatchers.IO) {
            refresh()
            val current = _state.value
            val order = buildList {
                add(current.primary)
                if (current.fallback) {
                    addAll(PrivilegeChannel.entries.filter { it != current.primary })
                }
            }
            var last = ExecResult(-1, "没有可用的提权通道", null)
            for (channel in order) {
                if (!_state.value.ready(channel)) continue
                val result = runCommand(command, timeoutMs, channel)
                if (result.ok) {
                    _state.update { it.copy(active = channel, lastMessage = "") }
                    return@withContext result
                }
                // Root 通道被拒绝就标记掉，下次不再白等
                if (channel == PrivilegeChannel.Root && result.output.contains("denied", true)) {
                    prefs.edit().putBoolean(KEY_ROOT_OK, false).apply()
                    _state.update { it.copy(rootAvailable = false) }
                }
                last = result
            }
            _state.update { it.copy(lastMessage = last.output.take(120)) }
            last
        }

    fun runCommand(command: String, timeoutMs: Long, channel: PrivilegeChannel): ExecResult {
        val process: Process = runCatching<Process> {
            when (channel) {
                PrivilegeChannel.Shizuku -> rikka.shizuku.DemuShizukuExec.newProcess(arrayOf("sh", "-c", command))
                PrivilegeChannel.Root -> ProcessBuilder("su", "-c", command)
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
        const val TIMEOUT_SHORT = 4_000L
        const val TIMEOUT_NORMAL = 20_000L
    }
}