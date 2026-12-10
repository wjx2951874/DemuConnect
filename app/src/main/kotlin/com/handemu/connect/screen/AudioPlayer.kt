package com.handemu.connect.screen

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import java.io.EOFException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/** scrcpy raw 音频流是 48kHz / 双声道 / PCM S16LE，直接送 AudioTrack。 */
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
            // raw = PCM 直通；opu = Opus，体积只有 PCM 的 1/20，中继链路上必须用它，
            // 否则 1.5 Mbps 的 PCM 会把视频码率挤没，表现为声音断续 + 画面马赛克。
            val isOpus = codecId.contentEquals(byteArrayOf(0, 0x6f, 0x70, 0x75))
            if (!isOpus && !codecId.contentEquals(byteArrayOf(0, 0x72, 0x61, 0x77))) {
                error("这台设备不支持该音频流格式")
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
                while (running.get()) {
                    val header = readExactly(12)
                    val length = int32(header, 8)
                    if (length <= 0 || length > 2 * 1024 * 1024) error("音频包长度异常")
                    var remaining = length
                    while (remaining > 0) {
                        val buffer = ByteArray(remaining.coerceAtMost(16 * 1024))
                        val read = input.read(buffer)
                        if (read < 0) throw EOFException("音频连接已断开")
                        if (read > 0) {
                            audioTrack.write(buffer, 0, read)
                            remaining -= read
                        }
                    }
                }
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

    /** Opus：每个包 12 字节头（pts + 长度），送系统解码器转 PCM 再喂 AudioTrack。 */
    private fun decodeOpus(track: AudioTrack) {
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, 2)
        codec.configure(format, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        try {
            while (running.get()) {
                val header = readExactly(12)
                val pts = ((header[0].toLong() and 0xFF) shl 56) or
                    ((header[1].toLong() and 0xFF) shl 48) or
                    ((header[2].toLong() and 0xFF) shl 40) or
                    ((header[3].toLong() and 0xFF) shl 32) or
                    ((header[4].toLong() and 0xFF) shl 24) or
                    ((header[5].toLong() and 0xFF) shl 16) or
                    ((header[6].toLong() and 0xFF) shl 8) or
                    (header[7].toLong() and 0xFF)
                val length = int32(header, 8)
                if (length <= 0 || length > 512 * 1024) error("音频包长度异常")
                val payload = readExactly(length)

                drainOpus(codec, info, track, 0)
                var inputIndex = codec.dequeueInputBuffer(10_000)
                if (inputIndex < 0) {
                    // 解码器一时腾不出输入槽，先把已解出的声音放出去，再试一次
                    drainOpus(codec, info, track, 10_000)
                    inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex < 0) continue
                }
                val buffer = codec.getInputBuffer(inputIndex) ?: continue
                buffer.clear()
                buffer.put(payload)
                codec.queueInputBuffer(inputIndex, 0, payload.size, pts / 1_000, 0)
                drainOpus(codec, info, track, 0)
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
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

    private fun int32(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 255 shl 24) or (data[offset + 1].toInt() and 255 shl 16) or
            (data[offset + 2].toInt() and 255 shl 8) or (data[offset + 3].toInt() and 255)
}
