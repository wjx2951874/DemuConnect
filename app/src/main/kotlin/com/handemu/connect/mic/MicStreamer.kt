package com.handemu.connect.mic

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.handemu.connect.DLog
import com.handemu.connect.pairing.PairingManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

data class MicStreamState(
    val running: Boolean = false,
    val peerId: String = "",
    val peerName: String = "",
    val bytes: Long = 0,
    val error: String = "",
)

/**
 * 把本机麦克风推给对端。
 *
 * 16 kHz / 单声道 / PCM16：语音够用，一秒 32 KB，走中继也不至于把带宽吃满。
 * 刻意不编码——这条流最后要喂进被控端的音频输入，中间多一层 Opus 编解码
 * 只多出延迟和故障点，而 PCM 是任何采样率都能重采样的原始数据。
 */
class MicStreamer(
    private val context: Context,
    private val pairing: PairingManager,
) {
    companion object {
        const val RATE = 16_000
        const val CHANNELS = 1
        const val FRAME_MS = 20
        const val FRAME_BYTES = RATE * 2 * FRAME_MS / 1000
        const val HANDSHAKE_TYPE = "MIC_STREAM"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(MicStreamState())
    val state: StateFlow<MicStreamState> = _state.asStateFlow()

    private var job: Job? = null
    private var record: AudioRecord? = null

    fun start(peerId: String, peerName: String): String? {
        if (job != null) return "已经在推流了"
        val granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return "没有麦克风权限"
        job = scope.launch { run(peerId, peerName) }
        return null
    }

    fun stop() {
        job?.cancel()
        job = null
        runCatching { record?.stop() }
        runCatching { record?.release() }
        record = null
        _state.value = _state.value.copy(running = false, error = "")
    }

    private suspend fun run(peerId: String, peerName: String) {
        var output: java.io.OutputStream? = null
        try {
            val minBuffer = AudioRecord.getMinBufferSize(
                RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufferSize = maxOf(minBuffer, FRAME_BYTES * 8)
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                _state.value = _state.value.copy(running = false, error = "麦克风打开失败")
                return
            }
            record = recorder

            // 复用配对层的数据通道：局域网/直连/UDP 隧道/中继由它自己选，这里只管发字节。
            val socket = pairing.openDataStream(
                peerId,
                JSONObject()
                    .put("type", HANDSHAKE_TYPE)
                    .put("rate", RATE)
                    .put("channels", CHANNELS)
                    .put("format", "pcm16")
                    .put("frameMs", FRAME_MS),
            )
            output = socket.getOutputStream()
            recorder.startRecording()
            _state.value = MicStreamState(running = true, peerId = peerId, peerName = peerName)
            DLog.i(context, "mic stream start peer=$peerName")

            val buffer = ByteArray(FRAME_BYTES)
            var total = 0L
            while (scope.isActive && job?.isActive != false) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read <= 0) continue
                output.write(buffer, 0, read)
                output.flush()
                total += read
                if (total % (FRAME_BYTES * 25) == 0L) {
                    _state.value = _state.value.copy(bytes = total)
                }
            }
        } catch (error: Exception) {
            _state.value = _state.value.copy(running = false, error = error.message ?: "推流中断")
            DLog.i(context, "mic stream failed: ${error.message}")
        } finally {
            runCatching { output?.close() }
            runCatching { record?.stop() }
            runCatching { record?.release() }
            record = null
            if (_state.value.running) _state.value = _state.value.copy(running = false)
            job = null
        }
    }
}
