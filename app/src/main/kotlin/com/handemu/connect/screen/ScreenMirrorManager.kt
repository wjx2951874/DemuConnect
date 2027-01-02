package com.handemu.connect.screen

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.view.Surface
import com.handemu.connect.DLog
import com.handemu.connect.pairing.LinkMode
import com.handemu.connect.pairing.PairingManager
import com.handemu.connect.pairing.PeerPermission
import com.handemu.connect.privilege.PrivilegeChannel
import com.handemu.connect.privilege.PrivilegedProcess
import com.handemu.connect.privilege.PrivilegeManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class ScreenUiState(
    val peerId: String = "",
    val deviceName: String = "",
    val preparing: Boolean = false,
    val connected: Boolean = false,
    val width: Int = 1080,
    val height: Int = 2400,
    val message: String = "",
    val error: String = "",
    val audioEnabled: Boolean = true,
    /** 对端是否允许本机注入触摸：false 时界面只显示画面，不再把手势发出去。 */
    val canControl: Boolean = true,
    val sharingPeerId: String = "",
    val sharingMessage: String = "",
    /** 本机是否真的有一条共享会话在跑。和 sharingPeerId 分开记：
     *  peerId 有时会被清掉（对端重连、状态刷新），但 scrcpy 进程还活着，
     *  首页一旦只信 peerId 就会出现「还在共享却没有停止按钮」。 */
    val sharingActive: Boolean = false,
)

/**
 * 双端屏幕互联。scrcpy 只负责采集/注入；Demu 自己的配对连接负责信令，
 * 三条裸 TCP 分别承载视频、PCM 音频和控制。所有连接与会话绑定，任一断开即整体清理。
 */
