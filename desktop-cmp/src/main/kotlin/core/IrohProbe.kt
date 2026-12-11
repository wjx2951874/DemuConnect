package core

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import kotlin.concurrent.thread

/**
 * iroh 单点验证：两个进程之间走真正的 iroh 端点做一次回环。
 * 用法：
 *   java core.IrohProbe serve <seedHex>
 *   java core.IrohProbe dial  <seedHex> <nodeId>
 * 只用于本地/CI 验证原生库与通道字节流封装，不参与界面。
 */
private fun log(text: String) {
    println(text)
    System.out.flush()
}

fun main(args: Array<String>) {
    val mode = args.getOrNull(0) ?: "serve"
    val seed = args.getOrNull(1)?.takeIf { it.length == 64 } ?: run {
        log("SEED_MISSING")
        kotlin.system.exitProcess(2)
    }
    // 允许用环境变量指定中继，便于在服务器上直接验证自建 relay 是否真的连上。
    // 填多个时走和正式启动相同的「并发测延迟选最快」逻辑。
    val candidates = splitRelays(System.getenv("DEMU_IROH_RELAYS").orEmpty())
    val (picked, latencies) = pickFastestRelay(candidates)
    log("PICK=" + (picked ?: "-") + " LAT=" + latencies)
    IrohLink.relays = picked ?: candidates.firstOrNull().orEmpty()
    IrohLink.start(seed)
    if (!IrohLink.isReady()) {
        log("AVAILABLE=${com.handemu.connect.NativeLink.available} FROM=${com.handemu.connect.NativeLink.loadedFrom}")
        log("LAST_ERROR=" + IrohLink.lastError())
        log("DIAG=" + IrohLink.diagnose())
        log("NATIVE_NOT_READY")
        kotlin.system.exitProcess(3)
    }
    val node = IrohLink.nodeId()
    log("NODE=$node")
    System.out.flush()

    when (mode) {
        "serve" -> {
            log("DIAG=" + IrohLink.diagnose())
            // 端点 bind 是立即返回的，中继握手要几秒；等一会儿再看真实状态
            Thread.sleep(8_000)
            log("DIAG_LATE=" + IrohLink.diagnose())
            // 手工收一条连接，逐步打印，便于定位卡在哪
            thread(isDaemon = true, name = "probe-accept") {
                while (true) {
                    val handle = com.handemu.connect.NativeLink.nativeTakeIncoming()
                    log("TAKE handle=$handle err=${IrohLink.lastError()}")
                    if (handle == 0L) { Thread.sleep(500); continue }
                    val prepared = com.handemu.connect.NativeLink.nativePrepareIncoming(handle)
                    log("PREPARE=$prepared path=${IrohLink.pathOf(handle)}")
                    val chan = IrohLink.channel(handle, 0)
                    log("CHAN0=$chan")
                    val reader = BufferedReader(InputStreamReader(IrohChanInputStream(chan), Charsets.UTF_8))
                    val writer = BufferedWriter(OutputStreamWriter(IrohChanOutputStream(chan), Charsets.UTF_8))
                    val line = reader.readLine()
                    log("GOT=$line path=${IrohLink.waitForPath(handle, 8_000)}")
                    writer.write("ECHO:$line\n")
                    writer.flush()
                    log("WROTE")
                    Thread.sleep(1500)
                    IrohLink.close(handle)
                }
            }
            Thread.sleep(240_000)
        }

        "dial" -> {
            val target = args.getOrNull(2)
            if (target.isNullOrBlank()) {
                log("DIAL_NO_TARGET")
                kotlin.system.exitProcess(4)
            }
            val t0 = System.currentTimeMillis()
            fun ts() = "+${System.currentTimeMillis() - t0}ms"
            var handle = 0L
            var tries = 0
            while (handle == 0L && tries < 30) {
                tries++
                handle = IrohLink.dial(target)
                if (handle == 0L) {
                    log("DIAL_RETRY#$tries ${ts()} err=${IrohLink.lastError()}")
                    Thread.sleep(1_000)
                }
            }
            log("DIALED handle=$handle ${ts()} path=${IrohLink.pathOf(handle)}")
            if (handle == 0L) {
                log("DIAL_FAILED")
                kotlin.system.exitProcess(5)
            }
            val chan = IrohLink.channel(handle, 0)
            if (chan == 0L) {
                log("CHANNEL_FAILED")
                kotlin.system.exitProcess(6)
            }
            val writer = BufferedWriter(OutputStreamWriter(IrohChanOutputStream(chan), Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(IrohChanInputStream(chan), Charsets.UTF_8))
            writer.write("hello-iroh\n")
            writer.flush()
            log("WROTE ${ts()} err=${IrohLink.lastError()}")
            val reply = reader.readLine()
            log("REPLY=$reply ${ts()} path=${IrohLink.pathOf(handle)} err=${IrohLink.lastError()}")
            if (reply != null && reply.startsWith("ECHO:hello-iroh")) log("IROH_OK") else log("IROH_BAD")
            IrohLink.close(handle)
            kotlin.system.exitProcess(if (reply != null && reply.startsWith("ECHO:hello-iroh")) 0 else 7)
        }
    }
}