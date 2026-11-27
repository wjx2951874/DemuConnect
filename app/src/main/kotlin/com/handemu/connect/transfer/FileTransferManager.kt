package com.handemu.connect.transfer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import android.provider.OpenableColumns
import com.handemu.connect.DLog
import com.handemu.connect.pairing.PairingManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import android.os.SystemClock
import android.util.Base64

enum class TransferDirection { Send, Receive }
enum class TransferStatus { Waiting, Transferring, Done, Failed, Rejected }

data class FileTransferState(
    val id: String,
    val peerId: String,
    val name: String,
    val direction: TransferDirection,
    val totalBytes: Long,
    val sentBytes: Long = 0,
    val status: TransferStatus = TransferStatus.Waiting,
    val message: String = "",
    val savedPath: String = "",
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
)

/**
 * 文件传输：复用配对后的 TCP 长连接，按 JSON 行发送元数据和 32KB 分片。
 * 每片等待 ACK，超时即失败，避免大文件写一半就静默丢数据。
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
    private val dataTokens = ConcurrentHashMap<String, String>()
    private val incomingFiles = ConcurrentHashMap<String, IncomingFile>()

    init {
        pairing.addLinkMessageHandler { peerId, message -> onLinkMessage(peerId, message) }
        // 文件二进制直传：对端会另开一条裸 TCP 连接过来，这里负责把它接到对应文件。
        pairing.setDataConnectionHandler { socket, handshake ->
            scope.launch { handleDataConnection(socket, handshake) }
        }
    }

    fun sendFile(peerId: String, uri: Uri) {
        scope.launch {
            val meta = queryMeta(uri)
            val id = UUID.randomUUID().toString()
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
            sendContent(id, peerId, uri, meta.second)
        }
    }

    fun accept(offer: IncomingFileOffer) {
        scope.launch {
            val id = offer.id
            val part = File(context.cacheDir, "transfers").apply { mkdirs() }
            val target = File(part, "$id.part")
            val digest = MessageDigest.getInstance("SHA-256")
            incomingFiles[id] = IncomingFile(
                offer, target, digest,
                BufferedOutputStream(FileOutputStream(target), 1 shl 20),
            )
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
                )
                _incoming.value = offer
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
                if (id.isNotBlank() && token.isNotBlank()) dataTokens[id] = token
            }
            "FILE_CHUNK" -> receiveChunk(message)
            "FILE_ACK" -> pendingAcks.remove(message.optString("id"))?.complete(message.optInt("seq"))
            "FILE_DONE" -> finishIncoming(message)
            "FILE_COMPLETE" -> updateState(message.optString("id")) {
                it.copy(status = TransferStatus.Done, sentBytes = it.totalBytes, message = "已送达")
            }
            "FILE_ERROR" -> {
                val id = message.optString("id")
                updateState(id) { it.copy(status = TransferStatus.Failed, message = message.optString("message", "传输失败")) }
                incomingFiles.remove(id)?.let { incoming ->
                    runCatching { incoming.output.close() }
                    incoming.part.delete()
                }
            }
        }
    }

    private suspend fun sendContent(id: String, peerId: String, uri: Uri, size: Long) {
        updateState(id) { it.copy(status = TransferStatus.Transferring, message = "正在发送") }
        val streamed = runCatching { sendViaDataChannel(id, peerId, uri, size) }
            .onFailure { DLog.i(context, "data channel failed id=$id: ${it.message}") }
            .getOrDefault(false)
        if (streamed) {
            updateState(id) { it.copy(sentBytes = size, message = "等待对方确认落盘") }
            return
        }
        // 对方还是老版本（没有 FILE_DATA_CONNECT）时回退到原来的 JSON 分片，兼容旧包。
        sendLegacyChunks(id, peerId, uri, size)
    }

    /** 裸 TCP 直传：1MB 缓冲、无逐片 ACK，接近链路极限。 */
    private suspend fun sendViaDataChannel(id: String, peerId: String, uri: Uri, size: Long): Boolean =
        withContext(Dispatchers.IO) {
            val endpoint = pairing.dataEndpoint(peerId) ?: return@withContext false
            val token = UUID.randomUUID().toString()
            val request = JSONObject()
                .put("type", "FILE_STREAM_REQ")
                .put("id", id)
                .put("token", token)
            if (!pairing.sendToPeer(peerId, request)) return@withContext false
            // 让对端先登记 token，否则它可能把这条连接当陌生连接丢掉
            delay(60)
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.sendBufferSize = 1 shl 20
                socket.soTimeout = 15_000
                socket.connect(InetSocketAddress(endpoint.first, endpoint.second), 6_000)
                val hello = JSONObject()
                    .put("type", "FILE_DATA_CONNECT")
                    .put("id", id)
                    .put("token", token)
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
                writer.write(hello.toString() + "\n")
                writer.flush()
                val ackReader = BufferedReader(InputStreamReader(socket.getInputStream()))
                val ack = ackReader.readLine() ?: return@withContext false
                if (ack != "DATA_OK") return@withContext false

                val out = socket.getOutputStream()
                val digest = MessageDigest.getInstance("SHA-256")
                var sent = 0L
                var lastUi = 0L
                val start = SystemClock.elapsedRealtime()
                val buffer = ByteArray(1 shl 20)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        sent += read
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastUi >= 200) {
                            lastUi = now
                            publishSpeed(id, sent, start, "正在发送")
                        }
                    }
                } ?: error("无法读取文件")
                out.flush()
                runCatching { socket.shutdownOutput() }
                updateState(id) { it.copy(sentBytes = size) }
                val done = JSONObject()
                    .put("type", "FILE_DONE")
                    .put("id", id)
                    .put("size", size)
                    .put("sha256", digest.digest().joinToString("") { "%02x".format(it) })
                if (!pairing.sendToPeer(peerId, done)) error("连接已断开")
            }
            true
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

    /** 接收端：裸流写盘，每 200ms 刷一次进度与速度。 */
    private fun handleDataConnection(socket: Socket, handshake: JSONObject) {
        val id = handshake.optString("id")
        val token = handshake.optString("token")
        val incoming = incomingFiles[id]
        if (incoming == null || dataTokens[id] != token) {
            runCatching { socket.close() }
            return
        }
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 30_000
            val out = socket.getOutputStream()
            out.write("DATA_OK\n".toByteArray())
            out.flush()

            val input = socket.getInputStream()
            val buffer = ByteArray(1 shl 20)
            val total = incoming.offer.size
            var received = 0L
            var lastUi = 0L
            val start = SystemClock.elapsedRealtime()
            while (total <= 0 || received < total) {
                val read = input.read(buffer)
                if (read <= 0) break
                incoming.output.write(buffer, 0, read)
                incoming.digest.update(buffer, 0, read)
                received += read
                val now = SystemClock.elapsedRealtime()
                if (now - lastUi >= 200) {
                    lastUi = now
                    publishSpeed(id, received, start, "正在接收")
                }
            }
            incoming.output.flush()
            updateState(id) { it.copy(sentBytes = received) }
            if (total > 0 && received < total) {
                failIncoming(id, "连接中断（$received/$total 字节）")
            }
        } catch (error: Exception) {
            failIncoming(id, error.message ?: "接收失败")
        } finally {
            runCatching { socket.close() }
            dataTokens.remove(id)
        }
    }

    private fun publishSpeed(id: String, bytes: Long, startMs: Long, prefix: String) {
        val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1)
        val mbps = bytes / 1024.0 / 1024.0 / (elapsed / 1000.0)
        updateState(id) {
            it.copy(sentBytes = bytes, message = String.format(Locale.CHINA, "%s %.1f MB/s", prefix, mbps))
        }
    }

    private fun receiveChunk(message: JSONObject) {
        val id = message.optString("id")
        val incoming = incomingFiles[id] ?: return
        try {
            val bytes = Base64.decode(message.optString("data"), Base64.NO_WRAP)
            incoming.output.write(bytes)
            incoming.digest.update(bytes)
            val sent = _transfers.value.firstOrNull { it.id == id }?.sentBytes ?: 0
            updateState(id) { it.copy(sentBytes = sent + bytes.size) }
            pairing.sendToPeer(incoming.offer.peerId, JSONObject().put("type", "FILE_ACK").put("id", id).put("seq", message.optInt("seq")))
        } catch (error: Exception) {
            failIncoming(id, error.message ?: "写入失败")
        }
    }

    private fun finishIncoming(message: JSONObject) {
        val id = message.optString("id")
        val incoming = incomingFiles.remove(id) ?: return
        try {
            incoming.output.flush()
            incoming.output.close()
            val expected = message.optLong("size", incoming.offer.size)
            val actualSize = incoming.part.length()
            val digest = incoming.digest.digest().joinToString("") { "%02x".format(it) }
            if (expected > 0 && actualSize != expected) error("文件大小不一致：$actualSize/$expected")
            val expectedHash = message.optString("sha256")
            if (expectedHash.isNotBlank() && expectedHash != digest) error("文件校验失败")
            val dir = context.getExternalFilesDir("received") ?: File(context.filesDir, "received")
            dir.mkdirs()
            val target = uniqueFile(dir, sanitize(incoming.offer.name))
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
            failIncoming(id, error.message ?: "接收失败")
        }
    }

    private fun failIncoming(id: String, message: String) {
        incomingFiles.remove(id)?.let { incoming ->
            runCatching { incoming.output.close() }
            incoming.part.delete()
        }
        updateState(id) { it.copy(status = TransferStatus.Failed, message = message) }
    }

    private fun updateState(id: String, block: (FileTransferState) -> FileTransferState) {
        _transfers.update { list -> list.map { if (it.id == id) block(it) else it } }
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

    private data class IncomingFile(
        val offer: IncomingFileOffer,
        val part: File,
        val digest: MessageDigest,
        val output: BufferedOutputStream,
    )
}