class ScreenMirrorManager(
    private val context: Context,
    private val pairing: PairingManager,
    private val privilege: PrivilegeManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(ScreenUiState())
    val state = _state.asStateFlow()

    @Volatile private var viewer: ViewerSession? = null
    @Volatile private var source: SourceSession? = null

    /** 本机刚主动停止的那台设备：下一次屏幕请求先挡一次，避免对方自动重连回来。 */
    private val justStopped = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>(),
    )
    private val generation = AtomicLong(0)
    private val surface = java.util.concurrent.atomic.AtomicReference<Surface?>()

    init {
        pairing.addLinkMessageHandler { peerId, message -> onMessage(peerId, message) }
        // 本机关掉某台设备的权限：正在进行的共享/控制当场中断，不等下一次操作失败。
        pairing.addLocalGrantsListener { peerId, grants ->
            if (!grants.contains(PeerPermission.Mirror)) {
                source?.takeIf { it.peerId == peerId }?.let {
                    closeSource(it, "已关闭该设备的屏幕共享权限", notify = true)
                }
            }
            if (!grants.contains(PeerPermission.Control)) {
                source?.takeIf { it.peerId == peerId }?.let { session ->
                    // 恒定拓扑：控制流不拆，服务端继续接住它但一个字都不再注入。
                    // 拆流会让对端的流数量和 scrcpy 服务端预期不一致，先前的黑屏就是这么来的。
                    session.pending.remove("control")
                    if (session.inputPermissionReported) {
                        pairing.sendToPeer(
                            peerId,
                            JSONObject().put("type", "SCREEN_NOTICE").put("id", session.id)
                                .put("message", "对端已关闭远程控制，请改用「仅观看」"),
                        )
                    }
                }
            }
        }
        // 对方在我们正看屏幕的时候关掉「远程控制」：立刻停手，别让用户以为点了没反应。
        pairing.addPeerGrantsListener { peerId, grants ->
            val current = viewer ?: return@addPeerGrantsListener
            if (current.peerId != peerId) return@addPeerGrantsListener
            if (!grants.contains(PeerPermission.Mirror)) {
                failViewer(current.generation, "对方已关闭屏幕共享")
                return@addPeerGrantsListener
            }
            if (grants.contains(PeerPermission.Control)) return@addPeerGrantsListener
            if (!current.allowControl) return@addPeerGrantsListener
            // 只停控制，不拆会话：画面继续看，控制通道留着空转即可。
            current.allowControl = false
            current.control = null
            _state.update { it.copy(canControl = false, message = "对方已关闭远程控制，当前仅可观看") }
            DLog.i(context, "control revoked peer=$peerId")
        }
        pairing.addLinkDisconnectedListener { peerId ->
            source?.takeIf { it.peerId == peerId }?.let { closeSource(it, "设备连接已断开，共享已停止") }
            viewer?.takeIf { it.peerId == peerId }?.let { resumeViewer(it.peerId, _state.value.deviceName, it.generation) }
        }
        // 有设备重新连上本机时，把属于它（或已经没救）的旧共享会话自动收掉，
        // 否则残留会话会一直拦住新的共享请求。
        pairing.addLinkConnectedListener { peerId ->
            val current = source ?: return@addLinkConnectedListener
            if (current.peerId != peerId && isSourceAlive(current)) return@addLinkConnectedListener
            if (!isSourceAlive(current) || current.sockets.none { !it.isClosed }) {
                DLog.i(context, "auto close stale share on link connect peer=$peerId")
                // 对方刚重连上来，马上会重新请求，这里只需要清干净，不必再推一句停止。
                closeSource(current, "设备重新连接，旧共享已结束", notify = false)
            }
        }
        // 兜底：链路已经不在了就别让 source 一直挂着等别人来撞。
        scope.launch {
            while (true) {
                delay(5_000)
                val current = source ?: continue
                if (pairing.linkModeOf(current.peerId) == null) {
                    closeSource(current, "设备连接已断开，共享已停止", notify = false)
                    DLog.i(context, "source watchdog: link gone peer=${current.peerId}")
                }
            }
        }
        // 链路从中继升级到局域网 / P2P 时，旧的数据 socket 还挂在旧路径上，
        // 不重新协商就一直是“徽标写着局域网、画面还是绕道”的状态。
        pairing.addLinkModeListener { peerId, mode ->
            val current = viewer ?: return@addLinkModeListener
            if (current.peerId != peerId) return@addLinkModeListener
            if (mode != LinkMode.Lan && mode != LinkMode.P2p) return@addLinkModeListener
            // 每条会话只升一次链路。以前模式在 局域网/中继 之间抖一次就重连一次，
            // 反复重连会把对端的采集会话反复重建，看到的就是「旧共享已失效」一直弹。
            if (upgradedGeneration == current.generation) return@addLinkModeListener
            upgradedGeneration = current.generation
            scope.launch { reconnectViewer(peerId, _state.value.deviceName) }
        }
        pairing.addDataConnectionHandler { socket, handshake ->
            if (handshake.optString("type") == "SCREEN_DATA_CONNECT") {
                handleStream(socket, handshake)
                true
            } else false
        }
    }

    private val pendingTap = java.util.concurrent.atomic.AtomicReference<Pair<Float, Float>?>(null)

    /** 已经因链路升级重连过的会话代号，防止模式抖动时反复重连。 */
    @Volatile private var upgradedGeneration: Long = -1L

    fun openViewer(peerId: String, name: String) {
        if (viewer?.peerId == peerId && _state.value.error.isBlank()) return
        com.handemu.connect.history.ConnectionLog.add(
            peerId,
            name,
            com.handemu.connect.history.ConnectionLog.Kind.Screen,
            "开始查看对方屏幕",
        )
        stopViewer(notify = true, keepState = false)
        val id = UUID.randomUUID().toString()
        val gen = generation.incrementAndGet()
        val session = ViewerSession(id, peerId, gen)
        viewer = session
        _state.value = ScreenUiState(
            peerId = peerId,
            deviceName = name,
            preparing = true,
            message = "正在请求对方共享屏幕…",
        )
        scope.launch {
            // 首次进入时链路可能还在恢复，先等连接再发请求，避免误报“对方不在线”。
            val linked = pairing.awaitLink(peerId)
            if (viewer !== session || generation.get() != gen) return@launch
            if (!linked) {
                failViewer(gen, "对方不在线，无法发起屏幕控制")
                return@launch
            }
            val sent = pairing.sendToPeer(peerId, JSONObject()
                .put("type", "SCREEN_OFFER").put("id", id).put("version", SERVER_VERSION)
                .put("audio", true))
            if (!sent && viewer === session) {
                failViewer(gen, "对方不在线，无法发起屏幕控制")
            }
        }
    }

    /**
     * 网络切换（关 Wi-Fi、切 4G）时旧的三条裸 TCP 必然失效。
     * 这里不退出控制页：保留页面、等链路恢复后自动重新接管画面，
     * 用户看到的是“网络切换，正在恢复”而不是“连接已断开”。
     */
    private fun resumeViewer(peerId: String, name: String, gen: Long) {
        if (generation.get() != gen) return
        _state.update {
            it.copy(connected = false, error = "", message = "网络切换，正在切到中继恢复…")
        }
        scope.launch {
            var linked = false
            repeat(40) { round ->
                if (generation.get() != gen) return@launch
                if (pairing.awaitLink(peerId, 1_000)) {
                    linked = true
                    return@repeat
                }
                if (round == 0) {
                    _state.update { it.copy(message = "正在通过中继重新连接…") }
                }
            }
            if (generation.get() != gen) return@launch
            if (!linked) {
                failViewer(gen, "网络切换后无法恢复连接，请重新进入")
                return@launch
            }
            // 链路回来了，但旧 socket 已死：重新协商一次采集会话，画面几秒内接上。
            stopViewer(notify = true, keepState = true)
            _state.value = _state.value.copy(
                peerId = peerId,
                deviceName = name,
                preparing = true,
                connected = false,
                error = "",
                message = "链路已恢复，正在重新接管画面…",
            )
            openViewer(peerId, name)
        }
    }

    fun reconnectViewer(peerId: String, name: String, notifyPeer: Boolean = true) {
        // 普通 openViewer 会复用当前会话；显式重连必须先废止旧 generation 和全部 socket。
        // notifyPeer=false 用于「静音/降级后原地换一条链路」：别让对方弹一句「对方已结束观看」。
        stopViewer(notify = notifyPeer, keepState = false)
        openViewer(peerId, name)
    }

    fun attachSurface(value: Surface?) {
        val previous = surface.getAndSet(value)
        if (value != null) viewer?.video?.updateSurface(value)
        if (previous != null && previous !== value) runCatching { previous.release() }
        synchronized(surface) { (surface as Object).notifyAll() }
        // 从后台返回会重建 TextureView；已有会话断掉时自动重新发起一次，不需要手动重进设备。
        if (value != null && viewer == null && _state.value.error.isNotBlank() && _state.value.peerId.isNotBlank()) {
            val current = _state.value
            scope.launch { openViewer(current.peerId, current.deviceName) }
        }
    }

    fun stopViewer(notify: Boolean = true, keepState: Boolean = false) {
        val old = viewer ?: return
        viewer = null
        generation.incrementAndGet()
        old.close()
        if (notify) pairing.sendToPeer(old.peerId, JSONObject().put("type", "SCREEN_STOP").put("id", old.id))
        if (!keepState) _state.value = ScreenUiState()
    }

    fun sendTouch(action: Int, x: Float, y: Float, pointerId: Long = -2L) {
        val session = viewer ?: return
        val width = _state.value.width
        val height = _state.value.height
        val control = session.control
        if (control == null) {
            // 控制通道还没接通（刚进页面、刚重连），正常的 DOWN/UP 全都会丢。
            // 抬手时如果通道已经通了就补一对 DOWN/UP，否则用系统注入补一次点击。
            if (action == 0) {
                pendingTap.set(x.toFloat() to y.toFloat())
            } else if (action == 1) {
                val pending = pendingTap.getAndSet(null)
                if (pending != null) {
                    val late = session.control
                    if (late != null) {
                        late.touch(0, pending.first, pending.second, width, height, pointerId)
                        late.touch(1, x, y, width, height, pointerId)
                    }
                    // 注意：这里以前会走 fallbackTap 用 privilege 执行 `input tap`，
                    // 但那是在**本机**（观看端）上注入，等于点自己的屏幕，跟远端毫无关系。
                    // 控制通道没通就只能不发，宁可不响应也不能乱点自己。
                }
            }
            return
        }
        control.touch(action, x, y, width, height, pointerId)
        if (action == 0) pendingTap.set(null)
    }

    /** 方向自检：先用系统注入做一次右→左、一次左→右，用来区分“映射反了”还是“注入被系统改写”。 */
    fun swipeTest() {
        scope.launch {
            _state.update { it.copy(message = "正在注入测试滑动…") }
            val size = deviceSize()
            if (size == null) {
                _state.update { it.copy(message = "方向自检失败：读不到屏幕尺寸") }
                return@launch
            }
            val y = size.second / 2
            val left = 120
            val right = size.first - 120
            val command = "input swipe $right $y $left $y 320; sleep 0.8; input swipe $left $y $right $y 320"
            val result = privilege.exec(command, 15_000)
            DLog.i(context, "swipe test ok=${result.ok} out=${result.output.take(80)}")
            _state.update {
                it.copy(
                    message = if (result.ok) {
                        "测试滑动已注入：先右→左，停顿后再左→右"
                    } else {
                        "方向自检失败：${result.output.take(60)}"
                    },
                )
            }
        }
    }

    private var cachedDeviceSize: Pair<Int, Int>? = null

    private suspend fun deviceSize(): Pair<Int, Int>? {
        cachedDeviceSize?.let { return it }
        val output = privilege.exec("wm size", 6_000).output
        val matches = Regex("(\\d{3,5})x(\\d{3,5})").findAll(output).toList()
        val last = matches.lastOrNull() ?: return null
        val width = last.groupValues[1].toIntOrNull() ?: return null
        val height = last.groupValues[2].toIntOrNull() ?: return null
        if (width < 200 || height < 200) return null
        return (width to height).also { cachedDeviceSize = it }
    }

    fun sendKey(keyCode: Int) {
        viewer?.control?.key(keyCode)
    }

    /**
     * 锁屏密码页带 FLAG_SECURE，画面必然是全黑，但按键注入不受影响。
     * 这里直接点亮屏幕、上滑、逐位发送数字键，最后回车，等于盲输密码。
     */
    /** 双击画面：点亮屏幕并停在锁屏界面，不解锁、不误触。 */
    fun wakeScreen() {
        val session = viewer
        val control = session?.control
        if (control != null) {
            control.screenPowerMode(2)
            control.key(224) // KEYCODE_WAKEUP
            _state.update { it.copy(message = "已点亮屏幕") }
            return
        }
        // 控制通道还没接通时退回系统注入，至少能把屏点亮。
        scope.launch {
            val result = try {
                privilege.exec("input keyevent 224", 4_000)
            } catch (t: Throwable) {
                null
            }
            _state.update {
                it.copy(message = if (result?.ok == true) "已点亮屏幕" else "点亮失败，请稍后再试")
            }
        }
    }

    /** 主动熄屏：直接送 KEYCODE_SLEEP，被控机进锁屏，画面会跟着黑掉（正常现象）。 */
    fun sleepScreen() {
        val control = viewer?.control
        if (control != null) {
            control.key(223) // KEYCODE_SLEEP
            _state.update { it.copy(message = "已让对端熄屏") }
            return
        }
        scope.launch {
            val result = try {
                privilege.exec("input keyevent 223", 4_000)
            } catch (t: Throwable) {
                null
            }
            _state.update {
                it.copy(message = if (result?.ok == true) "已让对端熄屏" else "熄屏失败，请稍后再试")
            }
        }
    }

    fun unlockWithPin(pin: String) {
        if (!pin.matches(Regex("^[0-9]{4,16}$"))) {
            _state.update { it.copy(message = "密码只能是 4–16 位数字") }
            return
        }
        scope.launch {
            _state.update { it.copy(message = "正在发送解锁密码…") }
            val sizeOutput = privilege.exec("wm size", 6_000).output
            val match = Regex("(\\d+)x(\\d+)").find(sizeOutput)
            val width = match?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 200 } ?: 1080
            val height = match?.groupValues?.get(2)?.toIntOrNull()?.takeIf { it > 200 } ?: 2400
            val digits = pin.map { "input keyevent ${7 + it.digitToInt()}; sleep 0.12; " }.joinToString("")
            val command = "input keyevent 224; sleep 0.5; " +
                "input swipe ${width / 2} ${height * 4 / 5} ${width / 2} ${height / 3} 260; sleep 0.7; " +
                digits + "input keyevent 66"
            val result = privilege.exec(command, 20_000)
            val message = if (result.ok) {
                "已发送解锁密码，若仍未解锁请再点一次"
            } else {
                "解锁发送失败：${result.output.take(80)}"
            }
            _state.update { it.copy(message = message) }
            DLog.i(context, "unlock pin sent ok=${result.ok}")
        }
    }

    fun setMuted(muted: Boolean) {
        desiredMuted = muted
        setAudioRequested(!muted)
        _state.update { it.copy(audioEnabled = !muted) }
        val session = viewer ?: return
        val peerId = session.peerId.ifBlank { _state.value.peerId }
        if (peerId.isBlank()) return
        val name = _state.value.deviceName
        if (muted) {
            if (session.audio != null) {
                _state.update { it.copy(audioEnabled = false, message = "声音已交还被控机，正在重连…") }
                DLog.i(context, "mute: hand sound back to peer=$peerId")
                reconnectViewer(peerId, name, notifyPeer = false)
            }
        } else {
            val player = session.audio
            if (player != null && player.available) {
                player.muted = false
                _state.update { it.copy(audioEnabled = true) }
            } else {
                _state.update { it.copy(message = "正在接回声音…") }
                DLog.i(context, "unmute: reconnect to capture audio peer=$peerId")
                reconnectViewer(peerId, name, notifyPeer = false)
            }
        }
    }

    fun stopSharing() {
        val old = source
        if (old != null) {
            com.handemu.connect.history.ConnectionLog.add(
                old.peerId,
                com.handemu.connect.history.ConnectionLog.Kind.Screen,
                "结束屏幕共享（本机发起停止）",
            )
        }
        if (old == null) {
            // 会话已经不在了但界面还认为在共享：把状态清干净，按钮不能点了没反应。
            _state.update { it.copy(sharingPeerId = "", sharingActive = false, sharingMessage = "已停止共享") }
            return
        }
        pairing.sendToPeer(old.peerId, JSONObject().put("type", "SCREEN_STOP").put("id", old.id))
        // 停止就是停止，不去动权限（撤权限会害得用户以后得进设置里手动开回来）。
        // 但也不能让对端一转身就自动重连回来：记住这一台，它下一次请求先挡掉，
        // 必须由对方重新发起第二次请求才放行——这就是「重新申请一次」。
        justStopped.add(old.peerId)
        closeSource(old, "已停止共享")
        com.handemu.connect.messages.FlowNotifier.cancelSharing(context)
    }

    /** 提示显示一次就清掉；不然同一条消息会在每次重进页面时再弹一遍。 */
    fun clearSharingMessage() {
        _state.update { if (it.sharingMessage.isBlank()) it else it.copy(sharingMessage = "") }
    }

    /**
     * 共享结束时的提示要能给人看。
     * 对端把底层的 EOF（"连接被关闭"）原样带过来时，别直接糊到 Toast 上：
     * 用户既看不懂，也会以为是自己在操作。
     */
    private fun friendlySharingMessage(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return "对方已结束观看"
        val technical = listOf(
            "连接被关闭", "通道已关闭", "EOF", "Socket", "socket", "Exception",
            "Broken pipe", "closed", "null", "timeout", "超时",
        )
        return if (technical.any { text.contains(it) }) "对方已结束观看" else text.take(60)
    }

    private fun onMessage(peerId: String, message: JSONObject) {
        when (message.optString("type")) {
            "SCREEN_OFFER" -> scope.launch { acceptOffer(peerId, message) }
            "SCREEN_READY" -> {
                val current = viewer ?: return
                if (message.optString("id") != current.id || peerId != current.peerId) return
                current.token = message.optString("token")
                current.supportsAudio = message.optBoolean("audio", false)
                current.audioNote = message.optString("audioNote")
                current.allowControl = message.optBoolean("control", true)
                if (current.token.isBlank()) {
                    failViewer(current.generation, "对方未返回有效的连接凭证")
                    return
                }
                if (current.accepted.complete(true)) {
                    _state.update { it.copy(message = "正在连接画面和声音…") }
                    scope.launch { connectViewer(current) }
                }
            }
            "SCREEN_NOTICE" -> {
                val id = message.optString("id")
                viewer?.takeIf { it.id == id }?.let {
                    val notice = message.optString("message")
                    _state.update { state ->
                        if (notice.contains("控制注入失败")) state.copy(error = notice, message = notice)
                        else state.copy(message = notice)
                    }
                }
            }
            "SCREEN_ERROR" -> {
                val id = message.optString("id")
                viewer?.takeIf { it.id == id }?.let { failViewer(it.generation, message.optString("message", "对方无法共享")) }
                source?.takeIf { it.id == id }?.let { closeSource(it, "对方已断开") }
            }
            "SCREEN_STOP" -> {
                val id = message.optString("id")
                val text = message.optString("message", "对方已结束共享")
                val restarting = listOf("旧共享已失效", "设备重新连接", "对方重新发起共享").any { text.contains(it) }
                viewer?.takeIf { it.id == id }?.let {
                    if (restarting) {
                        // 对端在重建采集会话，马上会发新的 READY：别把这句当失败糊到界面上。
                        _state.update { st -> st.copy(connected = false, message = "正在重新接管画面…") }
                    } else {
                        failViewer(it.generation, text)
                    }
                }
                source?.takeIf { it.id == id }?.let {
                    closeSource(it, message.optString("message", "对方已结束控制"))
                }
            }
        }
    }

    private suspend fun acceptOffer(peerId: String, message: JSONObject) {
        if (message.optString("version") != SERVER_VERSION) {
            pairing.sendToPeer(peerId, JSONObject().put("type", "SCREEN_ERROR").put("id", message.optString("id"))
                .put("message", "请把两台设备都更新到最新版本"))
            return
        }
        // 本机刚主动停止过：这一次直接挡回去，要它重新发一次请求。
        if (justStopped.remove(peerId)) {
            pairing.sendToPeer(
                peerId,
                JSONObject().put("type", "SCREEN_ERROR").put("id", message.optString("id"))
                    .put("message", "对方刚结束了这次共享，请重新发起屏幕请求"),
            )
            return
        }
        // 「能看」和「能控」是两件事：这里先卡能不能看，控在下面 SCREEN_READY 里单独回。
        if (!pairing.isAllowed(peerId, PeerPermission.Mirror)) {
            pairing.sendToPeer(peerId, JSONObject().put("type", "SCREEN_ERROR").put("id", message.optString("id"))
                .put("message", "对方已停止共享，需要你重新发起、对方再确认一次"))
            return
        }
        val readiness = privilege.awaitReady()
        if (!readiness.ok) {
            pairing.sendToPeer(peerId, JSONObject().put("type", "SCREEN_ERROR").put("id", message.optString("id"))
                .put("message", readiness.output))
            return
        }
        val existing = source
        if (existing != null) {
            if (existing.peerId == peerId) {
                // 同一台设备重新发起（断线重试 / 换链路 / 重进页面）：静默收掉旧会话。
                // 它是请求方本人，正在等新的 SCREEN_READY，此时给它发 SCREEN_STOP
                // 只会让对面弹一句「旧共享已失效」——纯噪音，正是之前反复出现的那条提示。
                DLog.i(context, "restart share for same peer=$peerId")
                closeSource(existing, "对方重新发起共享", notify = false)
            } else if (isSourceAlive(existing)) {
                pairing.sendToPeer(peerId, JSONObject().put("type", "SCREEN_ERROR").put("id", message.optString("id"))
                    .put("message", "这台设备正在向另一台设备共享屏幕"))
                return
            } else {
                // 另一台设备的残留会话：它已经不在看了，收掉并告诉它一次就够了。
                DLog.i(context, "drop stale share peer=${existing.peerId} before serving $peerId")
                closeSource(existing, "旧共享已失效", notify = true)
            }
        }
        val id = message.optString("id")
        val newSource = SourceSession(id, peerId, (System.nanoTime() and 0x7fffffff).toInt())
        // 观看端带了 audio=true 才给声音：scrcpy 服务端只要音频开着，就多一条必须被
        // accept 的流，还要抓系统声音（Android 12+ 吃签名权限）。不要声音时干脆不开。
        newSource.supportsAudio = message.optBoolean("audio", false)
        source = newSource
        com.handemu.connect.history.ConnectionLog.add(
            peerId,
            com.handemu.connect.history.ConnectionLog.Kind.Screen,
            "对方开始查看本机屏幕",
        )
        _state.update {
            it.copy(sharingPeerId = peerId, sharingActive = true, sharingMessage = "正在启动屏幕共享…")
        }
        try {
            startSource(newSource)
            if (source != newSource) return
            pairing.sendToPeer(peerId, JSONObject().put("type", "SCREEN_READY").put("id", id)
                .put("token", newSource.token)
                .put("version", SERVER_VERSION).put("audio", newSource.audioEnabled)
                .put("audioNote", newSource.audioNote)
                .put("control", pairing.isAllowed(peerId, PeerPermission.Control)))
            // 被控的人第一时间要知道「是谁」在看：名字写进卡片副标题和通知标题，
            // 名字还没同步过来时用 id 前 8 位兜底，总比一个「对方」有用。
            val peerLabel = pairing.peers.value.firstOrNull { it.id == peerId }
                ?.name?.takeIf { it.isNotBlank() } ?: peerId.take(8)
            _state.update { it.copy(sharingMessage = "$peerLabel 正在查看和控制本机屏幕") }
            com.handemu.connect.messages.FlowNotifier.showSharing(context, peerLabel)
        } catch (t: Throwable) {
            val exception = "${t.javaClass.simpleName}: ${t.message ?: "无异常消息"}"
            val serverDetail = newSource.serverLog.lines().filter { it.isNotBlank() }.takeLast(8)
                .joinToString(" · ").take(700)
            val detail = "共享端启动失败：$exception" +
                if (serverDetail.isBlank()) "" else "\n服务端日志：$serverDetail"
            DLog.i(context, "screen source launch failed: $detail")
            // 先静默清理，再发 SCREEN_ERROR；否则通用 SCREEN_STOP 会先关闭观看会话，
            // 随后到达的真实错误被丢弃，只剩“共享启动失败”。
            if (source == newSource) closeSource(newSource, "共享启动失败", notify = false)
            pairing.sendToPeer(peerId, JSONObject().put("type", "SCREEN_ERROR").put("id", id)
                .put("message", detail.take(900)))
        }
    }

    private suspend fun startSource(session: SourceSession) {
        session.startedAt = System.currentTimeMillis()
        val directory = "/data/local/tmp/demu"
        val path = "$directory/scrcpy-server-v$SERVER_VERSION.jar"
        val asset = context.assets.open(ASSET_PATH).use { it.readBytes() }
        val check = privilege.exec("mkdir -p '$directory' && sha256sum '$path'", 10_000)
        val expected = "6a5cd88880875eabc1d10f931893b53fcad34d6ca0f18e27c2ce4bf3bdd4c8bb"
        if (!check.ok || !check.output.startsWith(expected)) {
            _state.update { it.copy(sharingMessage = "首次使用：正在部署屏幕服务…") }
            val deploy = privilege.openProcess("mkdir -p '$directory' && cat > '$path' && chmod 644 '$path'")
            val process = deploy.process
            val stderr = ByteArrayOutputStream()
            val errorReader = Thread { runCatching { process.errorStream.copyTo(stderr) } }.apply { isDaemon = true; start() }
            process.outputStream.use { it.write(asset); it.flush() }
            if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
                process.destroy()
                error("部署屏幕服务失败：${stderr.toString().take(160)}")
            }
            errorReader.join(200)
            val verify = privilege.exec("sha256sum '$path'", 10_000)
            if (!verify.ok || !verify.output.startsWith(expected)) error("屏幕服务校验失败，请重试")
        }
        val scid = String.format("%08x", session.scid)
        // Demu 主动连接 scrcpy 的 LocalServerSocket，因此这里必须是 tunnel_forward=true。
        // 使用固定版本与固定码率，避免双端升级后二进制协议不一致。
        // KernelSU 的 uid=0 处在受限的 ksu SELinux 域，InputManager 会拒绝注入。
        // 与 ADB 完全一致需要 shell 域 + 服务端官方 setuid(2000)，两者缺一不可。
        val identity = privilege.exec("id", 5_000)
        var contextRunner = ""
        if (identity.ok && identity.output.contains("uid=0") && identity.output.contains(":ksu:")) {
            val probe = privilege.exec("runcon u:r:shell:s0 id", 5_000)
            if (probe.ok && probe.output.contains("u:r:shell:s0")) {
                contextRunner = "runcon u:r:shell:s0 env "
                DLog.i(context, "screen input uses ADB shell identity")
            } else {
                DLog.i(context, "ADB shell SELinux probe failed: ${probe.output}")
            }
        }
        // 抓系统声音要 CAPTURE_AUDIO_OUTPUT（签名权限），Shizuku 的 shell 身份最稳，
        // Root 在部分 ROM 上也能过，两条通道都试。
        // 音频要观看端明确要了才开：scrcpy 服务端只要带 audio=true，就会多出一条必须
        // 被 accept 的流，Android 12+ 上抓系统声音还吃签名权限。Kitea（云鸢）能稳定投屏的
        // 做法就是 audio=false 只开 video+control 两条，这里对齐它，声音等画面稳了再补。
        val audio = Build.VERSION.SDK_INT >= 30 && session.supportsAudio
        if (!audio) {
            DLog.i(context, "audio skipped: sdk=" + Build.VERSION.SDK_INT)
            session.audioNote = "被控机是 Android 10 及以下，系统不支持共享内部声音"
            _state.update { it.copy(message = "这台设备是 Android 10 及以下，系统不支持共享内部声音") }
        }
        session.audioEnabled = audio
        // 回到最初能出声的那套：raw PCM 直通，接收端 AudioTrack 直接写，不碰 MediaCodec。
        // 不要改回 opus——scrcpy 的默认编码就是 opus，一改就会在部分 ROM 上炸解码器。
        // i-frame-interval=1 无条件加：没有周期关键帧，观看端在链路中途接上来会一直解不出首帧。
        // Kitea 就是靠这一条保证「随时连上随时有画面」。
        val videoParams = "video_codec_options=i-frame-interval=1"
        val audioParams = if (audio) {
            "audio=true audio_codec=raw audio_bit_rate=256000 audio_source=output audio_dup=true"
        } else "audio=false"

        // 中继链路要绕一圈公网，12 Mbps 根本喂不动，还会在 TCP 里堆出几秒延迟。
        // 这种情况下压到 3 Mbps / 30fps，画面清楚度够用，反应快得多。
        val mode = pairing.linkModeOf(session.peerId)
        // UDP 中继没有 TCP 的队头阻塞，可以比 TCP 中继多给一点码率
        val relayed = mode == LinkMode.Relay || mode == LinkMode.Turn
        val bitRate = if (relayed) 3_000_000 else 10_000_000
        val maxFps = if (relayed) 30 else 60
        val serverCommand = "CLASSPATH='$path' app_process -Djava.io.tmpdir=/data/local/tmp / " +
            "com.genymobile.scrcpy.Server $SERVER_VERSION scid=$scid log_level=${session.logLevel} " +
            "max_size=0 video_bit_rate=$bitRate max_fps=$maxFps $videoParams " + audioParams +
            " control=true tunnel_forward=true cleanup=false power_on=true stay_awake=true " +
            // 恢复 scrcpy 默认首包：1 字节 dummy + 64 字节设备名 + codec。
            // 之前为了桌面端 FFmpeg 关掉这两段，结果 App 播放端还按默认布局硬读 65 字节，
            // 直接把码流读成了 codec。桌面端和网页端都能自适应，所以这里回默认最稳。
            "clipboard_autosync=false 2>&1"
        val command = contextRunner + serverCommand
        // 有 Root 就一定走 Root：Root 域连自己的抽象 socket、抓内部声音都不受限。
        // 以前这里优先 Shizuku，导致「明明有 Root」却仍以 shell 身份跑服务端，
        // Shizuku 一授权反而把能用的通道换成了不能用的那条。
        val rootReady = privilege.state.value.rootAvailable
        var privilegedProcess: PrivilegedProcess = when (session.forceChannel) {
            "shell" -> privilege.openProcessAsShell(command) ?: privilege.openProcess(command)
            "root" -> privilege.openProcessAs(PrivilegeChannel.Root, command) ?: privilege.openProcess(command)
            else -> when {
                rootReady -> privilege.openProcessAs(PrivilegeChannel.Root, command)
                    ?: privilege.openProcessAsShell(command)
                    ?: privilege.openProcess(command)
                audio -> privilege.openProcessAsShell(command) ?: privilege.openProcess(command)
                else -> privilege.openProcess(command)
            }
        }
        // 临时 root 常常「su 能返回 uid=0，但起不了 app_process」——进程起来就死，
        // 表现就是被控端一点反应都没有、对端只看到“服务未启用”。
        // 这里给 Root 通道一次存活检查，死了就换 Shizuku 重起，别让用户去猜。
        if (privilegedProcess.channel == PrivilegeChannel.Root) {
            delay(1_200)
            if (!privilegedProcess.process.isAlive) {
                val died = runCatching { privilegedProcess.process.exitValue() }.getOrDefault(-1)
                DLog.i(context, "root-launched server died (code=$died), retry via shizuku")
                if (source == session) {
                    val shellProcess = privilege.openProcessAsShell(command)
                    if (shellProcess != null) {
                        privilegedProcess = shellProcess
                        _state.update {
                            it.copy(sharingMessage = "Root 启动失败（退出码 $died），已改用 Shizuku 启动")
                        }
                    }
                }
            }
        }
        session.process = privilegedProcess.process
        session.channel = privilegedProcess.channel.label
        session.sockets.forEach { runCatching { it.close() } }
        Thread {
            runCatching {
                val reader = privilegedProcess.process.inputStream.bufferedReader()
                val log = StringBuilder()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (log.length < 4000) log.append(line).append('\n')
                    val inputPermissionError = line.contains("INJECT_EVENTS") || line.contains("USB debugging", true)
                    val injectionFailure = line.contains("inject", true) &&
                        (line.contains("fail", true) || line.contains("could not", true))
                    if (inputPermissionError || injectionFailure) {
                        DLog.i(context, "scrcpy control: $line")
                        if (source == session && (inputPermissionError || !session.inputPermissionReported)) {
                            if (inputPermissionError) session.inputPermissionReported = true
                            val detail = if (inputPermissionError) {
                                "$line；请开启 USB 调试（安全设置）并重启手机"
                            } else line
                            pairing.sendToPeer(session.peerId, JSONObject().put("type", "SCREEN_NOTICE")
                                .put("id", session.id).put("message", "控制注入失败：$detail"))
                        }
                    }
                }
                session.serverLog = log.toString()
            }
            if (source == session) {
                DLog.i(context, "screen server ended: ${session.serverLog.take(500)}")
                val exitCode = runCatching { session.process?.exitValue() }.getOrNull()
                val quickExit = System.currentTimeMillis() - session.startedAt < 6_000
                val silentExit = session.serverLog.lines().none { line ->
                    val lower = line.lowercase()
                    lower.contains("error") || lower.contains("exception") || lower.contains("failed")
                }
                // 服务端只吐了个设备横幅就没了、一个字错误都没有：这不是正常收尾，
                // 说明它在等观看端接管 socket 之前就被结束了。带 debug 日志重跑一次，
                // 拿真实的报错行，而不是把横幅当原因给用户看。
                if (quickExit && session.debugRetry && session.forceChannel == null &&
                    pairing.linkModeOf(session.peerId) != null
                ) {
                    // debug 日志重试也秒退：说明问题不在参数上，换一条提权通道再试一次
                    session.forceChannel = if (session.channel.contains("Root", true)) "shell" else "root"
                    DLog.i(context, "screen server still exits quickly, switch channel to ${session.forceChannel}")
                    _state.update { it.copy(sharingMessage = "换一条提权通道重试（${session.forceChannel}）…") }
                    session.sockets.forEach { runCatching { it.close() } }
                    session.locals.forEach { runCatching { it.close() } }
                    session.sockets.clear()
                    session.locals.clear()
                    scope.launch { runCatching { startSource(session) } }
                    return@Thread
                }
                if (quickExit && silentExit && !session.debugRetry && pairing.linkModeOf(session.peerId) != null) {
                    session.debugRetry = true
                    session.logLevel = "debug"
                    DLog.i(context, "screen server exited quickly (code=$exitCode), retry with debug log")
                    _state.update { it.copy(sharingMessage = "服务端刚启动就退出，正在带调试日志重试…") }
                    session.sockets.forEach { runCatching { it.close() } }
                    session.locals.forEach { runCatching { it.close() } }
                    session.sockets.clear()
                    session.locals.clear()
                    scope.launch { runCatching { startSource(session) } }
                    return@Thread
                }
                // 链路掉了导致 scrcpy 退出时别把共享整个关掉：等链路回来原地重开服务，
                // 用户看到的是“正在恢复”，而不是必须退出重进。
                if (pairing.linkModeOf(session.peerId) == null) {
                    session.sockets.forEach { runCatching { it.close() } }
                    session.locals.forEach { runCatching { it.close() } }
                    runCatching { session.relay?.destroy() }
                    session.sockets.clear()
                    session.locals.clear()
                    session.pending.clear()
                    _state.update { it.copy(sharingMessage = "网络切换中，等待对方重新接管画面…") }
                    scope.launch {
                        repeat(30) {
                            if (source != session) return@launch
                            if (pairing.awaitLink(session.peerId, 1_000)) {
                                DLog.i(context, "screen source restarting after link back")
                                runCatching { startSource(session) }
                                return@launch
                            }
                        }
                        closeSource(session, "网络长时间未恢复，共享已停止")
                    }
                } else {
                    closeSource(
                        session,
                        "屏幕服务退出（退出码 " + (exitCode ?: -1) + "）：" + session.serverLog.lines()
                            .filter { it.isNotBlank() }
                            .takeLast(8)
                            .joinToString(" · ")
                            .take(1000),
                    )
                }
            }
        }.apply { isDaemon = true; name = "demu-scrcpy-log"; start() }
        DLog.i(context, "screen source started id=${session.id} channel=${session.channel} audio=$audio")
        // 诊断回传：观看端以前只能看到「连上了但没画面」，拿不到被控端 scrcpy 自己的话，
        // 只能靠猜。这里在起流 6 秒后把服务端输出的尾巴回传一次，卡在哪一步一目了然。
        scope.launch {
            delay(6_000)
            if (source != session) return@launch
            val tail = session.serverLog.lines().filter { it.isNotBlank() }.takeLast(6).joinToString(" | ")
            if (tail.isNotBlank()) {
                runCatching {
                    pairing.sendToPeer(
                        session.peerId,
                        JSONObject().put("type", "SCREEN_NOTICE").put("id", session.id)
                            .put("message", "scrcpy服务端：" + tail.take(320)),
                    )
                }
            }
        }
        if (audio) {
            // scrcpy 抓声音失败时只在日志里吐一句，界面上什么都不说，用户只能看到“声音未接通”。
            // 这里把它的原话捞出来回给观看端，别再让人猜。
            scope.launch {
                delay(2500)
                if (source != session) return@launch
                val log = session.serverLog
                val audioError = log.lines().firstOrNull { line ->
                    val lower = line.lowercase()
                    (lower.contains("audio") || lower.contains("audiorecord")) &&
                        (lower.contains("error") || lower.contains("fail") || lower.contains("could not") ||
                            lower.contains("exception") || lower.contains("denied"))
                }
                if (audioError != null) {
                    DLog.i(context, "scrcpy audio error: $audioError")
                    session.audioNote = "被控机抓声音失败：${audioError.trim().take(90)}"
                    pairing.sendToPeer(
                        session.peerId,
                        JSONObject().put("type", "SCREEN_NOTICE").put("id", session.id)
                            .put("message", session.audioNote),
                    )
                }
            }
        }
    }

    private fun handleStream(remote: Socket, handshake: JSONObject): Boolean {
        val session = source ?: run { remote.close(); return true }
        // 握手里的 token 是随会话生成的 128 位随机值，只有真正拿到 SCREEN_READY 的那台设备知道。
        // 有它就够证明来源了，不必再拿 IP 比一遍——P2P 隧道里对端地址是打洞地址，
        // 之前的地址比对会在链路升级的瞬间把新通道直接判死（表现就是“连接被关闭”）。
        if (handshake.optString("id") != session.id || handshake.optString("token") != session.token) {
            remote.close(); return true
        }
        val kind = handshake.optString("kind")
        if (kind !in listOf("video", "audio", "control")) {
            remote.close(); return true
        }
        // 恒定拓扑：没授权也要接住控制流，但一个字节都不往 scrcpy 转，读到就丢。
        // 直接 close 会让两端流数量不一致，视频帧随之断掉（用户看到的「全黑」）。
        if (kind == "control" && !pairing.isAllowed(session.peerId, PeerPermission.Control)) {
            DLog.i(context, "control stream accepted but not injected peer=${session.peerId}")
            session.streams.put(kind, remote)?.let { stale -> if (stale !== remote) runCatching { stale.close() } }
            scope.launch {
                var local: java.io.Closeable? = null
                try {
                    // 关键：控制流必须照样接上 scrcpy 的本地 socket。
                    // scrcpy 服务端是按 video → audio → control 的顺序 accept 的，
                    // 第三条没连进来它会一直卡在 accept，视频帧根本不会开始发，
                    // 用户看到的就是「只查看不给控制 → 全黑」。
                    awaitLocalTurn(session, 2)
                    local = connectScrcpy(session, 2).also { session.locals += it }
                    session.sockets += remote
                    remote.soTimeout = 0
                    remote.getOutputStream().write("DEMU_STREAM_OK\n".toByteArray())
                    remote.getOutputStream().flush()
                    // 不注入：两个方向都只读不写，把字节丢掉。
                    val sink = ByteArray(4096)
                    val localStream = localIn(local!!)
                    val remoteIn = remote.getInputStream()
                    val drainLocal = Thread {
                        runCatching { while (source == session && localStream.read(sink) >= 0) Unit }
                    }.apply { isDaemon = true; name = "demu-control-drain-local"; start() }
                    while (source == session && remoteIn.read(sink) >= 0) Unit
                    drainLocal.interrupt()
                } catch (t: Throwable) {
                    DLog.i(context, "control stream (view only) failed: ${t.message}")
                } finally {
                    session.streams.remove(kind, remote)
                    session.pending.remove(kind)
                    session.sockets.remove(remote)
                    local?.let {
                        session.locals.remove(it)
                        runCatching { it.close() }
                    }
                    runCatching { remote.close() }
                }
            }
            return true
        }
        // 同一种流重连（链路从局域网升到 P2P、网络切换后重接管）是正常操作：
        // 以前 pending 只加不减，第二回就被当重复通道关掉，对方只能看到“连接被关闭”。
        session.streams.put(kind, remote)?.let { stale ->
            if (stale !== remote) runCatching { stale.close() }
        }
        session.pending.add(kind)
        scope.launch {
            try {
                val order = when (kind) {
                    "video" -> 0
                    "audio" -> 1
                    else -> 2
                }
                awaitLocalTurn(session, order)
                val local = connectScrcpy(session, order)
                session.sockets += remote
                session.locals += local
                remote.soTimeout = 0
                remote.tcpNoDelay = true
                remote.receiveBufferSize = 1 shl 20
                // 明确 ACK 后才转发：调用方逐字节读握手，保证不会吞掉首个视频字节。
                remote.getOutputStream().write("DEMU_STREAM_OK\n".toByteArray())
                remote.getOutputStream().flush()
                bridge(remote, local, session, kind)
            } catch (t: Throwable) {
                DLog.i(context, "screen stream $kind failed: ${t.message}")
                session.streams.remove(kind, remote)
                session.pending.remove(kind)
                if (source == session) {
                    val tail = session.serverLog.lines().filter { it.isNotBlank() }.takeLast(4)
                        .joinToString(" · ").take(220)
                    val reason = "${t.message?.take(80)}" + if (tail.isBlank()) "" else " | 服务端：$tail"
                    closeSource(session, "视频/声音连接失败：$reason")
                }
            }
        }
        return true
    }

    /**
     * 三条流必须按 video → audio → control 的顺序在同一个 scrcpy 会话里排好。
     * 链路刚从局域网升到 P2P 的那一刻，对端可能正在换通道，第一次大概率会被关掉，
     * 所以这里自己再试一次，别把“连接被关闭”直接甩给用户。
     */
    private suspend fun openStreams(session: ViewerSession): Triple<Socket, Socket?, Socket?> {
        var last: Throwable? = null
        repeat(2) { attempt ->
            try {
                val video = connectStream(session, "video")
                val audio = if (session.supportsAudio) connectStream(session, "audio") else null
                // 控制流恒定建立：少一条流会让被控端的 scrcpy 服务端连接拓扑对不上，
                // 视频帧出不来，表现就是「连上了但全黑」。权限只在注入层判断。
                val control = connectStream(session, "control")
                return Triple(video, audio, control)
            } catch (t: Throwable) {
                last = t
                DLog.i(context, "open streams failed attempt=${attempt + 1} peer=${session.peerId}: ${t.message}")
                session.sockets.forEach { runCatching { it.close() } }
                session.sockets.clear()
                if (attempt == 0) delay(800)
            }
        }
        throw last ?: IllegalStateException("画面通道建立失败")
    }

    /** 等到轮到自己（video=0 / audio=1 / control=2）再连 scrcpy 的本地 socket。 */
    private suspend fun awaitLocalTurn(session: SourceSession, order: Int) {
        val deadline = System.currentTimeMillis() + 4_000
        while (session.localNext < order && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(40)
        }
        // 超时也要往前走：否则前一条流没来，后面的每条都要再等 4 秒，越等越久。
        if (session.localNext <= order) session.localNext = order + 1
    }

    /**
     * 连 scrcpy 服务端的本地 socket。
     * 正常情况直连抽象命名空间；只有 Shizuku（shell 身份）通道下会被 SELinux 拦成
     * 「Permission denied」，此时改用本机回环中转，一条会话只切一次。
     */
    private fun connectScrcpy(session: SourceSession, order: Int): java.io.Closeable {
        if (session.relayError == null) {
            try {
                return connectLocal(session.scid)
            } catch (t: Throwable) {
                val denied = t is SecurityException ||
                    (t.message?.lowercase()?.contains("permission denied") == true)
                if (!denied) throw t
                DLog.i(context, "scrcpy socket denied, fallback to loopback relay: ${t.message}")
                session.relayError = t.message ?: "Permission denied"
            }
        }
        return connectViaRelay(session, order)
    }

    private fun connectViaRelay(session: SourceSession, order: Int): Socket {
        val ports = ensureRelay(session)
        val port = ports.getOrNull(order) ?: throw IllegalStateException("中转端口不足")
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.receiveBufferSize = 1 shl 20
        socket.connect(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), port), 3_000)
        return socket
    }

    @Synchronized
    private fun ensureRelay(session: SourceSession): List<Int> {
        session.relayPorts?.let { return it }
        val name = "scrcpy_" + String.format("%08x", session.scid)
        val command = "CLASSPATH='${context.packageCodePath}' app_process " +
            "-Djava.io.tmpdir=/data/local/tmp /system/bin " +
            "com.handemu.connect.screen.ScrcpyRelay '$name' 3 2>&1"
        val privileged = privilege.openProcessAsShell(command) ?: privilege.openProcess(command)
        val process = privileged.process
        session.relay = process
        val deadline = System.currentTimeMillis() + 8_000
        val line = StringBuilder()
        var parsed: List<Int>? = null
        val input = process.inputStream
        while (System.currentTimeMillis() < deadline && parsed == null) {
            while (input.available() > 0) {
                val b = input.read()
                if (b < 0) break
                if (b == '\n'.code) {
                    val ports = line.toString().trim().split(" ").mapNotNull { it.toIntOrNull() }
                    if (ports.size >= 3) parsed = ports
                    line.setLength(0)
                } else if (b != '\r'.code) {
                    line.append(b.toChar())
                }
            }
            if (parsed == null) Thread.sleep(40)
        }
        if (parsed == null) {
            runCatching { process.destroy() }
            session.relay = null
            throw IllegalStateException("中转通道启动失败（服务端不允许本机回环）")
        }
        session.relayPorts = parsed
        DLog.i(context, "scrcpy relay ready ports=$parsed")
        return parsed!!
    }

    private fun localIn(handle: java.io.Closeable): java.io.InputStream =
        if (handle is LocalSocket) handle.inputStream else (handle as Socket).getInputStream()

    private fun localOut(handle: java.io.Closeable): java.io.OutputStream =
        if (handle is LocalSocket) handle.outputStream else (handle as Socket).getOutputStream()

    private fun connectLocal(scid: Int): LocalSocket {
        var last: Throwable? = null
        var attempt = 0
        while (attempt < 40) {
            attempt++
            val local = LocalSocket()
            try {
                local.connect(LocalSocketAddress("scrcpy_${String.format("%08x", scid)}", LocalSocketAddress.Namespace.ABSTRACT))
                return local
            } catch (t: Throwable) {
                last = t
                runCatching { local.close() }
                // EACCES 是权限问题，重试 40 次也不会变好，直接交给回环中转。
                if (t.message?.lowercase()?.contains("permission denied") == true) break
                Thread.sleep(150)
            }
        }
        throw IllegalStateException("屏幕服务未就绪：${last?.message}")
    }

    private fun bridge(remote: Socket, local: java.io.Closeable, session: SourceSession, kind: String) {
        val alive = AtomicBoolean(true)
        fun closeBoth() {
            if (alive.compareAndSet(true, false)) {
                runCatching { remote.close() }
                runCatching { local.close() }
            }
            // 这条流结束后必须把坑位让出来，否则下一次重连会被当成重复通道。
            session.streams.remove(kind, remote)
            session.pending.remove(kind)
            session.sockets.remove(remote)
            session.locals.remove(local)
        }
        fun pump(input: java.io.InputStream, output: java.io.OutputStream) {
            try {
                val buffer = ByteArray(256 * 1024)
                while (source == session && alive.get()) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    output.flush()
                }
            } catch (_: Throwable) {
            } finally { closeBoth() }
        }
        Thread { pump(localIn(local), remote.getOutputStream()) }
            .apply { isDaemon = true; name = "demu-screen-out"; start() }
        Thread { pump(remote.getInputStream(), localOut(local)) }
            .apply { isDaemon = true; name = "demu-screen-in"; start() }
    }

    private suspend fun connectViewer(session: ViewerSession) {
        try {
            val (video, audio, control) = openStreams(session)
            if (viewer != session) return
            if (control != null && session.allowControl) {
                session.control = ControlSender(control.getOutputStream()) { error ->
                    if (viewer == session) failViewer(session.generation, "远程触摸通道失败：$error")
                }
            }
            val controlSocket = control
            if (controlSocket != null && !session.allowControl) {
                // 没有控制权限：通道留着，但只把对端发来的字节读掉，避免缓冲区堆满。
                scope.launch {
                    try {
                        val sink = ByteArray(4096)
                        val input = controlSocket.getInputStream()
                        while (session.running.get() && input.read(sink) >= 0) Unit
                    } catch (_: Throwable) {
                    }
                }
            }
            if (controlSocket != null && session.allowControl) scope.launch {
                try {
                    ControlReceiver(controlSocket.getInputStream()) { accepted ->
                        if (viewer != session) return@ControlReceiver
                        session.touchAck.incrementAndGet()
                        DLog.i(context, "touch injection accepted=$accepted")
                        _state.update {
                            if (accepted) it.copy(message = "对端系统已接收触摸")
                            else it.copy(error = "对端系统拒绝触摸注入，请检查高级权限")
                        }
                    }.run()
                } catch (_: Throwable) {
                    // 主动停止或断开时关闭输入流会退出读取循环。
                }
            }
            _state.update {
                it.copy(
                    preparing = false,
                    connected = true,
                    // 用户之前手动静音的选择要延续，不能被重连时的默认值覆盖回「有声」。
                    audioEnabled = session.supportsAudio && !desiredMuted,
                    canControl = session.allowControl,
                    message = when {
                        !session.allowControl && session.supportsAudio -> "画面已连接，正在接通声音 · 对方未允许控制"
                        !session.allowControl -> "画面已连接 · 对方未允许远程控制"
                        session.supportsAudio -> "画面已连接，正在接通声音…"
                        session.audioNote.isNotBlank() -> "画面已连接 · ${session.audioNote}"
                        else -> "画面已连接 · 对端没有声音可转发"
                    },
                )
            }
            if (audio != null) {
                val audioPlayer = AudioPlayer(audio.getInputStream(), session.running,
                    onReady = {
                        if (viewer == session) _state.update { it.copy(message = "画面和声音已连接") }
                    },
                    onError = { error ->
                        // 音频坏了不影响画面：只把状态说清楚，不做自动重连（重连只会越连越乱）。
                        DLog.i(context, "screen audio stopped: $error")
                        _state.update {
                            it.copy(
                                audioEnabled = false,
                                message = "声音未接通：${error.take(70)}",
                                error = "声音未接通：${error.take(140)}",
                            )
                        }
                    })
                session.audio = audioPlayer
                // 用户上次的静音选择要延续，不然重连后突然出声。
                audioPlayer.muted = desiredMuted
                scope.launch { audioPlayer.run() }
            } else if (viewer == session) {
                // 没拿到音频流：主动静音时声音本来就在被控机上，别误报成「未接通」。
                _state.update {
                    it.copy(
                        audioEnabled = false,
                        message = "声音未接通：对端没有建立音频流（${if (session.supportsAudio) "已声明支持" else "未声明支持"}）",
                    )
                }
            }
            val surface = awaitSurface()
            val decoder = VideoDecoder(video.getInputStream(), surface, session.running,
                onSize = { w, h -> if (viewer == session) _state.update { it.copy(width = w, height = h) } },
                onFrame = {
                    if (viewer == session && !session.firstFrame.getAndSet(true)) {
                        _state.update {
                            it.copy(
                                connected = true,
                                preparing = false,
                                message = if (session.allowControl) "实时画面 · 支持点击和滑动"
                                else "实时画面 · 对方未允许控制，仅可观看",
                            )
                        }
                    }
                },
                onError = { error -> if (viewer == session) failViewer(session.generation, "画面连接中断：$error") })
            session.video = decoder
            withContext(Dispatchers.IO) { decoder.run() }
        } catch (t: Throwable) {
            if (viewer == session) failViewer(session.generation, t.message ?: "屏幕连接失败")
        }
    }

    private fun awaitSurface(): Surface {
        surface.get()?.let { return it }
        synchronized(surface) {
            (surface as Object).wait(15_000)
        }
        return surface.get() ?: throw IllegalStateException("画面区域尚未准备好，请退出后重试")
    }

    private fun connectStream(session: ViewerSession, kind: String): Socket {
        val request = JSONObject().put("type", "SCREEN_DATA_CONNECT")
            .put("id", session.id).put("token", session.token)
            .put("peer", session.peerId).put("kind", kind)
        val socket = pairing.openDataStream(session.peerId, request)
        try {
            socket.soTimeout = 20_000
            val ack = readAsciiLine(socket.getInputStream())
            if (ack != "DEMU_STREAM_OK") throw IllegalStateException("对方未接受 $kind 通道")
            session.sockets += socket
            return socket
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }

    private fun readAsciiLine(input: java.io.InputStream): String {
        val output = ByteArrayOutputStream()
        repeat(256) {
            val value = input.read()
            if (value < 0) throw EOFException("对端关闭了画面通道")
            if (value == '\n'.code) return output.toString("UTF-8").trim()
            output.write(value)
        }
        throw IllegalStateException("握手响应异常")
    }

    private fun failViewer(gen: Long, message: String) {
        if (generation.get() != gen) return
        val old = viewer ?: return
        viewer = null
        old.close()
        pairing.sendToPeer(old.peerId, JSONObject().put("type", "SCREEN_STOP").put("id", old.id).put("message", message))
        _state.update {
            it.copy(preparing = false, connected = false, error = message, message = "连接已停止")
        }
    }

    /** 这条共享是不是还真的在用：链路在、服务进程还活着，或至少还挂着一条没关的流。 */
    private fun isSourceAlive(session: SourceSession): Boolean {
        // 只看采集进程和数据 socket。以前这里先查链路表，可在断线重连的瞬间
        // 链路表会短暂为空，于是活着的会话被判成死的，对端就被推一句「旧共享已失效」。
        if (session.process?.isAlive == true) return true
        return session.sockets.any { !it.isClosed }
    }

    private fun closeSource(session: SourceSession, message: String, notify: Boolean = true) {
        if (!sourceRefCompareAndClear(session)) return
        session.sockets.forEach { runCatching { it.close() } }
        session.locals.forEach { runCatching { it.close() } }
        runCatching { session.process?.destroy() }
        runCatching { session.relay?.destroy() }
        runCatching { session.relay?.destroy() }
        if (notify) {
            pairing.sendToPeer(session.peerId, JSONObject().put("type", "SCREEN_STOP").put("id", session.id).put("message", message))
        }
        _state.update {
            it.copy(sharingPeerId = "", sharingActive = false, sharingMessage = friendlySharingMessage(message))
        }
        com.handemu.connect.messages.FlowNotifier.cancelSharing(context)
    }

    @Synchronized private fun sourceRefCompareAndClear(session: SourceSession): Boolean {
        if (source != session) return false
        source = null
        return true
    }

    /** 用户最后一次选择的静音状态，重连后要延续。 */
    @Volatile private var desiredMuted: Boolean = !audioRequested()

    /** 声音默认抓：镜像的意义就是把对端声音一起带过来，以前默认关着等于永远没声。 */
    private fun audioRequested(): Boolean =
        runCatching {
            val prefs = context.getSharedPreferences("demu_screen", Context.MODE_PRIVATE)
            // 一次性纠正：老版本默认关，可能已经落盘成 false，升级后不该还憋着。
            // 迁移只做一次，之后用户主动静音仍然尊重。
            if (!prefs.getBoolean("audio_default_on_v2", false)) {
                prefs.edit()
                    .putBoolean("audio_requested", true)
                    .putBoolean("audio_default_on_v2", true)
                    .apply()
            }
            prefs.getBoolean("audio_requested", true)
        }.getOrDefault(true)

    private fun setAudioRequested(value: Boolean) {
        runCatching {
            context.getSharedPreferences("demu_screen", Context.MODE_PRIVATE)
                .edit().putBoolean("audio_requested", value).apply()
        }
    }

    private class ViewerSession(val id: String, val peerId: String, val generation: Long) {
        var token = UUID.randomUUID().toString()
        var supportsAudio = true
        var audioNote = ""
        val accepted = CompletableDeferred<Boolean>()
        val running = AtomicBoolean(true)
        val firstFrame = AtomicBoolean(false)
        val touchSent = AtomicLong()
        val touchAck = AtomicLong()
        val sockets = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
        /** 对端是否允许本机注入触摸/按键（SCREEN_READY 里回传，默认允许）。 */
        @Volatile var allowControl: Boolean = true
        @Volatile var control: ControlSender? = null
        @Volatile var audio: AudioPlayer? = null
        @Volatile var video: VideoDecoder? = null

        fun close() {
            if (!running.compareAndSet(true, false)) return
            runCatching { control?.close() }
            runCatching { audio?.stop() }
            runCatching { video?.stop() }
            sockets.forEach { runCatching { it.close() } }
        }
    }

    private class SourceSession(val id: String, val peerId: String, val scid: Int) {
        val token = UUID.randomUUID().toString()
        /**
         * scrcpy 服务端只按「连接到达顺序」认这三条流：video → audio → control。
         * 我们三类流各有协程，谁先连本地 socket 是不确定的；一旦 audio 抢在 video 前面，
         * 服务端就把视频流当成音频发出去，表现是「有时没声音、静音按钮也没反应」。
         * 这里用序号闸门强制按顺序连，超时兜底避免死等。
         */
        @Volatile var localNext: Int = 0
        val pending = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        /** 每类流（video/audio/control）当前占用的远端 socket，重连时就地替换。 */
        val streams = java.util.concurrent.ConcurrentHashMap<String, Socket>()
        val sockets = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
        val locals = Collections.newSetFromMap(ConcurrentHashMap<java.io.Closeable, Boolean>())
        @Volatile var process: Process? = null
        /** Shizuku 通道下 SELinux 不让应用直连抽象 socket 时的中转进程与端口。 */
        @Volatile var relay: Process? = null
        @Volatile var relayPorts: List<Int>? = null
        /** 直连被拒的原因；非空表示本次会话改走回环中转。 */
        @Volatile var relayError: String? = null
        @Volatile var channel: String = ""
        @Volatile var serverLog: String = ""
        /** 本次会话是否真的抓了声音；就绪消息必须和这个一致，否则观看端会去接不存在的音频流。 */
        @Volatile var audioEnabled: Boolean = false
        /** 观看端这一次明确要声音；没带这个字段就按不要处理，宁可没声音也别起不来。 */
        @Volatile var supportsAudio: Boolean = false
        /** 没抓声音时给观看端的明确原因，别让它干猜。 */
        @Volatile var audioNote: String = ""
        @Volatile var inputPermissionReported: Boolean = false
        /** 服务端起于何时：用来判断「刚起来就退出」这种失败，别把正常收尾也当异常。 */
        @Volatile var startedAt: Long = 0L
        /** 已经带 debug 日志重试过一次，避免死循环。 */
        @Volatile var debugRetry: Boolean = false
        @Volatile var logLevel: String = "info"
        /** 上一次通道刚起来就死了：下一次强制换另一条提权通道，别在同一条路上撞三次。 */
        @Volatile var forceChannel: String? = null
    }

    companion object {
        const val SERVER_VERSION = "5.0.1"
        const val ASSET_PATH = "screen/scrcpy-server-v5.0.1.jar"
    }
}
