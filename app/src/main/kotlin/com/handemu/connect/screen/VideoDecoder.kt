package com.handemu.connect.screen

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** scrcpy 原始 H.264 流 → 硬解 Surface。只丢过期媒体，不向控制流施加背压。 */
class VideoDecoder(
    private val input: InputStream,
    private val surface: Surface,
    private val running: AtomicBoolean,
    private val onSize: (Int, Int) -> Unit,
    private val onFrame: () -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile private var codec: MediaCodec? = null

    /** 页面/前后台切换时只替换输出 Surface，不中断视频、音频和控制 socket。 */
    fun updateSurface(value: Surface) {
        runCatching { codec?.setOutputSurface(value) }
            .onFailure { if (running.get()) onError("画面输出切换失败：${it.message}") }
    }

    fun stop() {
        running.set(false)
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { input.close() }
    }

    fun run() {
        var currentWidth = 0
        var currentHeight = 0
        var codecId = ByteArray(0)
        try {
            // 首包有两种形态，取决于服务端有没有关掉 dummy byte / 设备名：
            //   A) 1 字节 dummy + 64 字节设备名 + 4 字节 codec（scrcpy 默认）
            //   B) 直接 4 字节 codec（服务端 send_dummy_byte=false send_device_meta=false）
            // 以前这里只按 A 读，B 的情况就会跳过 65 字节真实数据，
            // 读到的 codec 是一段 H.264 码流（例如 34d4da00），直接报「未提供 H.264」。
            // 现在先探 4 个字节：是 codec 就按 B，否则回退按 A，再不行就在窗口里找 "h264"。
            val first = readExactly(4)
            if (first.contentEquals(H264) || first.contentEquals(H265)) {
                codecId = first
            } else {
                // 按 A 的布局：这 4 字节属于 dummy+设备名，继续把剩下的读掉
                readExactly(61)
                val candidate = readExactly(4)
                if (candidate.contentEquals(H264) || candidate.contentEquals(H265)) {
                    codecId = candidate
                } else {
                    // 两种布局都不对：在接下来的 512 字节里找码流的起点，别再一上来就判死
                    codecId = scanForCodec(candidate)
                }
            }
            if (codecId.contentEquals(H264).not()) {
                error("对端未提供 H.264 视频（codec=${codecId.toHex()}）")
            }
            val mediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = mediaCodec
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
            // 某些厂商解码器不接受 KEY_LOW_LATENCY；不设置也是收到即送显。
            mediaCodec.configure(format, surface, null, 0)
            mediaCodec.start()
            val info = MediaCodec.BufferInfo()
            while (running.get()) {
                val header = readExactly(12)
                if (header[0].toInt() and 0x80 != 0) {
                    val width = int32(header, 4)
                    val height = int32(header, 8)
                    if (width > 0 && height > 0 && (width != currentWidth || height != currentHeight)) {
                        currentWidth = width
                        currentHeight = height
                        onSize(width, height)
                    }
                    continue
                }
                val ptsFlags = long64(header, 0)
                val length = int32(header, 8)
                if (length <= 0 || length > 16 * 1024 * 1024) error("视频帧长度异常：$length")
                val bytes = readExactly(length)
                val isConfig = ptsFlags and CONFIG_FLAG != 0L
                val isKeyFrame = ptsFlags and KEY_FLAG != 0L
                val index = mediaCodec.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    val buffer: ByteBuffer = mediaCodec.getInputBuffer(index) ?: continue
                    buffer.clear()
                    buffer.put(bytes)
                    val flags = when {
                        isConfig -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                        isKeyFrame -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                        else -> 0
                    }
                    mediaCodec.queueInputBuffer(index, 0, bytes.size, 0, flags)
                }
                // 尽快排空输出；不能因手机端暂时没 frame callback 而停止读网络。
                while (running.get()) {
                    val out = mediaCodec.dequeueOutputBuffer(info, 0)
                    when {
                        out >= 0 -> {
                            mediaCodec.releaseOutputBuffer(out, info.size > 0 && !isConfig)
                            if (info.size > 0) onFrame()
                        }
                        out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val newFormat = mediaCodec.outputFormat
                            val width = newFormat.getInteger(MediaFormat.KEY_WIDTH)
                            val height = newFormat.getInteger(MediaFormat.KEY_HEIGHT)
                            if (width != currentWidth || height != currentHeight) {
                                currentWidth = width
                                currentHeight = height
                                onSize(width, height)
                            }
                        }
                        out == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) onError(t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            codec = null
        }
    }

    /**
     * 已经读掉的前 4 字节 + 后续字节里逐位滑动，找到 "h264"/"h265" 标记。
     * 找到就返回该标记（调用方据此当 codec 用），找不到返回原始 4 字节，交给上层报错。
     */
    private fun scanForCodec(seed: ByteArray): ByteArray {
        val window = ArrayDeque<Byte>()
        seed.forEach { window.addLast(it) }
        var consumed = 0
        while (consumed < 512) {
            val next = try { input.read() } catch (t: Throwable) { -1 }
            if (next < 0) break
            window.addLast(next.toByte())
            if (window.size > 4) window.removeFirst()
            consumed++
            if (window.size == 4) {
                val candidate = window.toByteArray()
                if (candidate.contentEquals(H264) || candidate.contentEquals(H265)) return candidate
            }
        }
        return seed
    }

    private fun readExactly(length: Int): ByteArray {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(bytes, offset, length - offset)
            if (count < 0) throw EOFException("视频连接已断开")
            offset += count
        }
        return bytes
    }

    private fun int32(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 255 shl 24) or (data[offset + 1].toInt() and 255 shl 16) or
            (data[offset + 2].toInt() and 255 shl 8) or (data[offset + 3].toInt() and 255)

    private fun long64(data: ByteArray, offset: Int): Long {
        var value = 0L
        repeat(8) { value = (value shl 8) or (data[offset + it].toLong() and 255) }
        return value
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

    companion object {
        private const val CONFIG_FLAG = 1L shl 62
        private const val KEY_FLAG = 1L shl 61
        private val H264 = byteArrayOf(0x68, 0x32, 0x36, 0x34)
        private val H265 = byteArrayOf(0x68, 0x32, 0x36, 0x35)
    }
}
