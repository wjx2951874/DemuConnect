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
        println("登录失败：${account.lastError}")
        return
    }
    println("[1] 登录成功 ${store.id}")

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
        session.start()
        val ok = latch.await(25, TimeUnit.SECONDS)
        session.stop(notify = true)
        println("      $tag 帧：${if (ok) "已保存 ${outDir}/$tag.png（${session.width}x${session.height}）" else "25 秒没出图"}")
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