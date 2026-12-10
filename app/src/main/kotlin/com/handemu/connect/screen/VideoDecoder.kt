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
        try {
            // tunnel_forward=false 的首个 socket 会先发 1 个 dummy byte + 64 字节设备名。
            readExactly(1)
            readExactly(64) // 64 字节设备名，仅用于保持协议边界。
            val codecId = readExactly(4)
            if (codecId.contentEquals(byteArrayOf(0x68, 0x32, 0x36, 0x34)).not()) {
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
    }
}
