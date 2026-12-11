package core

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * 文件传输（桌面端），协议与安卓 `transfer/FileTransferManager.kt` 完全一致，不另造一套。
 *
 * 控制面走配对后的 JSON 长连接：FILE_OFFER / FILE_ACCEPT / FILE_REJECT /
 * FILE_STREAM_REQ / FILE_RESUME / FILE_DONE / FILE_COMPLETE / FILE_ERROR。
 * 数据面另开裸连接，首行 `FILE_DATA_CONNECT {id,token,start,end}`，对端回 `DATA_OK2`
 * 之后就是纯字节，范围 [start,end) 由接收方随机写进 `.part`。
 *
 * 断点续传不靠额外状态：接收方把 `.part` 文件长度当成 offset 回给对方，
 * 发送方从那儿重算分段。所以传输中断、关软件、重启，只要 `.part` 还在就能接着传。
 */
class FileTransferCenter(
    private val store: Store,
    private val sendControl: (String, JSONObject) -> Boolean,
    private val openStream: (String, JSONObject) -> Socket,
    private val onChange: () -> Unit,
) {
    /** 收下来的文件放这儿：`~/Downloads/DemuConnect`，自测可用 -Ddemu.download.dir 改道。 */
    val downloadDir: File = System.getProperty("demu.download.dir")?.takeIf { it.isNotBlank() }?.let(::File)
        ?: File(System.getProperty("user.home"), "Downloads${File.separator}DemuConnect")

    /** 一份传输完成时回调一次，通知中心靠它推「收到文件」。 */
    @Volatile
    var onFinished: ((LocalTransfer) -> Unit)? = null

    private val finishedNotified = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** 最近一次发送实际用的续传起点，自测和诊断用。 */
    @Volatile
    var lastResumeOffset: Long = 0
        private set

    private val partDir = File(store.home, "transfers").apply { runCatching { mkdirs() } }

    @Volatile
    var transfers: List<LocalTransfer> = emptyList()
        private set

    private val pendingAccept = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Boolean>>()
    private val pendingResume = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Long>>()
    private val incoming = ConcurrentHashMap<String, Incoming>()
    private val sockets = ConcurrentHashMap<String, MutableList<Socket>>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()

    /** 每个传输最后一次有字节的时间；跨网读没有 socket 超时，只能靠这个兜住卡死。 */
    private val lastActivity = ConcurrentHashMap<String, Long>()

    init {
        // 60 秒一个字节都没动，就不是慢，是断了。iroh 的读没有超时，不主动收就会永远挂起。
        thread(isDaemon = true, name = "demu-transfer-watchdog") {
            while (true) {
                val now = System.currentTimeMillis()
                transfers.forEach { item ->
                    if (item.status != LocalTransfer.Status.TRANSFERRING) return@forEach
                    val last = lastActivity[item.id] ?: return@forEach
                    if (now - last > 60_000) {
                        cancelled.add(item.id)
                        sockets[item.id]?.forEach { runCatching { it.close() } }
                        update(item.id) {
                            it.copy(
                                status = LocalTransfer.Status.FAILED,
                                message = "60 秒没有数据，连接可能已经断了",
                                speedBps = 0,
                            )
                        }
                    }
                }
                Thread.sleep(5_000)
            }
        }
    }

    /** 接收侧的一条会话：token、已收字节、还在跑的流。 */
    private class Incoming(
        val id: String,
        val peerId: String,
        val name: String,
        val size: Long,
        val part: File,
    ) {
        @Volatile var token: String = ""
        val received = AtomicLong(0)
        private val lock = Object()
        private var active = 0
        @Volatile var broken = false

        fun begin() = synchronized(lock) { active++ }

        fun end() = synchronized(lock) {
            active--
            if (active <= 0) lock.notifyAll()
        }

        /** FILE_DONE 可能比最后几字节先到，等所有流收完。 */
        fun awaitIdle(millis: Long): Boolean = synchronized(lock) {
            val deadline = System.currentTimeMillis() + millis
            while (active > 0) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return false
                lock.wait(left)
            }
            true
        }
    }

    // ---------------- 发送 ----------------

    /** 拖一个文件进来。先报尺寸，对方接了才真正开传。 */
    fun offer(peerId: String, file: File, forcedId: String? = null) {
        if (!file.isFile) return
        val size = file.length()
        val id = forcedId ?: UUID.randomUUID().toString()
        publish(
            LocalTransfer(
                id = id,
                peerId = peerId,
                peerName = store.peer(peerId)?.name.orEmpty(),
                name = file.name,
                direction = LocalTransfer.Direction.SEND,
                totalBytes = size,
                message = "等待对方接收",
                source = file,
            ),
        )
        val gate = java.util.concurrent.CompletableFuture<Boolean>()
        pendingAccept[id] = gate
        val sent = sendControl(
            peerId,
            JSONObject()
                .put("type", "FILE_OFFER")
                .put("id", id)
                .put("name", file.name)
                .put("size", size)
                .put("mime", mimeOf(file)),
        )
        if (!sent) {
            pendingAccept.remove(id)
            update(id) { it.copy(status = LocalTransfer.Status.FAILED, message = "对方不在线") }
            return
        }
        thread(isDaemon = true, name = "demu-send-$id") {
            val accepted = runCatching { gate.get(60, TimeUnit.SECONDS) }.getOrDefault(false)
            pendingAccept.remove(id)
            if (!accepted) {
                update(id) {
                    if (it.status == LocalTransfer.Status.REJECTED) it
                    else it.copy(status = LocalTransfer.Status.FAILED, message = "对方未接收或超时")
                }
                return@thread
            }
            var attempt = 0
            while (attempt < 3) {
                if (cancelled.contains(id)) return@thread
                val ok = runCatching { transfer(id, peerId, file) }.getOrElse { error ->
                    update(id) { it.copy(status = LocalTransfer.Status.FAILED, message = error.message ?: "发送失败") }
                    false
                }
                if (ok || cancelled.contains(id)) return@thread
                attempt++
                if (attempt >= 3) return@thread
                update(id) {
                    it.copy(message = "连接断了，${attempt}/3 次重试中（会从断点续传）", speedBps = 0)
                }
                Thread.sleep(2_500L * attempt)
            }
        }
    }

    /** 真正搬字节：申请流 → 问对端已有多少 → 从那儿分段并行。 */
    private fun transfer(id: String, peerId: String, file: File): Boolean {
        val size = file.length()
        val token = UUID.randomUUID().toString()
        var streams = if (size >= PARALLEL_MIN_BYTES) PARALLEL_STREAMS else 1

        fun request(count: Int): Long {
            val gate = java.util.concurrent.CompletableFuture<Long>()
            pendingResume[id] = gate
            sendControl(
                peerId,
                JSONObject()
                    .put("type", "FILE_STREAM_REQ")
                    .put("id", id)
                    .put("token", token)
                    .put("v", 2)
                    .put("streams", count),
            )
            val got = runCatching { gate.get(2_000, TimeUnit.MILLISECONDS) }.getOrDefault(0L)
            pendingResume.remove(id)
            return got
        }

        var offset = request(streams).coerceIn(0L, size)
        if (size > 0 && offset >= size) {
            // 对端其实已经收全了，只是回执丢了，直接收尾。
            return finishSend(id, peerId, file, size)
        }
        if (streams > 1 && size - offset < PARALLEL_MIN_BYTES) {
            // 续传后剩得不多，多流反而更慢。
            streams = 1
            offset = request(1).coerceIn(0L, size)
            if (size > 0 && offset >= size) return finishSend(id, peerId, file, size)
        }

        lastResumeOffset = offset
        lastActivity[id] = System.currentTimeMillis()
        val ranges = buildRanges(size - offset, streams).map { (from, to) -> (from + offset) to (to + offset) }
        update(id) {
            it.copy(
                status = LocalTransfer.Status.TRANSFERRING,
                sentBytes = offset,
                speedBps = 0,
                message = if (offset > 0) "从断点续传" else "正在发送",
            )
        }

        val startMs = System.currentTimeMillis()
        val counter = AtomicLong(offset)
        val lastUi = AtomicLong(0)
        FileChannel.open(file.toPath(), java.nio.file.StandardOpenOption.READ).use { channel ->
            // 第一段在当前线程，其余开线程；任一条断掉整份就算失败，交给外层重试续传。
            val opened = ArrayList<Pair<Socket, Pair<Long, Long>>>()
            val workers = ArrayList<Thread>()
            var broken = false
            try {
                for ((index, range) in ranges.withIndex()) {
                    val socket = openData(peerId, id, token, range.first, range.second) ?: run {
                        broken = true
                        return@use false
                    }
                    opened.add(socket to range)
                    track(id, socket)
                    if (index == 0) continue
                    val worker = Thread {
                        try {
                            pump(channel, range.first, range.second, socket.getOutputStream(), counter, startMs, lastUi, id)
                        } catch (error: Exception) {
                            broken = true
                        } finally {
                            runCatching { socket.getOutputStream().flush() }
                            runCatching { socket.close() }
                        }
                    }
                    worker.isDaemon = true
                    worker.start()
                    workers.add(worker)
                }
                runCatching {
                    pump(channel, ranges[0].first, ranges[0].second, opened[0].first.getOutputStream(), counter, startMs, lastUi, id)
                    opened[0].first.getOutputStream().flush()
                }.onFailure { broken = true }
            } finally {
                workers.forEach { runCatching { it.join(120_000) } }
                opened.forEach { (socket, _) -> runCatching { socket.close() } }
                untrack(id)
            }
            if (broken || cancelled.contains(id)) return false
        }

        val done = counter.get()
        if (size > 0 && done != size) return false
        return finishSend(id, peerId, file, size)
    }

    /** 收尾：整份回读算 SHA-256，连 FILE_DONE 一起发，对端校验通过才回 FILE_COMPLETE。 */
    private fun finishSend(id: String, peerId: String, file: File, size: Long): Boolean {
        update(id) { it.copy(sentBytes = it.totalBytes, message = "正在校验") }
        val digest = MessageDigest.getInstance("SHA-256")
        FileChannel.open(file.toPath(), java.nio.file.StandardOpenOption.READ).use { channel ->
            val direct = ByteBuffer.allocateDirect(IO_BUFFER)
            val array = ByteArray(IO_BUFFER)
            var position = 0L
            while (position < size) {
                val want = minOf(array.size.toLong(), size - position).toInt()
                direct.clear()
                direct.limit(want)
                val read = channel.read(direct, position)
                if (read <= 0) break
                direct.flip()
                direct.get(array, 0, read)
                digest.update(array, 0, read)
                position += read
            }
        }
        val ok = sendControl(
            peerId,
            JSONObject()
                .put("type", "FILE_DONE")
                .put("id", id)
                .put("size", size)
                .put("sha256", digest.digest().joinToString("") { "%02x".format(it) }),
        )
        if (!ok) {
            update(id) { it.copy(status = LocalTransfer.Status.FAILED, message = "连接已断开") }
            return false
        }
        // 字节已经全过去了，剩下只等对方落盘回执；等不到也不能算失败，标成待确认更诚实。
        val confirmed = pendingComplete.get(id)?.get(60, TimeUnit.SECONDS) ?: false
        update(id) {
            if (confirmed) it.copy(status = LocalTransfer.Status.DONE, sentBytes = it.totalBytes, message = "已送达", speedBps = 0)
            else it.copy(sentBytes = it.totalBytes, message = "已发完，等待对方确认落盘", speedBps = 0)
        }
        return true
    }

    private val pendingComplete = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Boolean>>()

    /** 把 [from, to) 这段灌进连接。 */
    private fun pump(
        channel: FileChannel,
        from: Long,
        to: Long,
        out: java.io.OutputStream,
        counter: AtomicLong,
        startMs: Long,
        lastUi: AtomicLong,
        id: String,
    ) {
        val direct = ByteBuffer.allocateDirect(IO_BUFFER)
        val array = ByteArray(IO_BUFFER)
        var position = from
        while (position < to) {
            val want = minOf(array.size.toLong(), to - position).toInt()
            direct.clear()
            direct.limit(want)
            val read = channel.read(direct, position)
            if (read <= 0) break
            direct.flip()
            direct.get(array, 0, read)
            out.write(array, 0, read)
            position += read
            val total = counter.addAndGet(read.toLong())
            publishSpeed(id, total, startMs, lastUi)
            if (cancelled.contains(id)) error("已取消")
        }
        if (position < to) error("文件读取中断（$position/$to）")
    }

    private fun openData(peerId: String, id: String, token: String, from: Long, to: Long): Socket? = try {
        val socket = openStream(
            peerId,
            JSONObject()
                .put("type", "FILE_DATA_CONNECT")
                .put("id", id)
                .put("token", token)
                .put("start", from)
                .put("end", to)
                // 跨网时靠这个字段选通道：手机端 FILE=2，桌面 IrohChannel 也是 2。
                .put("kind", "file"),
        )
        runCatching { socket.soTimeout = 60_000 }
        val ack = readHandshakeLine(socket.getInputStream())
        if (ack != "DATA_OK2" && ack != "DATA_OK") {
            runCatching { socket.close() }
            null
        } else {
            socket
        }
    } catch (error: Exception) {
        null
    }

    // ---------------- 接收 ----------------

    /** 默认自动接收；返回 false 表示这个 offer 不认识。 */
    fun autoAccept(peerId: String, offer: JSONObject): Boolean {
        val id = offer.optString("id")
        if (id.isBlank()) return false
        val name = offer.optString("name").ifBlank { "未命名文件" }
        val size = offer.optLong("size")
        val part = File(partDir, "$id.part")
        // 同一个 id 重发（断电重连）时 .part 还在，长度就是断点。
        val already = part.takeIf { it.exists() }?.length() ?: 0L
        if (size > 0 && already > size) runCatching { part.delete() }
        val session = Incoming(id, peerId, name, size, part)
        incoming[id] = session
        publish(
            LocalTransfer(
                id = id,
                peerId = peerId,
                peerName = store.peer(peerId)?.name.orEmpty(),
                name = name,
                direction = LocalTransfer.Direction.RECEIVE,
                totalBytes = size,
                sentBytes = if (already in 1 until size) already else 0,
                status = LocalTransfer.Status.TRANSFERRING,
                message = if (already in 1 until size) "从断点续传" else "正在接收",
            ),
        )
        val ok = sendControl(peerId, JSONObject().put("type", "FILE_ACCEPT").put("id", id))
        if (!ok) {
            incoming.remove(id)
            update(id) { it.copy(status = LocalTransfer.Status.FAILED, message = "连接已断开") }
        }
        return true
    }

    fun reject(peerId: String, id: String, reason: String = "对方拒绝接收") {
        incoming.remove(id)?.let { runCatching { it.part.delete() } }
        sendControl(peerId, JSONObject().put("type", "FILE_REJECT").put("id", id).put("reason", reason))
        update(id) { it.copy(status = LocalTransfer.Status.REJECTED, message = reason) }
    }

    /**
     * 认领一条数据连接（FILE_DATA_CONNECT）。返回 false 表示不是文件流，让别的模块接。
     * 首行已经由调用方按字节读完并解析，这里之后就是纯二进制。
     */
    fun claimDataStream(socket: Socket, handshake: JSONObject): Boolean {
        val id = handshake.optString("id")
        val token = handshake.optString("token")
        val session = incoming[id] ?: return false
        if (token.isBlank() || session.token != token) return false
        val from = handshake.optLong("start")
        val to = handshake.optLong("end")
        if (from < 0 || to < from || (session.size > 0 && to > session.size)) {
            runCatching { socket.close() }
            return true
        }
        thread(isDaemon = true, name = "demu-recv-$id-$from") {
            session.begin()
            var complete = false
            try {
                socket.getOutputStream().write("DATA_OK2\n".toByteArray())
                socket.getOutputStream().flush()
                RandomAccessFile(session.part, "rw").use { file ->
                    file.seek(from)
                    val input = socket.getInputStream()
                    val buffer = ByteArray(IO_BUFFER)
                    var position = from
                    val startMs = System.currentTimeMillis()
                    val lastUi = AtomicLong(0)
                    while (position < to) {
                        val want = minOf(buffer.size.toLong(), to - position).toInt()
                        val read = input.read(buffer, 0, want)
                        if (read <= 0) break
                        file.write(buffer, 0, read)
                        position += read
                        val total = session.received.addAndGet(read.toLong())
                        publishSpeed(id, total, startMs, lastUi)
                        if (cancelled.contains(id)) error("已取消")
                    }
                    complete = position == to
                }
            } catch (error: Exception) {
                complete = false
            } finally {
                runCatching { socket.close() }
                session.end()
                if (!complete) session.broken = true
                if (complete && session.size > 0) {
                    update(id) { it.copy(sentBytes = session.received.get().coerceAtMost(it.totalBytes), message = "正在接收") }
                }
            }
        }
        return true
    }

    private fun finishIncoming(peerId: String, message: JSONObject) {
        val id = message.optString("id")
        val session = incoming[id] ?: return
        thread(isDaemon = true, name = "demu-finish-$id") {
            val idle = session.awaitIdle(60_000)
            if (!idle || session.broken) {
                update(id) {
                    it.copy(
                        status = LocalTransfer.Status.FAILED,
                        message = "连接中断，已收 ${session.part.length()} / ${it.totalBytes} 字节，重发会从断点续传",
                    )
                }
                // 注意：这里故意不删 .part，断了还能续。
                return@thread
            }
            val expected = message.optLong("size", session.size)
            val actual = session.part.length()
            if (expected > 0 && actual != expected) {
                update(id) { it.copy(status = LocalTransfer.Status.FAILED, message = "字节不完整（$actual/$expected）") }
                return@thread
            }
            val expectedHash = message.optString("sha256")
            if (expectedHash.isNotBlank()) {
                val digest = sha256(session.part)
                if (digest != expectedHash) {
                    update(id) { it.copy(status = LocalTransfer.Status.FAILED, message = "SHA-256 校验失败，文件已丢弃") }
                    runCatching { session.part.delete() }
                    return@thread
                }
            }
            val target = uniqueFile(downloadDir, sanitize(session.name))
            runCatching {
                downloadDir.mkdirs()
                if (target.exists()) target.delete()
                if (!session.part.renameTo(target)) {
                    session.part.copyTo(target, overwrite = true)
                    session.part.delete()
                }
            }.onFailure { error ->
                update(id) { it.copy(status = LocalTransfer.Status.FAILED, message = error.message ?: "保存失败") }
                return@thread
            }
            incoming.remove(id)
            update(id) {
                it.copy(
                    status = LocalTransfer.Status.DONE,
                    sentBytes = actual,
                    savedPath = target.absolutePath,
                    message = "已保存",
                    speedBps = 0,
                )
            }
            sendControl(peerId, JSONObject().put("type", "FILE_COMPLETE").put("id", id))
        }
    }

    // ---------------- 控制面消息 ----------------

    fun onMessage(peerId: String, message: JSONObject): Boolean {
        when (message.optString("type")) {
            "FILE_OFFER" -> {
                if (!autoAccept(peerId, message)) return true
                return true
            }
            "FILE_ACCEPT" -> {
                pendingAccept.remove(message.optString("id"))?.complete(true)
                pendingComplete.computeIfAbsent(message.optString("id")) { java.util.concurrent.CompletableFuture() }
                return true
            }
            "FILE_REJECT" -> {
                val id = message.optString("id")
                pendingAccept.remove(id)?.complete(false)
                update(id) {
                    it.copy(
                        status = LocalTransfer.Status.REJECTED,
                        message = message.optString("reason", "对方拒绝接收"),
                    )
                }
                return true
            }
            "FILE_STREAM_REQ" -> {
                val id = message.optString("id")
                val token = message.optString("token")
                val session = incoming[id]
                if (session != null && token.isNotBlank()) {
                    session.token = token
                    // 把 .part 长度当断点回过去，发送端从这儿开始切段。
                    val already = session.part.takeIf { it.exists() }?.length() ?: 0L
                    val offset = if (already in 1 until session.size) already else 0L
                    session.received.set(offset)
                    sendControl(
                        peerId,
                        JSONObject().put("type", "FILE_RESUME").put("id", id).put("received", offset),
                    )
                }
                return true
            }
            "FILE_RESUME" -> {
                pendingResume.remove(message.optString("id"))
                    ?.complete(message.optLong("received", 0L))
                return true
            }
            "FILE_DONE" -> {
                finishIncoming(peerId, message)
                return true
            }
            "FILE_COMPLETE" -> {
                pendingComplete.remove(message.optString("id"))?.complete(true)
                update(message.optString("id")) {
                    it.copy(status = LocalTransfer.Status.DONE, sentBytes = it.totalBytes, message = "已送达", speedBps = 0)
                }
                return true
            }
            "FILE_ERROR" -> {
                val id = message.optString("id")
                pendingAccept.remove(id)?.complete(false)
                pendingResume.remove(id)?.complete(0L)
                incoming.remove(id)?.let { session -> runCatching { session.part.delete() } }
                update(id) { it.copy(status = LocalTransfer.Status.FAILED, message = message.optString("message", "传输失败")) }
                return true
            }
            else -> return false
        }
    }

    // ---------------- 操作 ----------------

    fun cancel(id: String) {
        cancelled.add(id)
        sockets.remove(id)?.forEach { runCatching { it.close() } }
        pendingAccept.remove(id)?.complete(false)
        pendingResume.remove(id)?.complete(0L)
        incoming[id]?.let { session ->
            update(id) {
                it.copy(
                    status = LocalTransfer.Status.CANCELED,
                    message = "已取消，已收 ${session.part.length()} 字节（重发可续传）",
                )
            }
        } ?: update(id) { it.copy(status = LocalTransfer.Status.CANCELED, message = "已取消") }
        cancelled.remove(id)
    }

    /** 失败/取消后重来一次，发送侧会重新问断点。 */
    fun retry(id: String) {
        val item = transfers.firstOrNull { it.id == id } ?: return
        val source = item.source ?: return
        cancelled.remove(id)
        remove(id)
        offer(item.peerId, source)
    }

    fun openFolder(savedPath: String?) {
        val target = savedPath?.let { File(it).parentFile } ?: downloadDir
        runCatching {
            when {
                System.getProperty("os.name").lowercase().contains("win") ->
                    ProcessBuilder("explorer.exe", target.absolutePath).start()
                else -> ProcessBuilder("xdg-open", target.absolutePath).start()
            }
        }
    }

    fun clearFinished() {
        transfers = transfers.filterNot {
            it.status == LocalTransfer.Status.DONE || it.status == LocalTransfer.Status.CANCELED
        }
        onChange()
    }

    // ---------------- 内部 ----------------

    private fun publish(item: LocalTransfer) {
        transfers = transfers.filterNot { it.id == item.id } + item
        onChange()
    }

    private fun update(id: String, block: (LocalTransfer) -> LocalTransfer) {
        if (id.isBlank()) return
        val exists = transfers.any { it.id == id }
        if (!exists) return
        transfers = transfers.map { if (it.id == id) block(it) else it }
        transfers.firstOrNull { it.id == id && it.status == LocalTransfer.Status.DONE }?.let { done ->
            if (finishedNotified.add(id)) onFinished?.invoke(done)
        }
        onChange()
    }

    private fun remove(id: String) {
        transfers = transfers.filterNot { it.id == id }
        onChange()
    }

    private fun track(id: String, socket: Socket) {
        sockets.computeIfAbsent(id) { java.util.Collections.synchronizedList(ArrayList()) }.add(socket)
    }

    private fun untrack(id: String) {
        sockets.remove(id)?.forEach { runCatching { it.close() } }
    }

    private fun publishSpeed(id: String, total: Long, startMs: Long, lastUi: AtomicLong) {
        val now = System.currentTimeMillis()
        val previous = lastUi.get()
        if (now - previous < 200) return
        if (!lastUi.compareAndSet(previous, now)) return
        val elapsed = (now - startMs).coerceAtLeast(1)
        val speed = total * 1000 / elapsed
        lastActivity[id] = now
        update(id) { it.copy(sentBytes = total, speedBps = speed) }
    }

    private fun buildRanges(size: Long, count: Int): List<Pair<Long, Long>> {
        if (count <= 1 || size <= 0) return listOf(0L to size)
        val base = size / count
        val remainder = size % count
        val ranges = ArrayList<Pair<Long, Long>>(count)
        var cursor = 0L
        for (index in 0 until count) {
            val length = base + if (index < remainder) 1L else 0L
            ranges.add(cursor to cursor + length)
            cursor += length
        }
        return ranges
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(IO_BUFFER)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var target = File(dir, name)
        if (!target.exists()) return target
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val suffix = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (target.exists() && index < 1000) {
            target = File(dir, "$stem ($index)$suffix")
            index++
        }
        return target
    }

    private fun sanitize(name: String): String {
        val cleaned = name.replace(Regex("""[\\/:*?"<>|]"""), "_").trim()
        return cleaned.ifBlank { "未命名文件" }.take(180)
    }

    private fun mimeOf(file: File): String = runCatching {
        java.net.URLConnection.guessContentTypeFromName(file.name)
    }.getOrNull() ?: "application/octet-stream"

    companion object {
        const val IO_BUFFER = 1 shl 20
        const val PARALLEL_STREAMS = 4
        const val PARALLEL_MIN_BYTES = 8L * 1024 * 1024
    }
}

