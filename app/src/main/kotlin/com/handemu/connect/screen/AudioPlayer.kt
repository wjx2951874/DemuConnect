package com.handemu.connect.screen

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * scrcpy 音频流接收端。
 *
 * 流格式（v5.0.1 实测反编译确认，不可凭记忆改）：
 *   1. 开头 4 字节 = codec id，按大端 int 写：
 *      opus -> 0x6f 70 75 73 ("opus")   raw -> 0x00 72 61 77 ("\0raw")
 *   2. 之后每个包 12 字节头：8 字节 pts + 4 字节长度。
 *      pts 的高两位是标志位：bit62 = 配置包，bit61 = 关键帧，低 62 位才是时间戳（微秒）。
 *   3. opus 的第一个包是配置包（OpusHead），必须作为 csd-0 交给解码器，不能当音频帧解。
 */
class AudioPlayer(
    private val input: InputStream,
    private val running: AtomicBoolean,
    private val onReady: () -> Unit,
    private val onError: (String) -> Unit,
) {
    private var track: AudioTrack? = null
    @Volatile var available: Boolean = false
        private set

    @Volatile var muted: Boolean = false
        set(value) {
            field = value
            runCatching { track?.setVolume(if (value) 0f else 1f) }
        }

    fun stop() {
        running.set(false)
        runCatching { track?.stop() }
        runCatching { track?.release() }
        track = null
        available = false
        runCatching { input.close() }
    }

    fun run() {
        try {
            val codecId = readExactly(4)
            val isOpus = codecId.contentEquals(OPUS_ID)
            val isRaw = codecId.contentEquals(RAW_ID)
            if (!isOpus && !isRaw) {
                error("这台设备不支持该音频流格式 (" + codecId.joinToString("") { "%02x".format(it) } + ")")
            }
            val minBuffer = AudioTrack.getMinBufferSize(
                48_000,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(4096)
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(48_000)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            val audioTrack = AudioTrack(
                attributes, format, minBuffer * 2,
                AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
            if (audioTrack.state != AudioTrack.STATE_INITIALIZED) error("音频播放器初始化失败")
            track = audioTrack
            audioTrack.play()
            if (muted) audioTrack.setVolume(0f)
            available = true
            onReady()
            if (isOpus) {
                decodeOpus(audioTrack)
            } else {
                playRaw(audioTrack)
            }
        } catch (t: Throwable) {
            if (running.get()) onError(t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { track?.stop() }
            runCatching { track?.release() }
            track = null
            available = false
        }
    }

    private class Frame(val ptsUs: Long, val config: Boolean, val payload: ByteArray)

    /** 读一个完整的包，解开 12 字节头里的 pts 与标志位。 */
    private fun readFrame(): Frame {
        val header = readExactly(12)
        val flags = readLong(header, 0)
        val config = (flags ushr 62) and 1L == 1L
        val ptsUs = flags and PTS_MASK
        val length = int32(header, 8)
        if (length <= 0 || length > 2 * 1024 * 1024) error("音频包长度异常: $length")
        return Frame(ptsUs, config, readExactly(length))
    }

    /** Opus：首包是 OpusHead 配置（csd-0），其后每包是一帧 opus 数据。 */
    private fun decodeOpus(track: AudioTrack) {
        var codec: MediaCodec? = null
        val info = MediaCodec.BufferInfo()
        try {
            while (running.get()) {
                val frame = readFrame()
                if (frame.config) {
                    runCatching { codec?.stop() }
                    runCatching { codec?.release() }
                    codec = startOpusDecoder(frame.payload)
                    continue
                }
                val active = codec ?: continue
                drainOpus(active, info, track, 0)
                var inputIndex = active.dequeueInputBuffer(10_000)
                if (inputIndex < 0) {
                    // 解码器一时腾不出输入槽，先把已解出的声音放出去，再试一次
                    drainOpus(active, info, track, 10_000)
                    inputIndex = active.dequeueInputBuffer(10_000)
                    if (inputIndex < 0) continue
                }
                val buffer = active.getInputBuffer(inputIndex) ?: continue
                buffer.clear()
                buffer.put(frame.payload)
                active.queueInputBuffer(inputIndex, 0, frame.payload.size, frame.ptsUs, 0)
                drainOpus(active, info, track, 0)
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    /** 用 OpusHead 做 csd-0；个别机型不认 csd，退回只声明采样率和声道。 */
    private fun startOpusDecoder(csd: ByteArray): MediaCodec {
        val type = MediaFormat.MIMETYPE_AUDIO_OPUS
        return try {
            val withCsd = MediaFormat.createAudioFormat(type, 48_000, 2).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            }
            MediaCodec.createDecoderByType(type).also {
                it.configure(withCsd, null, null, 0)
                it.start()
            }
        } catch (t: Throwable) {
            val plain = MediaFormat.createAudioFormat(type, 48_000, 2)
            MediaCodec.createDecoderByType(type).also {
                it.configure(plain, null, null, 0)
                it.start()
            }
        }
    }

    /** raw：PCM 直通，直接丢给 AudioTrack。 */
    private fun playRaw(track: AudioTrack) {
        while (running.get()) {
            val frame = readFrame()
            if (frame.config) continue
            var offset = 0
            while (offset < frame.payload.size) {
                val written = track.write(frame.payload, offset, frame.payload.size - offset)
                if (written <= 0) break
                offset += written
            }
        }
    }

    private fun drainOpus(
        codec: MediaCodec,
        info: MediaCodec.BufferInfo,
        track: AudioTrack,
        timeoutUs: Long,
    ) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, timeoutUs)
            when {
                index >= 0 -> {
                    val pcm = codec.getOutputBuffer(index)
                    if (pcm != null && info.size > 0) {
                        pcm.position(info.offset)
                        pcm.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        pcm.get(bytes)
                        track.write(bytes, 0, bytes.size)
                    }
                    codec.releaseOutputBuffer(index, false)
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                else -> return
            }
        }
    }

    private fun readExactly(length: Int): ByteArray {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(bytes, offset, length - offset)
            if (count < 0) throw EOFException("音频连接已断开")
            offset += count
        }
        return bytes
    }

    private fun readLong(data: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return value
    }

    private fun int32(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 255 shl 24) or (data[offset + 1].toInt() and 255 shl 16) or
            (data[offset + 2].toInt() and 255 shl 8) or (data[offset + 3].toInt() and 255)

    private companion object {
        val OPUS_ID = byteArrayOf(0x6f, 0x70, 0x75, 0x73)
        val RAW_ID = byteArrayOf(0x00, 0x72, 0x61, 0x77)

        /** pts 的低 62 位，高两位是 config / key 标志。 */
        const val PTS_MASK = 0x3FFFFFFFFFFFFFFFL
    }
}
