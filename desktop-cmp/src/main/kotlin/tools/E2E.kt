package tools

import core.Account
import core.CloudDevice
import core.Engine
import core.PairedPeer
import core.ScreenSession
import core.Store
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/**
 * 端到端功能验证：连上之后真的抓画面、真的下发控制指令，而不是只看"在线"。
 *
 * 用法：
 *   DEMU_E2E_USER=xxx DEMU_E2E_PASS=yyy DEMU_E2E_PEER=<deviceId> \
 *   DEMU_E2E_OPEN_PKG=com.tencent.mm DEMU_E2E_OUT=/tmp/e2e gradle e2e
 */
fun main() {
    val user = System.getenv("DEMU_E2E_USER").orEmpty()
    val pass = System.getenv("DEMU_E2E_PASS").orEmpty()
    val peerWanted = System.getenv("DEMU_E2E_PEER").orEmpty()
    val openPkg = System.getenv("DEMU_E2E_OPEN_PKG").orEmpty()
    val outDir = File(System.getenv("DEMU_E2E_OUT") ?: "/tmp/e2e").apply { mkdirs() }
    if (user.isBlank() || pass.isBlank()) {
        println("缺少 DEMU_E2E_USER / DEMU_E2E_PASS")
        return
    }

    val store = Store()
    val account = Account(store) {}
    if (!account.login(user, pass)) {
        // 账号服务抖动（实测会返回 503 upstream connect error）时，
        // 本地已有未过期 token 就继续用，别因为一次请求失败就把整条链路判死。
        if (account.loggedIn) {
            println("[1] 登录接口暂不可用（${account.lastError}），沿用本地已保存的登录态")
        } else {
            println("登录失败：${account.lastError}")
            return
        }
    } else {
        println("[1] 登录成功 ${store.id}")
    }

    val cloud = account.listDevices()
    val engine = Engine(store) {}
    engine.start()

    // 手机端只认账号表里出现过的设备，先把自己登记进去（全量，别抹掉别人）
    val me = CloudDevice(store.id, store.name, store.publicKey, "", engine.port, 0L, "")
    val others = cloud.filter { it.id != store.id }
    account.syncDevices(
        peers = others.map {
            PairedPeer(
                id = it.id, name = it.name, publicKey = it.publicKey,
                lastIp = it.lastIp, lastPort = it.lastPort, node = it.node, pairedAt = it.pairedAt,
            )
        },
        self = me,
    )
    engine.importCloud(cloud)
    Thread.sleep(1200)

    engine.peers.forEach {
        println("    · ${it.name}  ${it.id}  online=${it.online}")
    }

    // 等目标上线：中继配对是异步的，给对方最多 60 秒
    val target = engine.peers.firstOrNull { it.id == peerWanted }
        ?: engine.peers.firstOrNull { it.id != store.id }
        ?: run { println("没有可测设备"); return }
    println("[2] 目标：${target.name} (${target.id})")

    val deadline = System.currentTimeMillis() + 60_000
    while (System.currentTimeMillis() < deadline) {
        engine.connect(target.id)
        Thread.sleep(4_000)
        val live = engine.peers.firstOrNull { it.id == target.id && it.online }
        if (live != null) break
    }
    val live = engine.peers.firstOrNull { it.id == target.id && it.online }
    if (live == null) {
        println("[3] ✗ 没能连上：${engine.dialReport[target.id] ?: "未知"}")
        engine.stop()
        return
    }
    println("[3] ✓ 链路在线，通道=${live.link}")

    // 设备信息：证明控制面能收发
    runCatching { engine.refreshSys(target.id) }
    Thread.sleep(1500)
    val info = engine.infoOf(target.id)
    println("[4] 设备信息：${info?.toString()?.take(240) ?: "(没收到 INFO_RES)"}")

    // 抓帧 1
    fun grab(tag: String): Boolean {
        val session = ScreenSession(engine, target.id, target.name)
        val latch = CountDownLatch(1)
        var saved = false
        session.onFrame = { image ->
            if (!saved) {
                saved = true
                runCatching { ImageIO.write(image, "png", File(outDir, "$tag.png")) }
                latch.countDown()
            }
        }
        session.onStatus = { text, bad -> println("      画面状态：$text${if (bad) "（失败）" else ""}") }
        // 关键接线：SCREEN_READY / SCREEN_STOP 是走 Engine.messageTap 下来的，
        // 而只有图形界面（Main.kt）会注册它。命令行工具以前没接，导致手机端明明回了
        // READY，这边也没人收，永远超时报「对方没有响应」——之前所有屏幕测试都是假阴性。
        engine.messageTap = { _, m -> session.onMessage(m) }
        session.start()
        // 关键：被控端要先部署 scrcpy-server、申请录屏授权，首次可能要 30 秒以上，
        // 这段是在后台等 SCREEN_READY 的。以前从这里就开始数 25 秒，等于流还没建就先判死。
        // 现在先等握手就绪，再给 60 秒收帧。
        val readyDeadline = System.currentTimeMillis() + 150_000
        while (System.currentTimeMillis() < readyDeadline && !session.isReady && !session.failed) {
            Thread.sleep(400)
        }
        if (!session.isReady) println("      握手未完成（失败=${session.failed}）")
        val ok = session.isReady && latch.await(60, TimeUnit.SECONDS)
        session.stop(notify = true)
        engine.messageTap = null
        println("      $tag 帧：${if (ok) "已保存 ${outDir}/$tag.png（${session.width}x${session.height}）" else "60 秒没出图"}")
        Thread.sleep(1200)
        return ok
    }

    val shot1 = grab("before")
    if (shot1) println("[5] ✓ 屏幕流可用（真画面已落盘）") else {
        println("[5] ✗ 屏幕流没出图")
        engine.dataReport.forEach { (k, v) -> println("      数据流 $k → $v") }
    }

    // 下发控制指令：让手机打开指定应用
    if (openPkg.isNotBlank()) {
        val sent = engine.sendSysArg(target.id, "open_app", openPkg)
        println("[6] 下发打开 $openPkg：$sent")
        Thread.sleep(4_000)
        println("    手机回报状态：${engine.sysStateOf(target.id)?.toString() ?: "(无)"}  提示=${engine.sysMessage.ifBlank { "(空)" }}")
        val shot2 = grab("after-open")
        println("[7] ${if (shot2) "✓ 指令执行后画面已取回，可对比 before/after" else "✗ 指令后没取到画面"}")
    }

    engine.stop()
    println("[8] 结束，输出目录 $outDir")
}