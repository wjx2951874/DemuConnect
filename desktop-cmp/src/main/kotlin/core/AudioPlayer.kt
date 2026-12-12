package core

import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avutil.AVChannelLayout
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.swresample.SwrContext
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.IntPointer
import org.bytedeco.javacpp.PointerPointer
import java.io.EOFException
import java.io.InputStream
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine
import kotlin.concurrent.thread
import org.bytedeco.ffmpeg.global.avcodec.*
import org.bytedeco.ffmpeg.global.avutil.*
import org.bytedeco.ffmpeg.global.swresample.*

/**
 * 播放被控端推来的音频。
 *
 * 协议（scrcpy 5.0.1 实测 + 官方 demuxer.c 核对）：
 *   音频流没有视频那段 1+64 前缀，开头直接是 4 字节 codec id（"opus" / "aac" / "raw"），
 *   之后每包是「12 字节头 + 数据」，头里的 pts 高位同样是 config(1<<62) / key(1<<61) 标志。
 *   codec id 为 0 或 1 表示对端主动关闭了声音（比如没授权录音）。
 *
 * 解码用 FFmpeg 的 opus/aac 解码器，再经 swresample 统一成 48kHz 双声道 16bit 交给声卡。
 */
class AudioPlayer(
    private val onStatus: (String, Boolean) -> Unit,
) {
    companion object {
        private const val CONFIG_FLAG = 1L shl 62
        private const val OUT_RATE = 48_000
        private const val OUT_CHANNELS = 2
    }

    @Volatile var muted = false
    @Volatile var running = true
        private set

    private var line: SourceDataLine? = null
    private var codecName = ""
    private var thread: Thread? = null

    /** 开始读一条音频流；读不到或解码失败都把原因报给界面，不影响画面。 */
    fun start(input: InputStream) {
        thread = thread(isDaemon = true, name = "screen-audio") {
            var ctx: AVCodecContext? = null
            var pkt: AVPacket? = null
            var frame: AVFrame? = null
            var swr: SwrContext? = null
            try {
                val codecId = readExactly(input, 4)
                val id = ((codecId[0].toInt() and 0xff) shl 24) or
                    ((codecId[1].toInt() and 0xff) shl 16) or
                    ((codecId[2].toInt() and 0xff) shl 8) or
                    (codecId[3].toInt() and 0xff)
                if (id == 0 || id == 1) {
                    onStatus("对方关闭了声音（codec=$id）", false)
                    return@thread
                }
                // codec id 是 4 字节 ASCII，但有些编码前面带 0x00（"raw" 实际是 00 72 61 77），
                // 所以按数值比对，不要直接当字符串等值判断（之前就是这么漏掉 raw 的）。
                codecName = String(codecId, Charsets.US_ASCII).trim()
                val avCodecId = when (id) {
                    0x6f707573 -> AV_CODEC_ID_OPUS   // "opus"
                    0x00616163, 0x61616300 -> AV_CODEC_ID_AAC
                    0x00726177, 0x72617700 -> AV_CODEC_ID_PCM_S16LE // "raw"：对端直推 PCM
                    else -> {
                        onStatus("未知音频编码 ${codecId.joinToString("") { "%02x".format(it) }}", false)
                        return@thread
                    }
                }
                // 裸 PCM 不需要解码器：对端就是 48kHz 双声道 16bit，和声卡格式一致，
                // 直接剥掉包头写进去，省一次解码也避免 pcm 解码器初始化挑参数。
                if (avCodecId == AV_CODEC_ID_PCM_S16LE) {
                    while (running) {
                        val header = readExactly(input, 12)
                        val size = ((header[8].toInt() and 0xff) shl 24) or
                            ((header[9].toInt() and 0xff) shl 16) or
                            ((header[10].toInt() and 0xff) shl 8) or
                            (header[11].toInt() and 0xff)
                        if (size == 0) continue
                        if (size < 0 || size > 1 shl 20) break
                        val payload = readExactly(input, size)
                        if (!muted) writePcm(payload)
                    }
                    onStatus("对方结束了声音传输", false)
                    return@thread
                }

                val dec = avcodec_find_decoder(avCodecId) ?: run {
                    onStatus("系统没有 $codecName 解码器", false)
                    return@thread
                }
                val c = avcodec_alloc_context3(dec)
                if (avcodec_open2(c, dec, null as org.bytedeco.ffmpeg.avutil.AVDictionary?) < 0) {
                    onStatus("音频解码器初始化失败", false)
                    return@thread
                }
                ctx = c
                val p = av_packet_alloc()
                val f = av_frame_alloc()
                pkt = p
                frame = f

                var samplesPlayed = 0L
                while (running) {
                    val header = readExactly(input, 12)
                    val pts = ((header[0].toLong() and 0xff) shl 56) or
                        ((header[1].toLong() and 0xff) shl 48) or
                        ((header[2].toLong() and 0xff) shl 40) or
                        ((header[3].toLong() and 0xff) shl 32) or
                        ((header[4].toLong() and 0xff) shl 24) or
                        ((header[5].toLong() and 0xff) shl 16) or
                        ((header[6].toLong() and 0xff) shl 8) or
                        (header[7].toLong() and 0xff)
                    val size = ((header[8].toInt() and 0xff) shl 24) or
                        ((header[9].toInt() and 0xff) shl 16) or
                        ((header[10].toInt() and 0xff) shl 8) or
                        (header[11].toInt() and 0xff)
                    if (size == 0) continue
                    if (size < 0 || size > 1 shl 20) {
                        onStatus("音频包长度异常：$size", false)
                        break
                    }
                    val payload = readExactly(input, size)

                    // config 包（Opus 头）先喂给解码器再跳过，不能直接丢
                    av_new_packet(p, size)
                    p.data().put(payload, 0, size)
                    avcodec_send_packet(c, p)
                    av_packet_unref(p)

                    while (avcodec_receive_frame(c, f) == 0) {
                        val inSamples = f.nb_samples()
                        if (swr == null) {
                            // 第一帧才知道对端真实格式，按它建转换器（统一成 48k 双声道 s16）
                            val outLayout = AVChannelLayout()
                            av_channel_layout_default(outLayout, OUT_CHANNELS)
                            val s = swr_alloc()
                            swr_alloc_set_opts2(
                                s, outLayout, AV_SAMPLE_FMT_S16, OUT_RATE,
                                f.ch_layout(), f.format(), f.sample_rate(),
                                0, null as org.bytedeco.javacpp.Pointer?,
                            )
                            swr_init(s)
                            swr = s
                        }
                        val s = swr ?: break
                        val outSamples = swr_get_out_samples(s, inSamples)
                        if (outSamples <= 0) {
                            av_frame_unref(f)
                            continue
                        }
                        val bytesPerSample = OUT_CHANNELS * 2
                        val dst = BytePointer(av_malloc(outSamples.toLong() * bytesPerSample))
                        val dstArr = PointerPointer<BytePointer>(1L)
                        dstArr.put(dst)
                        @Suppress("UNCHECKED_CAST")
                        val converted = swr_convert(
                            s,
                            dstArr as PointerPointer<org.bytedeco.javacpp.Pointer>,
                            outSamples,
                            f.data() as PointerPointer<org.bytedeco.javacpp.Pointer>,
                            inSamples,
                        )
                        if (converted > 0) {
                            val byteCount = converted * bytesPerSample
                            val pcm = ByteArray(byteCount)
                            dst.position(0).capacity(byteCount.toLong()).get(pcm)
                            if (!muted) writePcm(pcm)
                            samplesPlayed += converted
                        }
                        av_free(dst)
                        av_frame_unref(f)
                    }
                    if (samplesPlayed > 0 && System.getenv("DEMU_AUDIO_TRACE") != null) {
                        // 只有显式开 trace 才打，避免刷屏
                        if (samplesPlayed % (OUT_RATE * 5) < 1200) {
                            onStatus("声音已接通（$codecName，累计 ${samplesPlayed / OUT_RATE}s）", false)
                        }
                    }
                }
            } catch (_: EOFException) {
                if (running) onStatus("对方结束了声音传输", false)
            } catch (t: Throwable) {
                if (running) onStatus("声音中断：${t.message}", false)
            } finally {
                runCatching { frame?.let { av_frame_free(it) } }
                runCatching { pkt?.let { av_packet_free(it) } }
                runCatching { ctx?.let { avcodec_free_context(it) } }
                runCatching { swr?.let { swr_free(it) } }
                runCatching { line?.stop() }
                runCatching { line?.close() }
                line = null
            }
        }
    }

    /** 懒加载声卡：没有音频设备（比如服务器）时静默降级，不影响画面。 */
    private fun writePcm(pcm: ByteArray) {
        var l = line
        if (l == null) {
            val format = AudioFormat(OUT_RATE.toFloat(), 16, OUT_CHANNELS, true, false)
            val info = DataLine.Info(SourceDataLine::class.java, format)
            if (!AudioSystem.isLineSupported(info)) {
                if (line == null) onStatus("这台机器没有可用音频输出，声音已跳过", false)
                line = null
                // 用一条哨兵阻止反复报警
                line = null
                muted = true
                return
            }
            l = AudioSystem.getLine(info) as SourceDataLine
            l.open(format, OUT_RATE * 4)
            l.start()
            line = l
            onStatus("声音已接通（$codecName）", false)
        }
        l.write(pcm, 0, pcm.size)
    }

    fun stop() {
        running = false
        runCatching { line?.flush() }
        runCatching { line?.stop() }
        runCatching { line?.close() }
        line = null
    }

    private fun readExactly(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var read = 0
        while (read < n) {
            val r = input.read(buf, read, n - read)
            if (r < 0) throw EOFException()
            read += r
        }
        return buf
    }
}
