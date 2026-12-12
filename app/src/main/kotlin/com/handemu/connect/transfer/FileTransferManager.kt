package com.handemu.connect.transfer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.handemu.connect.DLog
import com.handemu.connect.pairing.PairingManager
import com.handemu.connect.pairing.PeerPermission
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class TransferDirection { Send, Receive }
enum class TransferStatus { Waiting, Transferring, Paused, Done, Failed, Rejected }

data class FileTransferState(
    val id: String,
    val peerId: String,
    val name: String,
    val direction: TransferDirection,
    val totalBytes: Long,
    val sentBytes: Long = 0,
    /** 最近一次测得的瞬时速度（字节/秒），0 表示还没开始或已结束。 */
    val speedBps: Long = 0,
    val status: TransferStatus = TransferStatus.Waiting,
    val message: String = "",
    val savedPath: String = "",
    /** 开始时间：消息页的时间线要按它排序，和短信/通知混在一起。 */
    val startedAt: Long = System.currentTimeMillis(),
) {
    val progress: Float
        get() = if (totalBytes <= 0) 0f else (sentBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
}

data class IncomingFileOffer(
    val id: String,
    val peerId: String,
    val name: String,
    val mime: String,
    val size: Long,
    /** 对方发的是文件夹时带过来的相对路径，形如 `照片/2026/a.jpg`；单文件为空。 */
    val relPath: String = "",
)

/**
 * 文件传输。
 *
 * 控制面仍然走配对后的 JSON 长连接（FILE_OFFER / FILE_ACCEPT / FILE_DONE 等），
 * 文件字节走另外几条裸 TCP：大文件拆成 4 段并行灌，接收端按偏移随机写，
 * 一条连接只负责一段，没有逐片 ACK，也没有 Base64。
 * 对端如果只回 DATA_OK（0.1.13 及更早），自动退回单连接顺序传；
 * 再不行才回退到最早的 JSON 分片。
 */
class FileTransferManager(
    private val context: Context,
    private val pairing: PairingManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _transfers = MutableStateFlow<List<FileTransferState>>(emptyList())
    val transfers = _transfers.asStateFlow()
    private val _incoming = MutableStateFlow<IncomingFileOffer?>(null)
    val incoming = _incoming.asStateFlow()

    private val pendingAccept = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val pendingAcks = ConcurrentHashMap<String, CompletableDeferred<Int>>()
    /** 续传协商：对端回了已有字节数就 complete，超时按 0 处理（老版本不支持续传）。 */
    private val pendingResume = ConcurrentHashMap<String, CompletableDeferred<Long>>()
    private val incomingFiles = ConcurrentHashMap<String, IncomingFile>()
    private val streamSessions = ConcurrentHashMap<String, StreamSession>()

    init {
        pairing.addLinkMessageHandler { peerId, message -> onLinkMessage(peerId, message) }
        // 文件二进制直传：对端会另开一条裸 TCP 连接过来，这里负责把它接到对应文件。
        pairing.setDataConnectionHandler { socket, handshake ->
            scope.launch { handleDataConnection(socket, handshake) }
        }
    }

    fun sendFile(peerId: String, uri: Uri, transferId: String? = null) {
        scope.launch {
            val meta = queryMeta(uri)
            val id = transferId ?: UUID.randomUUID().toString()
            val state = FileTransferState(
                id = id,
                peerId = peerId,
                name = meta.first,
                direction = TransferDirection.Send,
                totalBytes = meta.second,
                status = TransferStatus.Waiting,
                message = "等待对方接收",
            )
            _transfers.update { it + state }
            val accepted = CompletableDeferred<Boolean>()
            pendingAccept[id] = accepted
            val offer = JSONObject()
                .put("type", "FILE_OFFER")
                .put("id", id)
                .put("name", meta.first)
                .put("size", meta.second)
                .put("mime", meta.third)
            if (!pairing.sendToPeer(peerId, offer)) {
                pendingAccept.remove(id)
                updateState(id) { it.copy(status = TransferStatus.Failed, message = "对方不在线") }
                return@launch
            }
            val ok = runCatching { withTimeout(60_000) { accepted.await() } }.getOrDefault(false)
            if (!ok) {
                pendingAccept.remove(id)
                updateState(id) {
                    it.copy(
                        status = TransferStatus.Failed,
                        message = if (it.status == TransferStatus.Rejected) it.message else "对方未接收或超时",
                    )
                }
                return@launch
            }
            // 断了就重来，但每次都从 .part 的断点接着传，最多三轮。
            var attempt = 0
            while (attempt < 3) {
                sendContent(id, peerId, uri, meta.second)
                val current = _transfers.value.firstOrNull { it.id == id }
                if (current == null || current.status != TransferStatus.Failed) return@launch
                attempt++
                if (attempt >= 3) return@launch
                updateState(id) {
                    it.copy(
                        status = TransferStatus.Waiting,
                        speedBps = 0,
                        message = "连接断了，${attempt}/3 次重试中（会从断点续传）",
                    )
                }
                delay(2500L * attempt)
            }
        }
    }

    fun accept(offer: IncomingFileOffer) {
        scope.launch {
            val id = offer.id
            val part = File(context.cacheDir, "transfers").apply { mkdirs() }
            val target = File(part, "$id.part")
            incomingFiles[id] = IncomingFile(offer, target)
            _transfers.update { it + FileTransferState(
                id = id,
                peerId = offer.peerId,
                name = offer.name,
                direction = TransferDirection.Receive,
                totalBytes = offer.size,
                status = TransferStatus.Transferring,
                message = "正在接收",
            ) }
            _incoming.value = null
            if (!pairing.sendToPeer(offer.peerId, JSONObject().put("type", "FILE_ACCEPT").put("id", id))) {
                failIncoming(id, "连接已断开")
            }
        }
    }

    fun reject(offer: IncomingFileOffer) {
        _incoming.value = null
        pairing.sendToPeer(offer.peerId, JSONObject().put("type", "FILE_REJECT").put("id", offer.id))
    }

    fun openSaved(path: String) {
        runCatching {
            val file = File(path)
            if (!file.exists()) error("文件不存在")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            val mime = MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(file.extension.lowercase())
                ?: "application/octet-stream"
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.onFailure { DLog.i(context, "open received file failed: ${it.message}") }
    }

    fun clearFinished() {
        _transfers.update { list -> list.filter { it.status == TransferStatus.Transferring || it.status == TransferStatus.Waiting } }
    }

    fun onLinkMessage(peerId: String, message: JSONObject) {
        when (message.optString("type")) {
            "FILE_OFFER" -> {
                val id = message.optString("id")
                if (id.isBlank()) return
                val offer = IncomingFileOffer(
                    id = id,
                    peerId = peerId,
                    name = message.optString("name", "文件"),
                    mime = message.optString("mime", "application/octet-stream"),
                    size = message.optLong("size"),
                    relPath = message.optString("path").orEmpty(),
                )
                // 没授权就别弹「是否接收」了，直接回绝并把原因带回去：
                // 发送端显示的是「对方未允许接收文件」，而不是一个没有解释的失败。
                if (!pairing.isAllowed(peerId, PeerPermission.Files)) {
                    DLog.i(context, "file offer denied peer=$peerId id=$id")
                    pairing.sendToPeer(
                        peerId,
                        JSONObject().put("type", "FILE_REJECT").put("id", id)
                            .put("reason", "对方未允许接收文件"),
                    )
                    return
                }
                // 同账户设备已经给过文件传输权限，就直接收：不再弹「对方想发文件，是否接收」。
                // 想拦的时候在设备权限里关掉「文件」，这条路会被上面的分支直接回绝。
                accept(offer)
            }
            "FILE_ACCEPT" -> pendingAccept.remove(message.optString("id"))?.complete(true)
            "FILE_REJECT" -> {
                val id = message.optString("id")
                pendingAccept.remove(id)?.complete(false)
                updateState(id) {
                    it.copy(status = TransferStatus.Rejected, message = message.optString("reason", "对方拒绝接收"))
                }
            }
            "FILE_STREAM_REQ" -> {
                val id = message.optString("id")
                val token = message.optString("token")
                if (id.isNotBlank() && token.isNotBlank()) {
                    val streams = message.optInt("streams", 1).coerceIn(1, MAX_STREAMS)
                    val incoming = incomingFiles[id]
                    val expected = incoming?.offer?.size ?: 0L
                    // 同一个 id 重发时 .part 还在，就从已有长度接着收，前面的字节不用再传一遍。
                    val already = incoming?.part?.takeIf { it.exists() }?.length() ?: 0L
                    val offset = if (already in 1 until expected) already else 0L
                    streamSessions[id] = StreamSession(token, streams, expected, offset)
                    pairing.sendToPeer(
                        peerId,
                        JSONObject().put("type", "FILE_RESUME").put("id", id).put("received", offset),
                    )
                }
            }
            "FILE_CHUNK" -> receiveChunk(message)
            "FILE_ACK" -> pendingAcks.remove(message.optString("id"))?.complete(message.optInt("seq"))
            "FILE_RESUME" -> pendingResume.remove(message.optString("id"))
                ?.complete(message.optLong("received", 0L))
            "FILE_PAUSED" -> {
                // 对端按了暂停：数据流会自己断，这不是失败，.part 留着等它继续。
                val id = message.optString("id")
                streamSessions[id]?.markBroken()
                updateState(id) {
                    if (it.status == TransferStatus.Done) it
                    else it.copy(status = TransferStatus.Paused, speedBps = 0, message = "对方已暂停，等它继续")
                }
            }
            "FILE_DONE" -> finishIncoming(message)
            "FILE_COMPLETE" -> updateState(message.optString("id")) {
                it.copy(status = TransferStatus.Done, sentBytes = it.totalBytes, message = "已送达")
            }
            "FILE_ERROR" -> {
                val id = message.optString("id")
                updateState(id) { it.copy(status = TransferStatus.Failed, message = message.optString("message", "传输失败")) }
                failIncoming(id, message.optString("message", "传输失败"))
            }
        }
    }

    private suspend fun sendContent(id: String, peerId: String, uri: Uri, size: Long) {
        updateState(id) { it.copy(status = TransferStatus.Transferring, message = "正在发送") }
        val outcome = runCatching { sendViaDataChannel(id, peerId, uri, size) }
            .onFailure { DLog.i(context, "data channel failed id=$id: ${it.message}") }
        when {
            outcome.getOrNull() == true -> {
                updateState(id) { it.copy(sentBytes = size, message = "等待对方确认落盘") }
            }
            // false 只表示“一条字节都没发出去”，这时回退旧分片是安全的。
            outcome.isSuccess -> sendLegacyChunks(id, peerId, uri, size)
            else -> {
                val reason = outcome.exceptionOrNull()?.message ?: "发送失败"
                updateState(id) { it.copy(status = TransferStatus.Failed, message = reason) }
                pairing.sendToPeer(
                    peerId,
                    JSONObject().put("type", "FILE_ERROR").put("id", id).put("message", reason),
                )
            }
        }
    }

    /**
     * 裸 TCP 直传：多连接并行 + 分块偏移写盘。
     * 第一条连接兼作协议探测，对端回 DATA_OK2 才并发，否则单流顺序发完。
     */
    private suspend fun sendViaDataChannel(id: String, peerId: String, uri: Uri, size: Long): Boolean =
        withContext(Dispatchers.IO) {
            if (!pairing.hasLink(peerId)) return@withContext false
            // 中继链路没有直连端口，只能单流，否则每条并行流都要额外占一条隧道。
            val direct = pairing.dataEndpoint(peerId) != null
            val descriptor = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                ?: return@withContext false
            try {
                val source = FileInputStream(descriptor.fileDescriptor)
                val channel = source.channel
                // 只有真正可随机读的 fd 才敢并行拆段，管道类 uri 一律顺序传。
                val seekable = size > 0 && runCatching { channel.size() >= size }.getOrDefault(false)
                var streams = if (direct && seekable && size >= PARALLEL_MIN_BYTES) PARALLEL_STREAMS else 1
                val token = UUID.randomUUID().toString()
                val request = JSONObject()
                    .put("type", "FILE_STREAM_REQ")
                    .put("id", id)
                    .put("token", token)
                    .put("v", 2)
                    .put("streams", streams)
                if (!pairing.sendToPeer(peerId, request)) return@withContext false
                // 对端登记 token 的同时会回一条 FILE_RESUME，告诉咱们它已经有多少字节，从那儿接着传。
                val gate = CompletableDeferred<Long>()
                pendingResume[id] = gate
                val already = runCatching { withTimeout(1500) { gate.await() } }.getOrDefault(0L)
                pendingResume.remove(id)
                val offset = already.coerceIn(0L, size)
                if (size > 0 && offset >= size) {
                    // 对端其实已经收全了，只是没来得及回执，直接走收尾。
                    finishSend(id, peerId, channel, size, seekable)
                    return@withContext true
                }
                if (offset > 0) {
                    DLog.i(context, "resume id=$id from=$offset/${size}")
                    updateState(id) { it.copy(sentBytes = offset, message = "从断点续传") }
                }

                val remaining = size - offset
                if (streams > 1 && remaining < PARALLEL_MIN_BYTES) {
                    // 续传后剩下的不多，多流反而更慢；重发一次请求把并发数降下来（会话仍按 .part 长度结算）。
                    streams = 1
                    val gateAgain = CompletableDeferred<Long>()
                    pendingResume[id] = gateAgain
                    runCatching {
                        pairing.sendToPeer(
                            peerId,
                            JSONObject().put("type", "FILE_STREAM_REQ").put("id", id)
                                .put("token", token).put("v", 2).put("streams", streams),
                        )
                    }
                    runCatching { withTimeout(800) { gateAgain.await() } }
                    pendingResume.remove(id)
                }
                val ranges = buildRanges(remaining, streams).map { (from, to) -> (from + offset) to (to + offset) }
                val probe = openData(peerId, id, token, ranges[0].first, ranges[0].second)
                    ?: return@withContext false
                val socket = probe.first
                val ack = probe.second
                if (ack != "DATA_OK" && ack != "DATA_OK2") {
                    runCatching { socket.close() }
                    return@withContext false
                }

                val counter = AtomicLong(0)
                val lastUi = AtomicLong(0)
                val startMs = SystemClock.elapsedRealtime()

                if (ack == "DATA_OK") {
                    // 老版本接收端：这条连接独吞整份文件，顺序发完即可。
                    pump(channel, source, seekable, socket.getOutputStream(), 0, size, counter, lastUi, startMs, id)
                    runCatching { socket.shutdownOutput() }
                    runCatching { socket.close() }
                    finishSend(id, peerId, channel, size, seekable)
                    return@withContext true
                }

                val broken = AtomicBoolean(false)
                val workers = ArrayList<Thread>(streams)
                for (index in 1 until streams) {
                    val from = ranges[index].first
                    val to = ranges[index].second
                    val worker = Thread {
                        try {
                            val extra = openData(peerId, id, token, from, to) ?: error("数据连接建立失败")
                            try {
                                if (extra.second != "DATA_OK2") error("对端拒绝并发流")
                                pump(channel, source, true, extra.first.getOutputStream(), from, to, counter, lastUi, startMs, id)
                                runCatching { extra.first.shutdownOutput() }
                            } finally {
                                runCatching { extra.first.close() }
                            }
                        } catch (error: Exception) {
                            broken.set(true)
                            DLog.i(context, "stream $index failed id=$id: ${error.message}")
                        }
                    }
                    worker.isDaemon = true
                    workers.add(worker)
                    worker.start()
                }

                try {
                    pump(
                        channel, source, seekable, socket.getOutputStream(),
                        ranges[0].first, ranges[0].second, counter, lastUi, startMs, id,
                    )
                    runCatching { socket.shutdownOutput() }
                } finally {
                    runCatching { socket.close() }
                }
                workers.forEach { worker ->
                    runCatching { worker.join(120_000) }
                    if (worker.isAlive) {
                        broken.set(true)
                        worker.interrupt()
                    }
                }
                if (broken.get()) error("数据通道中断")
                finishSend(id, peerId, channel, size, true)
                true
            } finally {
                runCatching { descriptor.close() }
            }
        }

    /** 建立一条数据连接并完成握手，返回 (socket, 对方应答)。 */
    private fun openData(
        peerId: String,
        id: String,
        token: String,
        from: Long,
        to: Long,
    ): Pair<Socket, String>? {
        val hello = JSONObject()
            .put("type", "FILE_DATA_CONNECT")
            .put("id", id)
            .put("token", token)
            .put("start", from)
            .put("end", to)
        return try {
            val socket = pairing.openDataStream(peerId, hello)
            socket.tcpNoDelay = true
            socket.sendBufferSize = SOCKET_BUFFER
            socket.receiveBufferSize = SOCKET_BUFFER
            socket.soTimeout = 15_000
            socket.getOutputStream().flush()
            val line = BufferedReader(InputStreamReader(socket.getInputStream())).readLine()
            if (line == null) {
                runCatching { socket.close() }
                null
            } else {
                socket to line.trim()
            }
        } catch (error: Exception) {
            DLog.i(context, "data connect failed id=$id: ${error.message}")
            null
        }
    }

    /** 把 [from, to) 这段字节灌进连接；seekable 为 false 时顺序读完整份文件。 */
    private fun pump(
        channel: FileChannel,
        source: FileInputStream,
        seekable: Boolean,
        out: OutputStream,
        from: Long,
        to: Long,
        counter: AtomicLong,
        lastUi: AtomicLong,
        startMs: Long,
        id: String,
    ) {
        if (!seekable) {
            val input: InputStream = source
            val buffer = ByteArray(IO_BUFFER)
            var last = 0L
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                out.write(buffer, 0, read)
                val total = counter.addAndGet(read.toLong())
                val now = SystemClock.elapsedRealtime()
                if (now - last >= 200) {
                    last = now
                    publishSpeed(id, total, startMs, "正在发送", lastUi, force = false)
                }
            }
            out.flush()
            return
        }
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
            publishSpeed(id, total, startMs, "正在发送", lastUi, force = false)
        }
        out.flush()
        if (position < to) error("文件读取中断（$position/$to）")
    }
    private fun finishSend(id: String, peerId: String, channel: FileChannel, size: Long, seekable: Boolean) {
        // 管道类 uri 无法回读，跳过哈希（接收端会按大小校验）。
        if (!seekable) {
            updateState(id) { it.copy(sentBytes = it.totalBytes) }
            val done = JSONObject().put("type", "FILE_DONE").put("id", id).put("size", size)
            if (!pairing.sendToPeer(peerId, done)) error("连接已断开")
            return
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val direct = ByteBuffer.allocateDirect(IO_BUFFER)
        val array = ByteArray(IO_BUFFER)
        var position = 0L
        while (size <= 0 || position < size) {
            val want = if (size <= 0) array.size else minOf(array.size.toLong(), size - position).toInt()
            direct.clear()
            direct.limit(want)
            val read = channel.read(direct, position)
            if (read <= 0) break
            direct.flip()
            direct.get(array, 0, read)
            digest.update(array, 0, read)
            position += read
        }
        updateState(id) { it.copy(sentBytes = it.totalBytes) }
        val done = JSONObject()
            .put("type", "FILE_DONE")
            .put("id", id)
            .put("size", if (size > 0) size else position)
            .put("sha256", digest.digest().joinToString("") { "%02x".format(it) })
        if (!pairing.sendToPeer(peerId, done)) error("连接已断开")
    }

    private suspend fun sendLegacyChunks(id: String, peerId: String, uri: Uri, size: Long) {
        var sent = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                var seq = 0
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                    val ack = CompletableDeferred<Int>()
                    pendingAcks[id] = ack
                    val chunk = JSONObject()
                        .put("type", "FILE_CHUNK")
                        .put("id", id)
                        .put("seq", seq)
                        .put("data", Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP))
                    if (!pairing.sendToPeer(peerId, chunk)) error("连接已断开")
                    runCatching { withTimeout(20_000) { ack.await() } }.getOrElse { error("对方确认超时") }
                    sent += read
                    updateState(id) { it.copy(sentBytes = sent) }
                    seq++
                }
            } ?: error("无法读取文件")
            val done = JSONObject()
                .put("type", "FILE_DONE")
                .put("id", id)
                .put("size", size)
                .put("sha256", digest.digest().joinToString("") { "%02x".format(it) })
            if (!pairing.sendToPeer(peerId, done)) error("连接已断开")
            updateState(id) { it.copy(sentBytes = size, message = "等待对方确认落盘") }
        } catch (error: Exception) {
            DLog.i(context, "file send failed id=$id: ${error.message}")
            updateState(id) { it.copy(status = TransferStatus.Failed, message = error.message ?: "发送失败") }
            pairing.sendToPeer(peerId, JSONObject().put("type", "FILE_ERROR").put("id", id).put("message", error.message ?: "发送失败"))
        } finally {
            pendingAcks.remove(id)
        }
    }

    /** 接收端：一条连接写一段偏移，全部到齐后再校验落盘。 */
    private fun handleDataConnection(socket: Socket, handshake: JSONObject) {
        val id = handshake.optString("id")
        val token = handshake.optString("token")
        val incoming = incomingFiles[id]
        val session = streamSessions[id]
        if (incoming == null || session == null || session.token != token) {
            runCatching { socket.close() }
            return
        }
        val ranged = handshake.has("start") && handshake.has("end")
        var completed = false
        try {
            socket.tcpNoDelay = true
            socket.receiveBufferSize = SOCKET_BUFFER
            // 并行流可能排队等空口，30 秒无字节才判定这条流确实断了。
            socket.soTimeout = 60_000
            val out = socket.getOutputStream()
            out.write((if (ranged) "DATA_OK2\n" else "DATA_OK\n").toByteArray())
            out.flush()

            val input = socket.getInputStream()
            val buffer = ByteArray(IO_BUFFER)
            if (!ranged) {
                // 0.1.13 及更早的发送端：一条连接扛整份文件
                val sink = incoming.writer()
                val digest = incoming.hasher()
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    sink.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    val total = session.addBytes(read.toLong())
                    publishSpeed(id, total, session.startMs, "正在接收", session.lastUi, force = false)
                }
                sink.flush()
                completed = true
                return
            }

            val from = handshake.optLong("start")
            val to = handshake.optLong("end")
            if (from < 0 || to < from || (incoming.offer.size > 0 && to > incoming.offer.size)) {
                error("数据段范围无效")
            }
            RandomAccessFile(incoming.part, "rw").use { file ->
                file.seek(from)
                var position = from
                while (position < to) {
                    val want = minOf(buffer.size.toLong(), to - position).toInt()
                    val read = input.read(buffer, 0, want)
                    if (read <= 0) break
                    file.write(buffer, 0, read)
                    position += read
                    val total = session.addBytes(read.toLong())
                    publishSpeed(id, total, session.startMs, "正在接收", session.lastUi, force = false)
                }
                completed = position == to
                if (!completed) DLog.i(context, "data stream short id=$id from=$from to=$to at=$position")
            }
        } catch (error: Exception) {
            DLog.i(context, "data receive failed id=$id: ${error.message}")
        } finally {
            runCatching { socket.close() }
            // 每条连接只结算一次，避免异常路径重复计数导致收尾状态错乱。
            session.finishOne(broken = !completed)
            if (completed && session.receivedBytes == session.expectedBytes && session.expectedBytes > 0) {
                updateState(id) { it.copy(sentBytes = session.expectedBytes, message = "正在校验并保存") }
            }
        }
    }

    private fun publishSpeed(
        id: String,
        bytes: Long,
        startMs: Long,
        prefix: String,
        lastUi: AtomicLong,
        force: Boolean,
    ) {
        val now = SystemClock.elapsedRealtime()
        val previous = lastUi.get()
        if (!force && now - previous < 250) return
        if (!lastUi.compareAndSet(previous, now)) return
        val elapsed = (now - startMs).coerceAtLeast(1)
        val mbps = bytes / 1024.0 / 1024.0 / (elapsed / 1000.0)
        updateState(id) {
            it.copy(
                sentBytes = bytes,
                speedBps = (bytes / (elapsed / 1000.0)).toLong(),
                message = String.format(Locale.CHINA, "%s %.1f MB/s", prefix, mbps),
            )
        }
    }

    private fun receiveChunk(message: JSONObject) {
        val id = message.optString("id")
        val incoming = incomingFiles[id] ?: return
        try {
            val bytes = Base64.decode(message.optString("data"), Base64.NO_WRAP)
            incoming.writer().write(bytes)
            incoming.hasher().update(bytes)
            val sent = _transfers.value.firstOrNull { it.id == id }?.sentBytes ?: 0
            updateState(id) { it.copy(sentBytes = sent + bytes.size) }
            pairing.sendToPeer(incoming.offer.peerId, JSONObject().put("type", "FILE_ACK").put("id", id).put("seq", message.optInt("seq")))
        } catch (error: Exception) {
            failIncoming(id, error.message ?: "写入失败")
        }
    }

    private fun finishIncoming(message: JSONObject) {
        val id = message.optString("id")
        if (id.isBlank()) return
        scope.launch {
            val session = streamSessions[id]
            if (session != null) {
                // 控制面的 FILE_DONE 可能比最后几个字节先到，等所有数据连接收完。
                val arrived = runCatching { withTimeout(60_000) { session.gate.await() } }.isSuccess
                if (!arrived || session.broken) {
                    failIncoming(id, "连接中断，文件不完整（${session.receivedBytes}/${session.expectedBytes} 字节）")
                    return@launch
                }
                if (session.expectedBytes > 0 && session.receivedBytes != session.expectedBytes) {
                    failIncoming(id, "文件字节不完整（${session.receivedBytes}/${session.expectedBytes}）")
                    return@launch
                }
                updateState(id) { it.copy(sentBytes = session.receivedBytes, message = "正在校验并保存") }
            }
            completeIncoming(id, message, session != null)
        }
    }

    private fun completeIncoming(id: String, message: JSONObject, streamed: Boolean) {
        val incoming = incomingFiles.remove(id) ?: return
        streamSessions.remove(id)
        try {
            incoming.stream?.flush()
            incoming.stream?.close()
            val expected = message.optLong("size", incoming.offer.size)
            val actualSize = incoming.part.length()
            if (expected > 0 && actualSize != expected) error("文件大小不一致：$actualSize/$expected")
            val digest = if (streamed) hash(incoming.part) else incoming.digestOrNull()?.digest()?.joinToString("") { "%02x".format(it) }
            val expectedHash = message.optString("sha256")
            if (!expectedHash.isNullOrBlank() && digest != null && expectedHash != digest) error("文件校验失败")
            val dir = context.getExternalFilesDir("received") ?: File(context.filesDir, "received")
            dir.mkdirs()
            val target = targetFor(dir, incoming.offer)
            if (!incoming.part.renameTo(target)) {
                incoming.part.copyTo(target, overwrite = true)
                incoming.part.delete()
            }
            updateState(id) {
                it.copy(
                    status = TransferStatus.Done,
                    sentBytes = actualSize,
                    savedPath = target.absolutePath,
                    message = "已保存",
                )
            }
            pairing.sendToPeer(incoming.offer.peerId, JSONObject().put("type", "FILE_COMPLETE").put("id", id))
            DLog.i(context, "file received id=$id path=${target.absolutePath}")
        } catch (error: Exception) {
            incoming.part.delete()
            updateState(id) { it.copy(status = TransferStatus.Failed, message = error.message ?: "接收失败") }
            pairing.sendToPeer(
                incoming.offer.peerId,
                JSONObject().put("type", "FILE_ERROR").put("id", id).put("message", error.message ?: "接收失败"),
            )
        }
    }

    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(IO_BUFFER)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun failIncoming(id: String, message: String) {
        incomingFiles.remove(id)?.let { incoming ->
            runCatching { incoming.stream?.close() }
            incoming.part.delete()
        }
        streamSessions.remove(id)?.finishOne(broken = true)
        updateState(id) { it.copy(status = TransferStatus.Failed, message = message) }
    }

    private fun updateState(id: String, block: (FileTransferState) -> FileTransferState) {
        _transfers.update { list ->
            list.map { old ->
                if (old.id != id) return@map old
                val next = block(old)
                // 只在「第一次变成完成」时记一条，重试/进度更新不重复写。
                if (next.status == TransferStatus.Done && old.status != TransferStatus.Done) {
                    val action = if (next.direction == TransferDirection.Send) "发送" else "接收"
                    com.handemu.connect.history.ConnectionLog.add(
                        next.peerId,
                        com.handemu.connect.history.ConnectionLog.Kind.File,
                        "$action「${next.name}」· ${com.handemu.connect.history.ConnectionLog.sizeLabel(next.totalBytes)}",
                    )
                }
                next
            }
        }
    }

    private fun queryMeta(uri: Uri): Triple<String, Long, String> {
        var name = "文件"
        var size = 0L
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex >= 0) name = cursor.getString(nameIndex) ?: name
                if (sizeIndex >= 0) size = cursor.getLong(sizeIndex)
            }
        }
        val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
        return Triple(sanitize(name), size, mime)
    }

    private fun sanitize(name: String): String {
        val clean = name.replace(Regex("[/\\\\:*?\"<>|]"), "_").trim()
        return clean.ifBlank { "file_${System.currentTimeMillis()}" }.take(120)
    }

    /**
     * 收到的东西落在哪。
     *
     * 单文件直接进接收目录；来自文件夹的按 [IncomingFileOffer.relPath] 逐级还原，第一段是文件夹名。
     * 每一段都过 sanitize，`..` 这类段直接丢掉——对方构造 `../../` 也写不出接收目录。
     */
    private fun targetFor(dir: File, offer: IncomingFileOffer): File {
        val segments = offer.relPath.split('/', '\\')
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .map { sanitize(it) }
        if (segments.size < 2) return uniqueFile(dir, sanitize(offer.name))
        val parent = segments.dropLast(1).fold(dir) { acc, seg -> File(acc, seg) }
        parent.mkdirs()
        return uniqueFile(parent, segments.last())
    }

    private fun uniqueFile(dir: File, name: String): File {
        var file = File(dir, name)
        if (!file.exists()) return file
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (file.exists()) {
            file = File(dir, "$base($index)$ext")
            index++
        }
        return file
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

    private class IncomingFile(
        val offer: IncomingFileOffer,
        val part: File,
    ) {
        private var digest: MessageDigest? = null
        var stream: BufferedOutputStream? = null
            private set

        fun writer(): BufferedOutputStream =
            stream ?: BufferedOutputStream(FileOutputStream(part), IO_BUFFER).also { stream = it }

        fun hasher(): MessageDigest =
            digest ?: MessageDigest.getInstance("SHA-256").also { digest = it }

        fun digestOrNull(): MessageDigest? = digest
    }

    /** 一次传输里所有并行流共享的进度与完成门闩。 */
    private class StreamSession(
        val token: String,
        val streams: Int,
        val expectedBytes: Long,
        initialBytes: Long = 0,
    ) {
        val gate = CompletableDeferred<Unit>()
        val startMs = SystemClock.elapsedRealtime()
        val lastUi = AtomicLong(0)
        private val received = AtomicLong(initialBytes)
        private val finished = AtomicInteger(0)
        @Volatile
        var broken = false
            private set

        /** 对端暂停时把这条流作废：数据会断，但不能当成失败，.part 要留着续传。 */
        fun markBroken() {
            broken = true
        }

        val receivedBytes: Long
            get() = received.get()

        fun addBytes(count: Long): Long = received.addAndGet(count)

        fun finishOne(broken: Boolean) {
            if (broken) this.broken = true
            if (finished.incrementAndGet() >= streams) gate.complete(Unit)
        }
    }

    private companion object {
        const val PARALLEL_STREAMS = 4
        const val MAX_STREAMS = 8
        const val PARALLEL_MIN_BYTES = 8L * 1024 * 1024
        const val IO_BUFFER = 1 shl 20
        const val SOCKET_BUFFER = 1 shl 20
    }
}