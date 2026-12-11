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

        // 按需开流的端到端用例：A 只等，B 连上之后自己开一条数据流灌数据。
        // 这正是跨网看画面的动作，只是把视频换成了确定性字节。
        // USB 通道自检：不连设备，只看 adb 能不能找到、有没有可用的手机。
        "usb" -> {
            log("ADB=" + (UsbBridge.adbPath() ?: "-"))
            log("STATUS=" + UsbBridge.describe())
            UsbBridge.devices().forEach { log("DEV=${it.serial} state=${it.state} model=${it.model}") }
            kotlin.system.exitProcess(0)
        }

        "streamserve" -> {
            log("DIAG=" + IrohLink.diagnose())
            thread(isDaemon = true, name = "probe-stream-accept") {
                while (true) {
                    val handle = com.handemu.connect.NativeLink.nativeTakeIncoming()
                    if (handle == 0L) { Thread.sleep(500); continue }
                    val prepared = com.handemu.connect.NativeLink.nativePrepareIncoming(handle)
                    log("PREPARE=$prepared")
                    val c0 = IrohLink.channel(handle, 0)
                    val r0 = BufferedReader(InputStreamReader(IrohChanInputStream(c0), Charsets.UTF_8))
                    log("CTRL=" + r0.readLine())
                    thread(isDaemon = true, name = "probe-stream-watch-$handle") {
                        val seen = HashSet<Int>()
                        while (true) {
                            for (index in 1..15) {
                                if (!seen.add(index)) continue
                                val chan = com.handemu.connect.NativeLink.nativeChan(handle, index)
                                if (chan == 0L) { seen.remove(index); continue }
                                log("STREAM_OPEN index=$index chan=$chan")
                                thread(isDaemon = true, name = "probe-stream-read-$index") {
                                    var total = 0L
                                    val buffer = ByteArray(1 shl 16)
                                    val input = IrohChanInputStream(chan)
                                    while (true) {
                                        val read = input.read(buffer, 0, buffer.size)
                                        if (read <= 0) break
                                        total += read
                                    }
                                    log("STREAM_BYTES index=$index total=$total")
                                }
                            }
                            Thread.sleep(100)
                        }
                    }
                }
            }
            Thread.sleep(240_000)
        }

        // 跨网文件流入站：对端开一条流、首行写 FILE_DATA_CONNECT、后面跟裸字节。
        // 这条路径和 Engine.watchIrohStreams 用的是同一套 take + readHandshakeLine。
        "filerecv" -> {
            log("DIAG=" + IrohLink.diagnose())
            thread(isDaemon = true, name = "probe-file-accept") {
                while (true) {
                    val handle = com.handemu.connect.NativeLink.nativeTakeIncoming()
                    if (handle == 0L) {
                        Thread.sleep(500)
                        continue
                    }
                    val prepared = com.handemu.connect.NativeLink.nativePrepareIncoming(handle)
                    log("PREPARE=$prepared")
                    thread(isDaemon = true, name = "probe-file-watch-$handle") {
                        val c0 = IrohLink.channel(handle, 0)
                        val ctrl = BufferedReader(InputStreamReader(IrohChanInputStream(c0), Charsets.UTF_8)).readLine()
                        log("CTRL=$ctrl")
                        while (IrohLink.isAlive(handle)) {
                            for (index in 1..IrohLink.MAX_CHANNEL) {
                                val chan = IrohLink.takeChannel(handle, index)
                                if (chan == 0L) continue
                                log("TAKE_STREAM index=$index chan=$chan")
                                thread(isDaemon = true, name = "probe-file-$index") {
                                    val socket = IrohSocket(chan, handle)
                                    val first = readHandshakeLine(socket.getInputStream())
                                    log("STREAM_HEAD index=$index head=$first")
                                    // 按 end-start 边界读，别等 EOF：iroh 断链感知很慢，等它容易误判成卡死。
                                    val expect = runCatching {
                                        val head = org.json.JSONObject(first.orEmpty())
                                        head.optLong("end") - head.optLong("start")
                                    }.getOrDefault(-1L)
                                    var total = 0L
                                    val buffer = ByteArray(1 shl 16)
                                    while (expect < 0 || total < expect) {
                                        val read = socket.getInputStream().read(buffer, 0, buffer.size)
                                        if (read <= 0) break
                                        total += read
                                    }
                                    log("STREAM_BYTES index=$index total=$total expect=$expect")
                                    socket.close()
                                }
                            }
                            Thread.sleep(200)
                        }
                    }
                }
            }
            Thread.sleep(300_000)
        }

        "filesend" -> {
            val target = args.getOrNull(2)
            if (target.isNullOrBlank()) {
                log("DIAL_NO_TARGET")
                kotlin.system.exitProcess(4)
            }
            var handle = 0L
            var tries = 0
            while (handle == 0L && tries < 30) {
                tries++
                handle = IrohLink.dial(target)
                if (handle == 0L) Thread.sleep(1_000)
            }
            log("DIALED handle=$handle path=" + IrohLink.pathOf(handle))
            if (handle == 0L) kotlin.system.exitProcess(5)
            val c0 = IrohLink.channel(handle, 0)
            BufferedWriter(OutputStreamWriter(IrohChanOutputStream(c0), Charsets.UTF_8)).apply {
                write("STREAM_TEST\n")
                flush()
            }
            Thread.sleep(800)
            val chan = IrohLink.openChannel(handle, 2)
            log("OPEN2=$chan err=" + IrohLink.lastError())
            if (chan == 0L) kotlin.system.exitProcess(8)
            val output = IrohChanOutputStream(chan)
            output.write(
                ("{\"type\":\"FILE_DATA_CONNECT\",\"id\":\"probe\",\"token\":\"t\",\"start\":0,\"end\":1048576}\n")
                    .toByteArray(),
            )
            output.flush()
            val chunk = ByteArray(1 shl 16)
            var sent = 0L
            while (sent < 1024L * 1024) {
                output.write(chunk)
                sent += chunk.size
            }
            output.flush()
            log("SENT=$sent")
            Thread.sleep(3_000)
            kotlin.system.exitProcess(0)
        }

        "streamdial" -> {
            val target = args.getOrNull(2)
            if (target.isNullOrBlank()) {
                log("DIAL_NO_TARGET")
                kotlin.system.exitProcess(4)
            }
            var handle = 0L
            var tries = 0
            while (handle == 0L && tries < 30) {
                tries++
                handle = IrohLink.dial(target)
                if (handle == 0L) Thread.sleep(1_000)
            }
            log("DIALED handle=$handle path=" + IrohLink.pathOf(handle))
            if (handle == 0L) { log("DIAL_FAILED"); kotlin.system.exitProcess(5) }
            val c0 = IrohLink.channel(handle, 0)
            BufferedWriter(OutputStreamWriter(IrohChanOutputStream(c0), Charsets.UTF_8)).apply {
                write("STREAM_TEST\n")
                flush()
            }
            val started = System.currentTimeMillis()
            val chan = IrohLink.openChannel(handle, 1)
            log("OPEN1=$chan err=" + IrohLink.lastError())
            if (chan == 0L) kotlin.system.exitProcess(8)
            val output = IrohChanOutputStream(chan)
            val chunk = ByteArray(1 shl 16)
            var sent = 0L
            val goal = 2L * 1024 * 1024
            while (sent < goal) {
                output.write(chunk)
                sent += chunk.size
            }
            val cost = System.currentTimeMillis() - started
            val mbps = if (cost > 0) sent * 8.0 / cost / 1000 else 0.0
            log("SENT=$sent cost=${cost}ms rate=%.2fMbps".format(mbps))
            Thread.sleep(1_500)
            IrohLink.close(handle)
            log("STREAM_OK")
            kotlin.system.exitProcess(0)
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