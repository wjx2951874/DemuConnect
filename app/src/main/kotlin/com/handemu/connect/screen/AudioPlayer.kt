package com.handemu.connect.screen

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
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
            if (!codecId.contentEquals(byteArrayOf(0, 0x72, 0x61, 0x77))) {
                error("这台设备不支持原始音频流")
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
        } catch (t: Throwable) {
            if (running.get()) onError(t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { track?.stop() }
            runCatching { track?.release() }
            track = null
            available = false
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
