package core

import org.jcodec.codecs.h264.H264Decoder
import org.jcodec.scale.AWTUtil
import org.json.JSONObject
import java.awt.image.BufferedImage
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 桌面端作为「观看 + 控制端」接管一台手机的屏幕。
 *
 * 被控端跑的是官方 scrcpy-server（5.0.1），所以这里说的是 scrcpy 协议而不是自研格式：
 * video 流 `dummy(1) + 设备名(64) + codecId(4)` 之后是「12 字节头 + payload」，control 流是
 * scrcpy 的二进制 control_msg。外壳（SCREEN_OFFER / SCREEN_READY / 三条数据流）沿用 Demu 自己的握手。
 */
class ScreenSession(
    private val engine: Engine,
    val peerId: String,
    val peerName: String,
) {
    companion object {
        private const val SERVER_VERSION = "5.0.1"
        private const val CONFIG_FLAG = 1L shl 62
        private const val KEY_FLAG = 1L shl 61

        /** scrcpy control_msg 类型 */
        private const val TYPE_INJECT_KEYCODE = 0
        private const val TYPE_INJECT_TOUCH = 2
        private const val TYPE_SET_SCREEN_POWER = 10
    }

    @Volatile var onFrame: ((BufferedImage) -> Unit)? = null
    @Volatile var onStatus: ((String, Boolean) -> Unit)? = null
    @Volatile var onSize: ((Int, Int) -> Unit)? = null

    @Volatile var running = true
        private set

    @Volatile var width = 0
        private set

    @Volatile var height = 0
        private set

    @Volatile var canControl = false
        private set

    val sessionId: String = UUID.randomUUID().toString()

    private val ready = CountDownLatch(1)
    @Volatile private var token = ""
    @Volatile private var failure = ""

    @Volatile private var videoSocket: Socket? = null
    @Volatile private var audioSocket: Socket? = null
    /** 被控端是否真的开了音频流；它没开就不能多接一条，否则会卡住它的 accept 顺序。 */
    @Volatile private var canAudio = false
    /** 握手是否已完成（收到 SCREEN_READY）。调用方要按这个来计时，不能在 start() 之后立刻数秒。 */
    val isReady: Boolean get() = ready.count == 0L
    /** 会话是否已经失败，失败就别再等了。 */
    val failed: Boolean get() = failure.isNotBlank()
    @Volatile private var controlSocket: Socket? = null
    @Volatile private var controlOut: OutputStream? = null
    private val controlLock = Any()

    /** 发起共享请求。真正的流在收到 SCREEN_READY 之后才开。 */
    fun start() {
        if (!engine.isLinked(peerId)) {
            status("对方不在线，先连上设备再控制", true)
            finish()
            return
        }
        thread(isDaemon = true, name = "screen-offer-$peerId") {
            val sent = engine.sendToPeer(
                peerId,
                JSONObject()
                    .put("type", "SCREEN_OFFER")
                    .put("id", sessionId)
                    .put("version", SERVER_VERSION),
            )
            if (!sent) {
                status("对方不在线，无法发起屏幕控制", true)
                finish()
                return@thread
            }
            status("正在请求对方共享屏幕…", false)
            // 手机端要临时部署 scrcpy-server、拉起服务、申请录屏授权，实测慢的时候能到一分钟。
            // 以前等 45 秒，超时就报「对方没有响应」，其实它只是还在启动。
            val ok = ready.await(120, TimeUnit.SECONDS)
            if (!ok) {
                status(if (failure.isNotBlank()) failure else "对方没有响应共享请求（可能未授予录屏/高级权限）", true)
                finish()
                return@thread
            }
            openStreams()
        }
    }

    /** 由 Engine 的消息拦截器转发过来；返回 true 表示这条消息归本会话消费。 */
    fun onMessage(message: JSONObject): Boolean {
        val id = message.optString("id")
        if (id.isNotBlank() && id != sessionId) return false
        when (message.optString("type")) {
            "SCREEN_READY" -> {
                if (message.optString("version") != SERVER_VERSION) {
                    failure = "请把手机端更新到最新版本"
                    ready.countDown()
                    return true
                }
                token = message.optString("token")
                canControl = message.optBoolean("control", false)
                canAudio = message.optBoolean("audio", false)
                if (token.isBlank()) {
                    failure = "对方未返回有效的连接凭证"
                } else {
                    ready.countDown()
                }
                return true
            }
            "SCREEN_NOTICE" -> {
                val notice = message.optString("message")
                status(notice, notice.contains("失败"))
                return true
            }
            "SCREEN_ERROR" -> {
                val text = message.optString("message", "对方无法共享屏幕")
                failure = text
                ready.countDown()
                status(text, true)
                return true
            }
            "SCREEN_STOP" -> {
                val text = message.optString("message", "对方已结束共享")
                status(text, true)
                // 先让等待方醒过来，再收掉本地资源。
                ready.countDown()
                finish()
                return true
            }
        }
        return false
    }

    private fun openStreams() {
        status("画面通道正在建立…", false)
        val video = try {
            openStream("video")
        } catch (t: Throwable) {
            status("画面通道失败：${t.message}", true)
            finish()
            return
        }
        videoSocket = video
        // 被控端 scrcpy 是按 video → audio → control 的顺序 accept 的，缺哪一条就卡在哪一步，
        // 后面的流永远连不上、画面一帧都不发。Android 12+（SDK>=30）手机端一定用 audio=true
        // 起服务端，所以 audio 这条必须开——桌面端不复用声音，接住之后读丢就行。
        if (canAudio) runCatching { openStream("audio") }
            .onSuccess { socket ->
                audioSocket = socket
                thread(isDaemon = true, name = "screen-audio-$peerId") {
                    val sink = ByteArray(8192)
                    runCatching {
                        val input = socket.getInputStream()
                        while (running && input.read(sink) >= 0) Unit
                    }
                }
            }
            .onFailure { status("音频通道未建立（不影响画面）：${it.message}", false) }
        // 控制流必须建：少一条会让被控端 scrcpy 的连接拓扑对不上。
        runCatching { openStream("control") }
            .onSuccess {
                controlSocket = it
                controlOut = it.getOutputStream()
                if (!canControl) status("画面已连接 · 对方未允许远程控制", false)
            }
            .onFailure { status("控制通道失败：${it.message}（只能看不能控）", false) }

        thread(isDaemon = true, name = "screen-video-$peerId") { runVideo(video) }
    }

    private fun openStream(kind: String): Socket {
        val socket = engine.openDataStream(
            peerId,
            JSONObject()
                .put("type", "SCREEN_DATA_CONNECT")
                .put("id", sessionId)
                .put("token", token)
                .put("peer", peerId)
                .put("kind", kind),
        )
        val ack = engine.readStreamAck(socket)
        if (ack != "DEMU_STREAM_OK") {
            runCatching { socket.close() }
            throw IllegalStateException("对方未接受 $kind 通道（$ack）")
        }
        socket.soTimeout = 0
        return socket
    }

    /** 读 scrcpy 视频流并逐帧解码。 */
    private fun runVideo(socket: Socket) {
        val decoder = H264Decoder()
        try {
            val input = socket.getInputStream()
            readExactly(input, 1) // dummy byte
            readExactly(input, 64) // 设备名，只为对齐协议边界
            val codec = readExactly(input, 4)
            if (!codec.contentEquals(byteArrayOf(0x68, 0x32, 0x36, 0x34))) {
                status("对端提供的不是 H.264（${codec.joinToString("") { "%02x".format(it) }}）", true)
                return
            }
            status("画面已连接", false)
            var frames = 0
            var lastReport = System.currentTimeMillis()
            var decodedBytes = 0L
            while (running) {
                val header = readExactly(input, 12)
                if (header[0].toInt() and 0x80 != 0) {
                    // codec meta 包：宽高在 4/8 偏移
                    val w = int32(header, 4)
                    val h = int32(header, 8)
                    if (w > 0 && h > 0 && (w != width || h != height)) {
                        width = w
                        height = h
                        onSize?.invoke(w, h)
                    }
                    continue
                }
                val ptsFlags = long64(header, 0)
                val length = int32(header, 8)
                if (length <= 0 || length > 16 * 1024 * 1024) throw IllegalStateException("视频帧长度异常：$length")
                val payload = readExactly(input, length)
                decodedBytes += length
                val isConfig = ptsFlags and CONFIG_FLAG != 0L
                // config 包（SPS/PPS）也要喂给解码器，否则关键帧解不出来。
                val picture = runCatching {
                    decoder.decodeFrame(ByteBuffer.wrap(payload), null)
                }.getOrNull() ?: continue
                if (isConfig) continue
                val image = runCatching { AWTUtil.toBufferedImage(picture) }.getOrNull() ?: continue
                if (image.width != width || image.height != height) {
                    width = image.width
                    height = image.height
                    onSize?.invoke(width, height)
                }
                onFrame?.invoke(image)
                frames++
                val now = System.currentTimeMillis()
                if (now - lastReport >= 1_000) {
                    if (frames < 3) {
                        status("画面已连接但几乎没有帧（${frames}fps，${decodedBytes / 1024}KB/s），对端可能在省电或解码失败", true)
                    }
                    frames = 0
                    decodedBytes = 0
                    lastReport = now
                }
            }
        } catch (e: EOFException) {
            if (running) status("对方结束了画面传输", true)
        } catch (t: Throwable) {
            if (running) status("画面中断：${t.message}", true)
        } finally {
            finish()
        }
    }

    // ---------------- 控制 ----------------

    fun touch(action: Int, x: Float, y: Float) {
        if (width <= 0 || height <= 0) return
        if (!canControl) return
        val out = controlOut ?: return
        val buffer = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
        buffer.put(TYPE_INJECT_TOUCH.toByte())
        buffer.put(action.toByte())
        buffer.putLong(-2L) // scrcpy 的 POINTER_ID_MOUSE
        buffer.putInt(x.toInt().coerceIn(0, width - 1))
        buffer.putInt(y.toInt().coerceIn(0, height - 1))
        buffer.putShort(width.coerceAtMost(65535).toShort())
        buffer.putShort(height.coerceAtMost(65535).toShort())
        buffer.putShort((if (action == 1) 0 else 0xffff).toShort())
        buffer.putInt(0)
        buffer.putInt(0)
        write(buffer.array())
    }

    /** 鼠标滚轮 → 触控滑动（scrcpy TYPE_INJECT_SCROLL = 3，20 字节）。 */
    fun scroll(x: Float, y: Float, hScroll: Float, vScroll: Float) {
        if (width <= 0 || height <= 0 || !canControl) return
        val buffer = ByteBuffer.allocate(21).order(ByteOrder.BIG_ENDIAN)
        buffer.put(3)
        buffer.putInt(x.toInt().coerceIn(0, width - 1))
        buffer.putInt(y.toInt().coerceIn(0, height - 1))
        buffer.putShort(width.coerceAtMost(65535).toShort())
        buffer.putShort(height.coerceAtMost(65535).toShort())
        buffer.putShort((hScroll * 1000).toInt().coerceIn(-32768, 32767).toShort())
        buffer.putShort((vScroll * 1000).toInt().coerceIn(-32768, 32767).toShort())
        buffer.putInt(0)
        write(buffer.array())
    }

    fun key(keyCode: Int) {
        if (!canControl) return
        repeat(2) { index ->
            val buffer = ByteBuffer.allocate(14).order(ByteOrder.BIG_ENDIAN)
            buffer.put(TYPE_INJECT_KEYCODE.toByte())
            buffer.put(index.toByte()) // 0=DOWN 1=UP
            buffer.putInt(keyCode)
            buffer.putInt(0) // repeat
            buffer.putInt(0) // metaState
            write(buffer.array())
        }
    }

    /** 只点亮屏幕，不解锁。 */
    fun wakeScreen() {
        if (!canControl) return
        val buffer = ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN)
        buffer.put(TYPE_SET_SCREEN_POWER.toByte())
        buffer.put(2) // MODE_TURN_SCREEN_ON
        write(buffer.array())
    }

    private fun write(bytes: ByteArray) {
        val out = controlOut ?: return
        synchronized(controlLock) {
            runCatching {
                out.write(bytes)
                out.flush()
            }.onFailure { status("控制通道已断开：${it.message}", true) }
        }
    }

    fun stop(notify: Boolean = true) {
        if (notify && running) {
            engine.sendToPeer(peerId, JSONObject().put("type", "SCREEN_STOP").put("id", sessionId))
        }
        finish()
    }

    private fun finish() {
        if (!running) return
        running = false
        ready.countDown()
        runCatching { videoSocket?.close() }
        runCatching { audioSocket?.close() }
        runCatching { controlSocket?.close() }
        videoSocket = null
        audioSocket = null
        controlSocket = null
        controlOut = null
    }

    private fun status(text: String, isError: Boolean) {
        onStatus?.invoke(text, isError)
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray {
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read < 0) throw EOFException("画面通道已关闭")
            offset += read
        }
        return buffer
    }

    private fun int32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 24) or
            ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or
            (bytes[offset + 3].toInt() and 0xff)

    private fun long64(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 8) {
            value = (value shl 8) or (bytes[offset + index].toLong() and 0xff)
        }
        return value
    }
}