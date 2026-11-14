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
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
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
    private val incomingFiles = ConcurrentHashMap<String, IncomingFile>()

    init {
        pairing.addLinkMessageHandler { peerId, message -> onLinkMessage(peerId, message) }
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
            incomingFiles[id] = IncomingFile(offer, target, digest, FileOutputStream(target))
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
        var sent = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            updateState(id) { it.copy(status = TransferStatus.Transferring, message = "正在发送") }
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
            pendingAccept.remove(id)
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
        val output: FileOutputStream,
    )
}