/** 传输列表里的一行。 */
data class LocalTransfer(
    val id: String,
    val peerId: String,
    val peerName: String,
    val name: String,
    val direction: Direction,
    val totalBytes: Long,
    val sentBytes: Long = 0,
    val status: Status = Status.WAITING,
    val message: String = "",
    val speedBps: Long = 0,
    val savedPath: String? = null,
    val startedAt: Long = System.currentTimeMillis(),
    val source: File? = null,
) {
    enum class Direction { SEND, RECEIVE }
    enum class Status { WAITING, TRANSFERRING, DONE, FAILED, REJECTED, CANCELED }

    val progress: Float
        get() = if (totalBytes <= 0) 0f else (sentBytes.toFloat() / totalBytes).coerceIn(0f, 1f)

    val ratio: String
        get() = if (totalBytes <= 0) "" else "${percent()}%"

    fun percent(): Int = (progress * 100).toInt()
}

/** 首行必须逐字节读：BufferedReader 会预读，把紧跟其后的二进制一起吞掉。 */
internal fun readHandshakeLine(input: InputStream, limit: Int = 64 * 1024): String? {
    val buffer = java.io.ByteArrayOutputStream(128)
    var count = 0
    while (count < limit) {
        val byte = input.read()
        if (byte < 0) return if (buffer.size() == 0) null else buffer.toString("UTF-8")
        if (byte == '\n'.code) return buffer.toString("UTF-8")
        if (byte == '\r'.code) continue
        buffer.write(byte)
        count++
    }
    return null
}