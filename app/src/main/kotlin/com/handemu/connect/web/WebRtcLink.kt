package com.handemu.connect.web

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import com.handemu.connect.DLog
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/**
 * 手机 → 浏览器 的 P2P 数据通道（WebRTC DataChannel）。
 *
 * 为什么是 WebRTC：浏览器唯一能打洞的 API 就是它，iroh/QUIC 浏览器不支持。
 *
 * 这里只做一条可靠有序的数据通道，承载的就是原来走 WebSocket 的那套
 * [1B 通道][4B 长度][payload] 帧，超过 16KB 的帧切块，浏览器按帧号拼回去。
 * 上层（解包、解码、控制）完全不用改。
 *
 * 协商方式：手机做 offerer（数据通道必须由 offerer 先建），
 * 浏览器回 answer。走 trickle ICE，候选通过现有 WebSocket 信令转过去。
 */
class WebRtcLink(
    private val context: Context,
    private val emit: (JSONObject) -> Unit,
    private val onOpened: () -> Unit,
    private val onClosed: () -> Unit,
) {
    companion object {
        private const val CHUNK = 16 * 1024

        @Volatile
        private var initialized = false

        fun ensureInit(context: Context) {
            if (initialized) return
            synchronized(this) {
                if (initialized) return
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions()
                )
                initialized = true
            }
        }
    }

    private val factory: PeerConnectionFactory by lazy {
        PeerConnectionFactory.builder().createPeerConnectionFactory()
    }
    // libwebrtc 的 PeerConnection 必须在有 Looper 的线程上创建/销毁，
    // OkHttp 回调线程没有 Looper，直接在里面建会静默失败（表现为「没画面」）。
    private val thread = HandlerThread("demu-rtc").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile
    private var pc: PeerConnection? = null
    @Volatile
    private var channel: DataChannel? = null

    /** 浏览器经 P2P 通道发来的数据（含 5 字节信封）。 */
    var onInbound: ((ByteArray) -> Unit)? = null
    private val frameId = AtomicInteger(0)

    @Volatile
    var isOpen: Boolean = false
        private set

    /** 真正塞进数据通道的字节数，用来核对「手机以为发了」和「网页确实收到」是否一致。 */
    @Volatile
    var sentBytes: Long = 0L
        private set
    @Volatile
    var droppedChunks: Long = 0L
        private set

    /** 浏览器发来的 offer 直接忽略：连接永远由手机发起，省掉两条路径互相打架。 */
    fun start() {
        ensureInit(context)
        handler.post { startInternal() }
    }

    private fun startInternal() {
        closeInternal()
        val config = PeerConnection.RTCConfiguration(
            listOf(
                PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
                // P2P 打洞失败时回落到自建 TURN 中继兜底（非直连，保证连通）
                PeerConnection.IceServer.builder("turn:47.86.39.70:3478")
                    .setUsername("demu")
                    .setPassword("cb5be70fce8713eb0eede3f94cd281a8")
                    .createIceServer(),
            )
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val connection = factory.createPeerConnection(config, observer) ?: run {
            DLog.i(context, "webrtc: createPeerConnection failed")
            return
        }
        pc = connection
        val dc = connection.createDataChannel(
            "demu",
            DataChannel.Init().apply {
                ordered = true
                // 低延迟优先：视频帧丢一块会花屏一帧，但不会拖住后面
                maxRetransmits = -1
            },
        )
        bind(dc)
        connection.createOffer(
            object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription) {
                    connection.setLocalDescription(noopSdp, desc)
                    emit(JSONObject().put("t", "sig").put("kind", "offer").put("sdp", desc.description))
                    DLog.i(context, "webrtc: offer sent")
                }

                override fun onCreateFailure(error: String?) {
                    DLog.i(context, "webrtc: createOffer failed $error")
                }

                override fun onSetSuccess() = Unit
                override fun onSetFailure(error: String?) = Unit
            },
            MediaConstraints(),
        )
    }

    fun onAnswer(sdp: String) {
        handler.post {
            pc?.setRemoteDescription(noopSdp, SessionDescription(SessionDescription.Type.ANSWER, sdp))
        }
    }

    fun onRemoteCandidate(json: JSONObject) {
        val mid = json.optString("sdpMid").ifBlank { "0" }
        val index = json.optInt("sdpMLineIndex", 0)
        val line = json.optString("candidate")
        handler.post {
            pc?.addIceCandidate(IceCandidate(mid, index, line))
        }
    }

    fun send(frame: ByteArray) {
        val dc = channel ?: return
        if (!isOpen) return
        val id = frameId.incrementAndGet()
        val total = ((frame.size + CHUNK - 1) / CHUNK).coerceAtLeast(1)
        var offset = 0
        for (index in 0 until total) {
            val size = minOf(CHUNK, frame.size - offset)
            val buffer = ByteBuffer.allocate(8 + size)
            buffer.putInt(id)
            buffer.putShort(index.toShort())
            buffer.putShort(total.toShort())
            buffer.put(frame, offset, size)
            // 关键：put 之后 position 在末尾，不 flip 的话 DataChannel 拿到的是 0 字节可读，
            // 结果就是「发了 9MB、页面一帧没收到」。这个坑很隐蔽，别删这行注释。
            buffer.flip()
            val ok = dc.send(DataChannel.Buffer(buffer, true))
            if (!ok) {
                droppedChunks++
                DLog.i(context, "webrtc: send backpressure, drop frame $id")
                return
            }
            sentBytes += size
            offset += size
        }
    }

    fun close() {
        handler.post { closeInternal() }
    }

    private fun closeInternal() {
        isOpen = false
        runCatching { channel?.close() }
        runCatching { channel?.unregisterObserver() }
        channel = null
        runCatching { pc?.close() }
        runCatching { pc?.dispose() }
        pc = null
    }

    private fun bind(dc: DataChannel) {
        channel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit

            override fun onStateChange() {
                val state = dc.state()
                DLog.i(context, "webrtc: channel $state")
                if (state == DataChannel.State.OPEN) {
                    isOpen = true
                    onOpened()
                } else if (state == DataChannel.State.CLOSED) {
                    isOpen = false
                    onClosed()
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                // 浏览器从 P2P 通道下来的控制帧（触摸/按键），走这里直接注入，
                // 不用再绕一圈香港中继，触控才跟手。
                val buf = buffer.data
                val out = ByteArray(buf.remaining())
                buf.get(out)
                onInbound?.invoke(out)
            }
        })
    }

    private val noopSdp = object : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
            DLog.i(context, "webrtc: ice $state")
            if (state == PeerConnection.IceConnectionState.FAILED) {
                isOpen = false
                onClosed()
            }
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit

        override fun onIceCandidate(candidate: IceCandidate?) {
            val c = candidate ?: return
            emit(
                JSONObject()
                    .put("t", "sig")
                    .put("kind", "ice")
                    .put("candidate", c.sdp)
                    .put("sdpMid", c.sdpMid)
                    .put("sdpMLineIndex", c.sdpMLineIndex),
            )
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit
        override fun onDataChannel(dc: DataChannel?) {
            // 浏览器不会建通道；万一建了就直接用
            if (dc != null) bind(dc)
        }

        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
        override fun onTrack(transceiver: RtpTransceiver?) = Unit
    }
}