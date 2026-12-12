package core

import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.swscale.SwsContext
import org.bytedeco.ffmpeg.global.avcodec.*
import org.bytedeco.ffmpeg.global.avutil.*
import org.bytedeco.ffmpeg.global.swscale.*
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.IntPointer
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
 * FFmpeg 的 avio 读回调是从 native 线程里调 Java 的 read() 的，
 * 用 PipedInputStream 时它在 JVM 里 wait() 会和 JNI 调用互相卡住（实测 grabImage 永不返回）。
 * 这里换成阻塞队列：有数据立刻返回，没数据 take() 等待，行为对 native 侧最稳定。
 */
private class QueueInputStream : InputStream() {
    private val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
    private var current: ByteArray? = null
    private var offset = 0
    @Volatile private var finished = false

    fun feed(bytes: ByteArray) {
        if (!finished) queue.put(bytes)
    }

    fun finish() {
        finished = true
        queue.offer(ByteArray(0))
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (true) {
            val cur = current
            if (cur != null && offset < cur.size) {
                val n = minOf(len, cur.size - offset)
                System.arraycopy(cur, offset, b, off, n)
                offset += n
                return n
            }
            current = null
            offset = 0
            val next = try { queue.take() } catch (_: InterruptedException) { return -1 }
            if (next.isEmpty()) return -1
            current = next
        }
    }
}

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

    @Volatile var displayOn = true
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
    @Volatile var audio: AudioPlayer? = null
        private set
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
                // 以前这条流是「接住然后读丢」，所以桌面端永远没声音。
                // 现在交给 AudioPlayer：先读 4 字节 codec id，再按 12 字节头逐包 Opus 解码播出来。
                audio?.stop()
                val player = AudioPlayer { text, bad -> status(text, bad) }
                audio = player
                player.start(socket.getInputStream())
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
        val toImage = YuvToImage()
        var ctx: AVCodecContext? = null
        var pkt: AVPacket? = null
        var frame: AVFrame? = null
        try {
            val input = socket.getInputStream()
            // 5.0.1 默认先发 1 字节 dummy + 64 字节设备名，再发 codec；
            // 若以后把它关掉，流第一个 4 字节直接就是 "h264"，这里自适应兼容两种。
            val h264 = byteArrayOf(0x68, 0x32, 0x36, 0x34)
            var codec = readExactly(input, 4)
            if (!codec.contentEquals(h264)) {
                readExactly(input, 61) // 已读 4，补满 1+64 前缀
                codec = readExactly(input, 4)
            }
            if (!codec.contentEquals(h264)) {
                status("对端提供的不是 H.264（${codec.joinToString("") { "%02x".format(it) }}）", true)
                return
            }
            // 流元数据：4 字节标志（最高位恒为 1）+ 4 字节宽 + 4 字节高。
            val meta = readExactly(input, 12)
            val metaW = int32(meta, 4)
            val metaH = int32(meta, 8)
            if (metaW > 0 && metaH > 0) {
                width = metaW
                height = metaH
                onSize?.invoke(metaW, metaH)
            }
            status("画面已连接 ${metaW}x${metaH}", false)

            // 直接用 avcodec 解，不经过 avformat：
            // scrcpy 每帧边界由 12 字节头给出，本来就不需要 demuxer，
            // 而 FFmpegFrameGrabber 在非 seekable 实时流上会卡住不吐帧（实测 grabImage 永不返回）。
            val dec = avcodec_find_decoder(AV_CODEC_ID_H264)
                ?: run { status("系统里没有 H.264 解码器", true); return }
            val c = avcodec_alloc_context3(dec)
            c.flags(c.flags() or AV_CODEC_FLAG_LOW_DELAY)
            if (avcodec_open2(c, dec, null as org.bytedeco.ffmpeg.avutil.AVDictionary?) < 0) {
                status("H.264 解码器初始化失败", true)
                return
            }
            ctx = c
            val p = av_packet_alloc()
            val f = av_frame_alloc()
            pkt = p
            frame = f

            var frames = 0
            var packetsThisSecond = 0
            var bytesThisSecond = 0
            val noConvert = System.getenv("DEMU_SCREEN_NOCONVERT") != null
            var lastReport = System.currentTimeMillis()
            while (running) {
                val header = readExactly(input, 12)
                val length = int32(header, 8)
                if (length == 0) continue
                if (length < 0 || length > 16 * 1024 * 1024) throw IllegalStateException("视频帧长度异常：$length")
                val payload = readExactly(input, length)
                packetsThisSecond++
                bytesThisSecond += length

                av_new_packet(p, length)
                p.data().put(payload, 0, payload.size)
                val sent = avcodec_send_packet(c, p)
                av_packet_unref(p)
                if (sent < 0 && sent != -11 /* EAGAIN */) continue

                while (avcodec_receive_frame(c, f) == 0) {
                    if (noConvert) {
                        av_frame_unref(f)
                        frames++
                        continue
                    }
                    val image = toImage.convert(f)
                    av_frame_unref(f)
                    if (image == null) continue
                    if (image.width != width || image.height != height) {
                        width = image.width
                        height = image.height
                        onSize?.invoke(width, height)
                    }
                    onFrame?.invoke(image)
                    frames++
                }
                val now = System.currentTimeMillis()
                if (now - lastReport >= 1_000) {
                    // 诊断：把每秒真实解码帧数打出来，用来区分「网络收不到帧」和「我们转图太慢」
                    if (System.getenv("DEMU_SCREEN_TRACE") != null) {
                        status("解码 ${frames}fps（收包 ${packetsThisSecond}，${bytesThisSecond / 1024}KB/s）", false)
                    } else if (frames == 0) {
                        status("已连接但这一秒没有解出帧，对端可能在省电", true)
                    }
                    frames = 0
                    packetsThisSecond = 0
                    bytesThisSecond = 0
                    lastReport = now
                }
            }
        } catch (e: EOFException) {
            if (running) status("对方结束了画面传输", true)
        } catch (t: Throwable) {
            if (running) status("画面中断：${t.message}", true)
        } finally {
            runCatching { toImage.release() }
            runCatching { frame?.let { av_frame_free(it) } }
            runCatching { pkt?.let { av_packet_free(it) } }
            runCatching { ctx?.let { avcodec_free_context(it) } }
            finish()
        }
    }

    /**
     * YUV → BufferedImage。sws 上下文和目标帧都复用：
     * 1200x2670 一帧 BGR 就有 9.6MB，25fps 下每帧重新分配等于每秒新造 240MB，必然卡成 PPT。
     */
    private class YuvToImage {
        private var sws: SwsContext? = null
        private var dst: AVFrame? = null
        private var w = 0
        private var h = 0
        private var stride = 0

        fun convert(src: AVFrame): BufferedImage? {
            val sw = src.width()
            val sh = src.height()
            if (sw <= 0 || sh <= 0) return null
            if (sws == null || dst == null || w != sw || h != sh) {
                release()
                w = sw
                h = sh
                // 目标帧交给 FFmpeg 自己按 BGR24 分配：它会同时把 data 指针和 linesize
                // 一起填好。之前手工 new PointerPointer + IntPointer 传进去，
                // linesize 根本没写进 native 内存（实测读回来是 0），
                // sws_scale 判定目标地址非法直接返回 -22，一块像素都不写 → 出来全黑。
                sws = sws_getContext(
                    w, h, src.format(),
                    w, h, AV_PIX_FMT_BGR24,
                    SWS_BILINEAR,
                    null as org.bytedeco.ffmpeg.swscale.SwsFilter?,
                    null as org.bytedeco.ffmpeg.swscale.SwsFilter?,
                    null as org.bytedeco.javacpp.DoublePointer?,
                ) ?: return null
                val f = av_frame_alloc()
                f.format(AV_PIX_FMT_BGR24)
                f.width(w)
                f.height(h)
                if (av_frame_get_buffer(f, 32) < 0) {
                    av_frame_free(f)
                    return null
                }
                dst = f
                stride = f.linesize(0)
            }
            val s = sws ?: return null
            val d = dst ?: return null
            @Suppress("UNCHECKED_CAST")
            val ret = sws_scale(
                s,
                src.data() as org.bytedeco.javacpp.PointerPointer<org.bytedeco.javacpp.Pointer>,
                src.linesize(), 0, h,
                d.data() as org.bytedeco.javacpp.PointerPointer<org.bytedeco.javacpp.Pointer>,
                d.linesize(),
            )
            if (ret < 0) return null

            val image = BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR)
            // 按目标帧真实行宽取数据，再逐行拷进 BufferedImage（它的 stride 可能带 padding）
            val raw = ByteArray(stride * h)
            d.data(0).position(0).capacity(stride.toLong() * h).get(raw)
            val target = (image.raster.dataBuffer as java.awt.image.DataBufferByte).data
            val imgStride = target.size / h
            val rowBytes = w * 3
            for (y in 0 until h) {
                System.arraycopy(raw, y * stride, target, y * imgStride, rowBytes)
            }
            return image
        }

        fun release() {
            dst?.let { av_frame_free(it) }
            dst = null
            sws?.let { sws_freeContext(it) }
            sws = null
            w = 0
            h = 0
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
        // 协议要求先把 [-16,16] 归一化到 [-1,1]，再转 i16 定点（×32767）。
        // 原来直接乘 1000，等于只给了 3% 的位移量，滚动手感几乎为 0。
        fun fix(v: Float): Short {
            val norm = (v / 16f).coerceIn(-1f, 1f)
            return (norm * 32767f).toInt().toShort()
        }
        buffer.putShort(fix(hScroll))
        buffer.putShort(fix(vScroll))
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

    /**
     * 显示电源开关（投屏时把手机屏幕关掉，省电且防误触）。
     *
     * 协议只认 1 = 开、0 = 关（scrcpy master 的 SET_DISPLAY_POWER 是 bool on；
     * 老版本 SET_SCREEN_POWER_MODE 同样是 0=OFF / 1=NORMAL，两者取值一致）。
     * 以前这里写死 2，服务端 switch 匹配不到任何分支，所以点息屏完全没反应。
     */
    fun setDisplayPower(on: Boolean) {
        if (!canControl) return
        val buffer = ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN)
        buffer.put(TYPE_SET_SCREEN_POWER.toByte())
        buffer.put(if (on) 1 else 0)
        write(buffer.array())
        displayOn = on
    }

    /** 只点亮屏幕，不解锁。 */
    fun wakeScreen() = setDisplayPower(true)

    /** 息屏：画面还在传，但手机自己的屏幕关掉。 */
    fun sleepScreen() = setDisplayPower(false)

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
        runCatching { audio?.stop() }
        audio = null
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