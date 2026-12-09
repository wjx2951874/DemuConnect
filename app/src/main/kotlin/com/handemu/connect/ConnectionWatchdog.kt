package com.handemu.connect

import com.handemu.connect.privilege.PrivilegeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 利用用户已经授权的 Shizuku/Root 拉起前台服务。
 * HyperOS 划卡可能不给普通 START_STICKY 留恢复窗口，这个轻量进程负责兜底。
 */
class ConnectionWatchdog(
    private val context: android.content.Context,
    private val privilege: PrivilegeManager,
    private val scope: CoroutineScope,
) {
    private val started = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            delay(1_500)
            if (!privilege.state.value.anyReady) {
                started.set(false)
                return@launch
            }
            runCatching {
                val process = privilege.openProcess(COMMAND).process
                // 日志也重定向到 stdout，持续消费，防止输出管道写满。
                Thread { runCatching { process.inputStream.bufferedReader().forEachLine { } } }
                    .apply { isDaemon = true; name = "demu-watchdog-log"; start() }
                DLog.i(context, "connection watchdog started")
            }.onFailure {
                DLog.i(context, "connection watchdog unavailable: ${it.message}")
                started.set(false)
            }
        }
    }

    private companion object {
        // mkdir 锁避免应用重启后重复创建；旧进程消失时允许替换陈旧锁。
        val COMMAND = """
            lock=/data/local/tmp/demu/connection-watchdog.lock;
            if [ -f "${'$'}lock/pid" ]; then
              old=${'$'}(cat "${'$'}lock/pid" 2>/dev/null);
              if [ -n "${'$'}old" ] && kill -0 "${'$'}old" 2>/dev/null; then exit 0; fi;
            fi;
            rm -rf "${'$'}lock"; mkdir -p "${'$'}lock" || exit 1;
            echo ${'$'}${'$'} > "${'$'}lock/pid";
            trap 'rm -rf "${'$'}lock"' EXIT;
            while true; do
              if ! pidof com.handemu.connect >/dev/null 2>&1; then
                am start-foreground-service -n com.handemu.connect/.DemuKeepAliveService >/dev/null 2>&1 ||
                  am startservice -n com.handemu.connect/.DemuKeepAliveService >/dev/null 2>&1;
              fi;
              sleep 3;
            done
        """.trimIndent().replace('\n', ' ') + " 2>&1"
    }
}
