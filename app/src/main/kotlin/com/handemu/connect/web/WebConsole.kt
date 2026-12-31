package com.handemu.connect.web

import android.content.Context
import android.os.Build
import com.handemu.connect.DLog
import com.handemu.connect.account.DemuAccount
import com.handemu.connect.pairing.DeviceIdentity
import com.handemu.connect.privilege.PrivilegeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.util.concurrent.TimeUnit

/**
 * 网页控制台：手机端负责采集，浏览器负责显示与操作。
 *
 * 拓扑：
 *   手机 ──wss──> web.handemu.com（只配对、只转发） <──wss── 浏览器
 *
 * 一帧 = [1 字节通道][4 字节大端长度][payload]
 *   0 JSON / 1 视频 / 2 音频（预留）/ 3 控制（scrcpy 原始控制包）
 *
 * scrcpy 服务端以 tunnel_forward=true 起，自己监听抽象命名空间
 * `scrcpy_<scid>`，必须按 video → control 的顺序去连，否则它会卡在 accept。
 */
class WebConsole(
    private val context: Context,
    private val privilege: PrivilegeManager,
    private val account: DemuAccount,
) {
    data class UiState(
        val running: Boolean = false,
        val code: String = "",
        val message: String = "未开启",
        val viewers: Int = 0,
        val videoBytes: Long = 0,
        /** true = 走账号上线（网页端自动可见），false = 走 6 位配对码 */
        val accountMode: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var process: Process? = null
    @Volatile private var videoLocal: LocalSocket? = null
    @Volatile private var audioLocal: LocalSocket? = null
    @Volatile private var controlLocal: LocalSocket? = null
    @Volatile private var hasAudio = false
    @Volatile private var audioRequested = false
    @Volatile private var sessionActive = false
    private val scid = (System.nanoTime() and 0x7fffffff).toInt()

    private val identity by lazy { DeviceIdentity(context) }
    private var retryJob: Job? = null
    private var stopped = false
    private var rtc: WebRtcLink? = null

    /** 一条会话只走一条通道：rtc（P2P）或 relay（中继）。中途换通道必须重启会话。 */
    @Volatile
    private var transport = "relay"
    private var rtcOpened: CompletableDeferred<Boolean>? = null

    /**
     * 账号模式掉线后一直重试：3s 起步、逐次翻倍、封顶 60s。
     * 「登录一次就一直在」是产品前提，所以这里不设次数上限，
     * 只有用户主动下线（stop）或退出账号才会停。
     */
    private fun retryAccount() {
        if (stopped) return
        if (account.token().isBlank()) return
        if (retryJob?.isActive == true) return
        retryJob = scope.launch {
            var wait = 3_000L
            while (!stopped) {
                delay(wait)
                if (stopped) return@launch
                val token = account.token()
                if (token.isBlank()) return@launch
                _state.update { it.copy(running = true, accountMode = true, message = "连接断开，正在重连…") }
                openAccountSocket(token)
                delay(6_000)
                if (_state.value.running && socket != null) return@launch
                wait = (wait * 2).coerceAtMost(60_000L)
            }
        }
    }

    private val prefs by lazy { context.getSharedPreferences("demu_web", android.content.Context.MODE_PRIVATE) }

    /** 只有用户自己点「下线」才为 true；重启 App / 开机都不会自动恢复上线。 */
    var manualOffline: Boolean
        get() = prefs.getBoolean("manual_offline", false)
        set(value) {
            prefs.edit().putBoolean("manual_offline", value).apply()
        }

    /** 系统层面自动上线：只要登录了就连上去，没有开关、不需要用户确认。 */
    fun autoStart() {
        manualOffline = false // 老版本存过「手动下线」，这里直接清掉，避免把上线卡死
        if (account.token().isBlank()) return
        if (_state.value.running && socket != null) return
        start()
    }

    fun start() {
        stopped = false
        if (_state.value.running) return
        val token = account.token()
        if (token.isNotBlank()) {
            // 已登录：直接以账号身份上线，网页端登录同一个账号就能看到这台设备。
            _state.update {
                it.copy(running = true, code = "", accountMode = true, viewers = 0, message = "正在上线…")
            }
            openAccountSocket(token)
            return
        }
        _state.update {
            it.copy(running = true, code = "", accountMode = false, viewers = 0, message = "正在申请配对码…")
        }
        scope.launch { requestCode() }
    }

    /** 账号模式：phone 带着 token 和本机设备号上线，不需要配对码。 */
    private fun openAccountSocket(token: String) {
        fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8")
        val raw = "$BASE_WS/ws?role=device&device=${enc(identity.id)}" +
            "&name=${enc(identity.name)}&token=${enc(token)}"
        // 注意括号：replace 只作用在拼接结果上，否则只换了后半段
        val url = raw.replace("https://", "wss://").replace("http://", "ws://")
        _state.update { it.copy(message = "已上线，等待网页连接…") }
        attachSocket(url)
    }

    fun stop() {
        stopped = true
        retryJob?.cancel()
        flowPump?.cancel()
        flowPump = null
        sessionActive = false
        runCatching { socket?.close(1000, "bye") }
        socket = null
        teardown()
        _state.update { UiState(message = "已停止") }
    }

    // ---------------------------------------------------------------- 申请配对码

    private suspend fun requestCode() {
        try {
            val body = JSONObject()
                .put("name", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                .toString()
                .toRequestBody("application/json".toMediaType())
            val request = Request.Builder().url("$BASE/api/session").post(body).build()
            val text = http.newCall(request).execute().use { response: Response ->
                if (!response.isSuccessful) error("HTTP ${response.code}")
                response.body?.string().orEmpty()
            }
            val json = JSONObject(text)
            val code = json.optString("code")
            val token = json.optString("token")
            if (code.isBlank() || token.isBlank()) error("服务器没有返回配对码")
            _state.update { it.copy(code = code, message = "等待浏览器连接…") }
            openSocket(code, token)
        } catch (t: Throwable) {
            DLog.i(context, "web console code failed: ${t.message}")
            _state.update { it.copy(running = false, message = "申请配对码失败：${t.message?.take(80)}") }
        }
    }

    private fun openSocket(code: String, token: String) {
        val url = "$BASE_WS/ws?role=device&code=$code&token=$token"
        attachSocket(url)
    }

    private var pingJob: Job? = null

    /** 平时没有画面时链路上什么都不走，中间层会按空闲超时断开；每 20 秒发个心跳把连接养住。 */
    private fun startPing() {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (isActive) {
                delay(20_000)
                val ws = socket ?: continue
                runCatching { ws.send("""{"t":"ping"}""") }
            }
        }
    }

    private fun attachSocket(url: String) {
        val prepared = url.replace("https://", "wss://").replace("http://", "ws://")
        val request = Request.Builder().url(prepared).build()
        // 换新连接前先把旧连接关掉：两条连接同时在线时，服务器只认最后一条，
        // 浏览器可能还挂在旧的上面，结果就是「手机在发、网页一帧没有」。
        e2e = null
        val previous = socket
        socket = null
        if (previous != null) runCatching { previous.close(1000, "replaced") }
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // 网页不一定先打开画面，连上就把消息和记录推过去，消息页才有东西看
                scope.launch {
                    kotlinx.coroutines.delay(300)
                    runCatching { pushFlows(); pushConnLog(); startFlowPump() }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (socket !== webSocket) return
                val type = runCatching { JSONObject(text).optString("t") }.getOrDefault("")
                when (type) {
                    "ready" -> { pushFlows(); pushConnLog(); beginSession(); startFlowPump() }
                    "sig" -> onSignal(JSONObject(text))
                    "frames" -> lastAck = System.currentTimeMillis()
                    "browser-log" -> trace("网页: " + JSONObject(text).optString("msg"))
                    "stats" -> {
                        val j = JSONObject(text)
                        trace(
                            "网页收到 chunks=" + j.optInt("chunks") + " 帧=" + j.optInt("frames") +
                                " 字节=" + j.optLong("bytes") + " dc=" + j.optString("dc"),
                        )
                    }
                    "force-relay" -> {
                        trace("网页 6 秒没画面，按请求强制改走中继并重启会话")
                        transport = "relay"
                        sendJson(JSONObject().put("t", "restart"))
                        teardown()
                        sessionActive = false
                        startSession()
                    }
                    "audio-on" -> requestAudio()
                    "e2e-hello" -> startE2e()
                    "e2e-ok" -> acceptE2e(JSONObject(text))
                    "e2e-off" -> {
                        e2e = null
                        trace("浏览器关闭端到端加密，退回明文中继")
                    }
                    "send" -> onWebSend(JSONObject(text))
                    "peer-gone" -> {
                        teardown()
                        _state.update { it.copy(viewers = 0, message = "浏览器已断开，等待重新连接…") }
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                onBinary(bytes.toByteArray())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (socket !== webSocket) return
                DLog.i(context, "web console ws failed: ${t.message} / ${response?.code}")
                socket = null
                if (response?.code == 401) {
                    // token 被拒：直接退出本地登录态，回到未登录引导页，重试没有意义
                    account.logout()
                    _state.update { it.copy(running = false, message = "账号登录已失效，请重新登录") }
                    teardown()
                    return
                }
                _state.update { it.copy(running = false, message = "连接服务器失败：${t.message?.take(60)}") }
                teardown()
                // 账号模式掉线大多只是网络切换，自动再连，别让网页端看起来「设备离线」
                retryAccount()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (socket !== webSocket) return
                socket = null
                teardown()
                _state.update { UiState(message = "已停止") }
                retryAccount()
            }
        })
        startPing()
    }

    // ---------------------------------------------------------------- 起 scrcpy

    private fun startSession() {
        if (sessionActive) return
        sessionActive = true
        _state.update { it.copy(viewers = 1, message = "浏览器已接入，正在启动屏幕服务…") }
        scope.launch {
            try {
                val ready = privilege.awaitReady()
                if (!ready.ok) error("没有提权通道：${ready.output.take(80)}")
                deployServer()
                launchServer()
                connectStreams()
                trace("scrcpy 已启动，通道已连 transport=$transport 音频=$hasAudio")
                scope.launch {
                    while (sessionActive) {
                        delay(30_000)
                        if (!sessionActive) break
                        val link = rtc
                        trace(
                            "心跳 transport=$transport p2p=${link?.isOpen == true} " +
                                "管道已发=" + (link?.sentBytes ?: 0L) + "B " +
                                "丢弃=" + (link?.droppedChunks ?: 0L) + " " +
                                "总发=" + sentBytes.get() + "B 观看端=" + _state.value.viewers,
                        )
                    }
                }
                _state.update { it.copy(message = "正在传输画面") }
            } catch (t: Throwable) {
                DLog.i(context, "web console session failed: ${t.message}")
                _state.update { it.copy(message = "启动失败：${t.message?.take(90)}", viewers = 0) }
                teardown()
                sessionActive = false
            }
        }
    }

    private suspend fun deployServer() {
        val directory = "/data/local/tmp/demu"
        val path = "$directory/scrcpy-server-v$SERVER_VERSION.jar"
        val check = privilege.exec("mkdir -p '$directory' && sha256sum '$path'", 10_000)
        if (check.ok && check.output.startsWith(SERVER_SHA)) return
        _state.update { it.copy(message = "首次使用：正在部署屏幕服务…") }
        val asset = context.assets.open(ASSET_PATH).use { it.readBytes() }
        val deploy = privilege.openProcess("mkdir -p '$directory' && cat > '$path' && chmod 644 '$path'")
        val proc = deploy.process
        val stderr = ByteArrayOutputStream()
        Thread { runCatching { proc.errorStream.copyTo(stderr) } }.apply { isDaemon = true; start() }
        proc.outputStream.use { it.write(asset); it.flush() }
        if (!proc.waitFor(30, TimeUnit.SECONDS) || proc.exitValue() != 0) {
            proc.destroy()
            error("部署屏幕服务失败：${stderr.toString().take(120)}")
        }
        val verify = privilege.exec("sha256sum '$path'", 10_000)
        if (!verify.ok || !verify.output.startsWith(SERVER_SHA)) error("屏幕服务校验失败")
    }

    private suspend fun launchServer() {
        val tag = String.format("%08x", scid)
        val path = "/data/local/tmp/demu/scrcpy-server-v$SERVER_VERSION.jar"
        // 与手机端互联保持一致：KernelSU 的 uid=0 在受限域里注入会被拒，需要切 shell 域。
        val identity = privilege.exec("id", 5_000)
        var runner = ""
        if (identity.ok && identity.output.contains("uid=0") && identity.output.contains(":ksu:")) {
            val probe = privilege.exec("runcon u:r:shell:s0 id", 5_000)
            if (probe.ok && probe.output.contains("u:r:shell:s0")) runner = "runcon u:r:shell:s0 env "
        }
        // 默认不抓音频：scrcpy 抓 output 会接管手机扬声器，表现就是「手机没声了」。
        // 网页上点「开启声音」再重启一次带音频的会话。
        val audio = audioRequested && Build.VERSION.SDK_INT >= 30
        // Opus 64 kbps 足够听个响，也不至于把视频码率挤掉。
        val audioParams = if (audio)
            "audio=true audio_codec=opus audio_bit_rate=64000 audio_source=output audio_dup=true"
        else "audio=false"
        hasAudio = audio
        // 周期关键帧：和手机互联链路一致，链路中途接上或丢过包后解码器能等到关键帧出画面。
        val videoParams = "video_codec_options=i-frame-interval=1"
        val command = runner + "CLASSPATH='$path' app_process -Djava.io.tmpdir=/data/local/tmp / " +
            "com.genymobile.scrcpy.Server $SERVER_VERSION scid=$tag log_level=info " +
            "max_size=1280 video_bit_rate=3000000 max_fps=30 $videoParams $audioParams " +
            "control=true tunnel_forward=true cleanup=false power_on=true stay_awake=true " +
            "clipboard_autosync=false 2>&1"
        DLog.i(context, "web console scrcpy start scid=$tag")
        process = privilege.openProcess(command).process

        // 服务端输出必须读掉，否则缓冲区满了会把它卡死。
        val proc = process
        Thread {
            runCatching {
                proc?.inputStream?.bufferedReader()?.useLines { lines ->
                    lines.forEach { line ->
                        DLog.i(context, "web scrcpy: $line")
                        trace("scrcpy: " + line.take(160))
                    }
                }
            }
        }.apply { isDaemon = true; name = "demu-web-scrcpy-log"; start() }
    }

    private fun connectStreams() {
        // scrcpy 服务端按 video → audio → control 的顺序 accept，
        // 少连或多连一条它都会卡住，顺序错了会把音频当视频、视频当控制。
        val video = connectLocal(scid)
        videoLocal = video
        if (hasAudio) {
            val audio = runCatching { connectLocal(scid) }.getOrNull()
            audioLocal = audio
            if (audio != null) pumpAudio(audio)
            else _state.update { it.copy(message = "声音通道没接通，画面继续") }
        }
        val control = connectLocal(scid)
        controlLocal = control
        pumpVideo(video)
        pumpControl(control)
    }

    private fun connectLocal(sid: Int): LocalSocket {
        var last: Throwable? = null
        repeat(40) {
            val local = LocalSocket()
            try {
                local.connect(
                    LocalSocketAddress("scrcpy_${String.format("%08x", sid)}", LocalSocketAddress.Namespace.ABSTRACT)
                )
                return local
            } catch (t: Throwable) {
                last = t
                runCatching { local.close() }
                Thread.sleep(150)
            }
        }
        throw IllegalStateException("连不上屏幕服务：${last?.message ?: "超时"}")
    }

    private val sentBytes = java.util.concurrent.atomic.AtomicLong(0)

    private fun pumpVideo(local: LocalSocket) {
        Thread {
            var firstFrame = true
            val buffer = ByteArray(64 * 1024)
            try {
                local.inputStream.use { input ->
                    while (sessionActive) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        if (firstFrame) {
                            firstFrame = false
                            trace("收到第一块画面数据 " + count + " 字节")
                        }
                        if (!sendFrame(CH_VIDEO, buffer, count)) break
                        sentBytes.addAndGet(count.toLong())
                    }
                }
            } catch (t: Throwable) {
                DLog.i(context, "web video pump end: ${t.message}")
            } finally {
                if (sessionActive) {
                    _state.update { it.copy(message = "画面传输中断，正在重连…") }
                    teardown()
                    sessionActive = false
                }
            }
        }.apply { isDaemon = true; name = "demu-web-video"; start() }
    }

    private fun pumpAudio(local: LocalSocket) {
        Thread {
            val buffer = ByteArray(16 * 1024)
            try {
                local.inputStream.use { input ->
                    while (sessionActive) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        if (!sendFrame(CH_AUDIO, buffer, count)) break
                    }
                }
            } catch (t: Throwable) {
                DLog.i(context, "web audio pump end: ${t.message}")
            }
        }.apply { isDaemon = true; name = "demu-web-audio"; start() }
    }

    private fun pumpControl(local: LocalSocket) {
        Thread {
            try {
                local.outputStream.use { output ->
                    // 控制字节由 WebSocket 回调线程直接写，这里只保证流不被回收。
                    while (sessionActive) Thread.sleep(400)
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; name = "demu-web-control-hold"; start() }
    }

    /** 浏览器发来的控制包：原样写进 scrcpy 的控制 socket。 */
    private fun inject(bytes: ByteArray) {
        val out = controlLocal?.outputStream ?: return
        try {
            synchronized(this) {
                out.write(bytes)
                out.flush()
            }
        } catch (t: Throwable) {
            DLog.i(context, "web inject failed: ${t.message}")
        }
    }

    // ---------------------------------------------------------------- 发送

    private fun sendFrame(channel: Int, data: ByteArray, length: Int): Boolean {
        val webSocket = socket ?: return false
        val link = rtc
        val direct = transport == "rtc" && link != null && link.isOpen
        // 走中继的帧先加密；WebRTC 数据通道本身有 DTLS，不再重复加密。
        val body = if (!direct) e2e?.takeIf { it.ready }?.seal(data.copyOfRange(0, length)) else null
        val out = body ?: data.copyOfRange(0, length)
        val size = out.size
        val payload = ByteArray(5 + size)
        payload[0] = channel.toByte()
        payload[1] = ((size ushr 24) and 0xFF).toByte()
        payload[2] = ((size ushr 16) and 0xFF).toByte()
        payload[3] = ((size ushr 8) and 0xFF).toByte()
        payload[4] = (size and 0xFF).toByte()
        System.arraycopy(out, 0, payload, 5, size)
        // 本次会话选定哪条通道就只走哪条，避免两条流混在一起错位。
        // 控制帧也走同一条：P2P 通的时候再绕香港中继，触控延迟会翻倍。
        if (direct) {
            link!!.send(payload)
            return true
        }
        return webSocket.send(payload.toByteString())
    }

    private fun sendJson(json: JSONObject) {
        socket?.send(json.toString())
    }

    /** 把手机端的关键状态推给网页，再由桥接日志留痕——出问题时能直接看出卡在哪一步。 */
    private fun trace(step: String) {
        DLog.i(context, "web trace: $step")
        sendJson(JSONObject().put("t", "log").put("msg", step))
    }

    /* ================= 消息 / 互联记录 推给网页 =================
     * 网页和手机共用一套账号，但消息正文只在本机解密，所以由手机推过去：
     * 浏览器一连上先整批 200 条，之后按 id 只推新增。
     */

    private var flowPump: Job? = null
    private val sentFlows = java.util.Collections.synchronizedSet(HashSet<String>())

    private fun demuApp(): com.handemu.connect.DemuApp? =
        context.applicationContext as? com.handemu.connect.DemuApp

    private fun flowJson(m: com.handemu.connect.messages.FlowMessage): JSONObject = JSONObject()
        .put("id", m.id)
        .put("kind", m.kind.name)
        .put("title", m.title)
        .put("body", m.body)
        .put("address", m.address)
        .put("pkg", m.appPackage)
        .put("at", m.occurredAt)
        .put("own", m.own)
        .put("src", m.sourceName)
        .apply {
            if (m.icon.isNotBlank()) put("icon", m.icon)
            imageThumb(m)?.let { put("thumb", it) }
        }

    /** 图片消息在网页上要能看见，缩略图按 20 秒缓存一次，别每次都读盘 + base64。 */
    private val thumbCache = java.util.Collections.synchronizedMap(HashMap<String, String>())
    private fun imageThumb(m: com.handemu.connect.messages.FlowMessage): String? {
        if (m.kind != com.handemu.connect.messages.FlowKind.IMAGE) return null
        if (m.imagePath.isBlank()) return null
        val key = m.imagePath
        thumbCache[key]?.let { return it }
        val value = runCatching {
            val file = java.io.File(context.filesDir, m.imagePath)
            if (!file.exists() || file.length() > 900_000) return@runCatching null
            android.util.Base64.encodeToString(file.readBytes(), android.util.Base64.NO_WRAP)
        }.getOrNull() ?: return null
        if (thumbCache.size > 80) thumbCache.clear()
        thumbCache[key] = value
        return value
    }

    private fun pushFlows() {
        val app = demuApp() ?: return
        val arr = org.json.JSONArray()
        app.messageCenter.messages.value.takeLast(200).forEach { m ->
            sentFlows.add(m.id)
            arr.put(flowJson(m))
        }
        sendJson(JSONObject().put("t", "flows").put("items", arr).put("reset", true))
    }

    private fun pushConnLog() {
        val arr = org.json.JSONArray()
        com.handemu.connect.history.ConnectionLog.all().takeLast(300).forEach { e ->
            arr.put(
                JSONObject()
                    .put("at", e.at)
                    .put("peer", e.peerId)
                    .put("name", e.peerName)
                    .put("kind", e.kind.name)
                    .put("detail", e.detail),
            )
        }
        sendJson(JSONObject().put("t", "connlog").put("items", arr))
    }

    private fun startFlowPump() {
        if (flowPump?.isActive == true) return
        val app = demuApp() ?: return
        flowPump = scope.launch {
            app.messageCenter.messages.collect { list ->
                val fresh = list.filter { it.id !in sentFlows }
                if (fresh.isEmpty()) return@collect
                val arr = org.json.JSONArray()
                fresh.forEach { m ->
                    sentFlows.add(m.id)
                    arr.put(flowJson(m))
                }
                sendJson(JSONObject().put("t", "flows").put("items", arr))
            }
        }
        scope.launch {
            while (isActive) {
                delay(30_000)
                if (socket == null) continue
                pushConnLog()
            }
        }
    }

    /* ================= 端到端加密 =================
     * 中继只转发密文：画面、声音、触控都不再以明文经过香港那台服务器。
     * 握手失败或浏览器不支持时安静退回明文，画面不会断。
     */

    private var e2e: E2eChannel? = null

    private fun startE2e() {
        val channel = runCatching { E2eChannel() }.getOrNull()
        if (channel == null) {
            trace("端到端加密不可用（设备不支持 EC）")
            return
        }
        e2e = channel
        sendJson(JSONObject().put("t", "e2e-key").put("pub", channel.publicJwk()))
        trace("已发出端到端公钥")
    }

    private fun acceptE2e(json: JSONObject) {
        val channel = e2e ?: return
        val pub = json.optJSONObject("pub") ?: return
        val ok = channel.acceptPeer(pub.optString("x"), pub.optString("y"))
        if (ok) {
            trace("端到端加密已启用：中继只看到密文")
        } else {
            e2e = null
            trace("端到端协商失败，保持明文")
        }
    }

    /** 网页发来的文字/图片：用本机的账户身份转成一条普通消息发出去。 */
    private fun onWebSend(json: JSONObject) {
        val kind = json.optString("kind", "USER_TEXT")
        val app = demuApp()
        if (app == null) {
            trace("网页消息丢弃：应用上下文不可用")
            return
        }
        runCatching {
            if (kind == "IMAGE") {
                val data = json.optString("data")
                if (data.isBlank()) return@runCatching
                val bytes = android.util.Base64.decode(data, android.util.Base64.DEFAULT)
                app.messageCenter.sendImageBytes(json.optString("name", "图片"), bytes)
                trace("网页发来图片 " + bytes.size + "B")
            } else {
                val body = json.optString("body")
                if (body.isBlank()) return@runCatching
                app.messageCenter.sendText(body)
                trace("网页发来文字 " + body.length + " 字")
            }
        }.onFailure { trace("网页消息处理失败：" + it.message?.take(80)) }
    }

    // ---------------------------------------------------------------- 收包

    private fun onBinary(bytes: ByteArray) {
        var offset = 0
        while (offset + 5 <= bytes.size) {
            val channel = bytes[offset].toInt() and 0xFF
            val length = ((bytes[offset + 1].toInt() and 0xFF) shl 24) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 8) or
                (bytes[offset + 4].toInt() and 0xFF)
            if (length < 0 || offset + 5 + length > bytes.size) return
            if (channel == CH_CONTROL) {
                val body = bytes.copyOfRange(offset + 5, offset + 5 + length)
                val plain = if (e2e?.ready == true) e2e?.open(body) else body
                if (plain != null) inject(plain)
            }
            offset += 5 + length
        }
    }

    // ---------------------------------------------------------------- WebRTC

    @Volatile private var lastAck = 0L

    /**
     * 先试着把 P2P 打通（最多 4 秒），打通就全程走 P2P，打不通就全程中继。
     * 之所以不能边跑边切：视频是按 64KB 块从 scrcpy 读出来的，切换点会落在一帧中间，
     * 两边的解析器各拿到半帧，之后整条流就永久错位（表现为「视频编码 241」这种鬼值）。
     */
    private fun beginSession() {
        if (sessionActive) {
            teardown()
            sessionActive = false
        }
        scope.launch {
            val deferred = CompletableDeferred<Boolean>()
            rtcOpened = deferred
            val link = buildRtc(deferred)
            transport = "relay"
            if (link != null) {
                _state.update { it.copy(message = "正在尝试 P2P 直连…") }
                val ok = runCatching { withTimeout(4_500) { deferred.await() } }.getOrDefault(false)
                if (ok) {
                    transport = "rtc"
                    trace("P2P 已就绪，本次会话全程走 P2P")
                } else {
                    trace("P2P 没打通，本次会话走中继")
                    rtc?.close()
                    rtc = null
                }
            }
            startSession()
        }
    }

    private suspend fun <T> withTimeout(ms: Long, block: suspend () -> T): T =
        kotlinx.coroutines.withTimeout(ms) { block() }

    private fun buildRtc(ready: CompletableDeferred<Boolean>): WebRtcLink? {
        rtc?.close()
        val link = WebRtcLink(
            context = context,
            emit = { json -> sendJson(json) },
            onOpened = {
                if (!ready.isCompleted) ready.complete(true)
                lastAck = System.currentTimeMillis()
                sendJson(JSONObject().put("t", "webrtc-up").put("dcControl", 1))
                trace("P2P 数据通道已开")
            },
            onClosed = {
                DLog.i(context, "webrtc channel closed")
                if (!ready.isCompleted) ready.complete(false)
                if (transport == "rtc") {
                    // P2P 断了就整体重启一次会话，改走中继，而不是在一帧中间换道
                    trace("P2P 断开，重启会话并回退中继")
                    transport = "relay"
                    sendJson(JSONObject().put("t", "restart"))
                    teardown()
                    sessionActive = false
                    startSession()
                }
            },
        )
        // P2P 通道下来的控制帧走属性注入：WebRtcLink 里是可变字段，不是构造参数。
        link.onInbound = { bytes -> onBinary(bytes) }
        rtc = link
        runCatching { link.start() }.onFailure {
            DLog.i(context, "webrtc start failed: ${it.message}")
            if (!ready.isCompleted) ready.complete(false)
        }
        return link
    }

    private fun requestAudio() {
        if (audioRequested) return
        audioRequested = true
        _state.update { it.copy(message = "正在开启声音…") }
        scope.launch {
            teardown()
            sessionActive = false
            startSession()
        }
    }

    private fun onSignal(json: JSONObject) {
        val link = rtc ?: return
        when (json.optString("kind")) {
            "answer" -> link.onAnswer(json.optString("sdp"))
            "ice" -> runCatching { link.onRemoteCandidate(json) }
            "abort" -> {
                rtcOpened?.let { if (!it.isCompleted) it.complete(false) }
                link.close()
                rtc = null
                transport = "relay"
                _state.update { it.copy(message = "浏览器不支持 P2P，走中继") }
            }
        }
    }

    private fun teardown() {
        rtc?.close()
        rtc = null
        runCatching { videoLocal?.close() }
        runCatching { audioLocal?.close() }
        runCatching { controlLocal?.close() }
        videoLocal = null
        audioLocal = null
        controlLocal = null
        runCatching { process?.destroy() }
        process = null
        sentBytes.set(0)
    }

    companion object {
        /** 桥接服务地址：与 Caddy 上的站点保持一致。 */
        const val BASE = "https://connect.handemu.com"
        const val BASE_WS = "https://connect.handemu.com"
        const val SERVER_VERSION = "5.0.1"
        const val ASSET_PATH = "screen/scrcpy-server-v5.0.1.jar"
        const val SERVER_SHA = "6a5cd88880875eabc1d10f931893b53fcad34d6ca0f18e27c2ce4bf3bdd4c8bb"
        const val CH_JSON = 0
        const val CH_VIDEO = 1
        const val CH_AUDIO = 2
        const val CH_CONTROL = 3
    }
}