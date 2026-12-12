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
    // 持续收帧秒数：设了它就统计真实帧率，用来判断画面是「一张静止图」还是「在动」
    val watchSeconds = System.getenv("DEMU_E2E_SECONDS")?.toIntOrNull() ?: 0

    fun grab(tag: String): Boolean {
        val session = ScreenSession(engine, target.id, target.name)
        val latch = CountDownLatch(1)
        var saved = false
        val counter = java.util.concurrent.atomic.AtomicInteger(0)
        session.onFrame = { image ->
            counter.incrementAndGet()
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
        if (ok && watchSeconds > 0) {
            // 从出第一帧开始重新计数，采 watchSeconds 秒
            val base = counter.get()
            val t0 = System.currentTimeMillis()
            Thread.sleep(watchSeconds * 1000L)
            val got = counter.get() - base
            val secs = (System.currentTimeMillis() - t0) / 1000.0
            val fps = got / secs
            println("      实时帧率：${"%.1f".format(fps)} fps（${watchSeconds}s 内收到 $got 帧）")
            // 存两张间隔图，肉眼确认画面是否在变
            val laterFile = File(outDir, "$tag-later.png")
            session.onFrame = { image -> runCatching { ImageIO.write(image, "png", laterFile) } }
            Thread.sleep(700)
            val same = laterFile.exists() &&
                laterFile.readBytes().contentEquals(File(outDir, "$tag.png").readBytes())
            println("      间隔 0.7s 两帧${if (same) "完全一致（画面静止）" else "不同（画面在动）"}")
        }
        session.stop(notify = true)
        engine.messageTap = null
        println("      $tag 帧：${if (ok) "已保存 ${outDir}/$tag.png（${session.width}x${session.height}）" else "60 秒没出图"}")
        Thread.sleep(1200)
        return ok
    }

    // 控制探针：验证「真的能点、能息屏」，而不是只有画面
    if (System.getenv("DEMU_E2E_CONTROLS") != null) {
        val session = ScreenSession(engine, target.id, target.name)
        var last: java.awt.image.BufferedImage? = null
        val frames = java.util.concurrent.atomic.AtomicInteger(0)
        session.onFrame = { image ->
            last = image
            frames.incrementAndGet()
        }
        session.onStatus = { text, bad -> println("      控制探针：$text${if (bad) "（失败）" else ""}") }
        engine.messageTap = { _, m -> session.onMessage(m) }
        session.start()
        val dl = System.currentTimeMillis() + 150_000
        while (System.currentTimeMillis() < dl && !session.isReady && !session.failed) Thread.sleep(400)

        fun shot(name: String): ByteArray? {
            // 等一帧新的，避免拿到上一动作的残留
            val base = frames.get()
            val waitEnd = System.currentTimeMillis() + 6_000
            while (System.currentTimeMillis() < waitEnd && frames.get() == base) Thread.sleep(80)
            val img = last ?: return null
            val file = File(outDir, "$name.png")
            runCatching { ImageIO.write(img, "png", file) }
            return runCatching { file.readBytes() }.getOrNull()
        }

        if (session.isReady) {
            val a = shot("c0-idle")
            // 1) 返回键：真实按键注入
            session.key(4)
            Thread.sleep(900)
            val b = shot("c1-after-back")
            println("      按键注入：${if (a != null && b != null && !a.contentEquals(b)) "画面响应了✓" else "画面没变化（可能是桌面本身没得退）"}")

            // 2) 息屏：协议 1=开 0=关
            session.setDisplayPower(false)
            Thread.sleep(1800)
            val c = shot("c2-screen-off")
            println("      息屏：${if (b != null && c != null && !b.contentEquals(c)) "屏幕已变化✓" else "画面没变化"}，displayOn=${session.displayOn}")

            // 3) 触摸点击：点屏幕中心
            session.setDisplayPower(true)
            Thread.sleep(1200)
            val cx = session.width / 2f
            val cy = session.height / 2f
            session.touch(0, cx, cy)
            Thread.sleep(80)
            session.touch(1, cx, cy)
            Thread.sleep(900)
            val d = shot("c3-after-tap")
            println("      触摸注入：${if (c != null && d != null && !c.contentEquals(d)) "画面有反应✓" else "画面无变化"}（点击坐标 ${cx.toInt()},${cy.toInt()}）")

            // 4) 帧率：静止画面编码器本来就不发帧，必须制造运动才是真实上限
            val base = frames.get()
            val t0 = System.currentTimeMillis()
            if (System.getenv("DEMU_E2E_MOTION") != null) {
                // 在屏幕中上部来回拖动，持续产生画面变化
                val y = session.height * 0.35f
                var goingRight = true
                while (System.currentTimeMillis() - t0 < 3000) {
                    val x = if (goingRight) session.width * 0.25f else session.width * 0.75f
                    session.touch(2, x, y) // ACTION_MOVE
                    goingRight = !goingRight
                    Thread.sleep(40)
                }
                session.touch(1, session.width * 0.25f, y) // 抬手
            } else {
                Thread.sleep(2000)
            }
            val fps = (frames.get() - base) * 1000.0 / (System.currentTimeMillis() - t0)
            println("      实时帧率：${"%.1f".format(fps)} fps")
            println("      音频：${session.audio?.let { "已建立（muted=${it.muted}）" } ?: "对方未开音频流"}")
        } else {
            println("      控制探针：握手没完成，跳过")
        }
        session.setDisplayPower(true)
        session.stop(notify = true)
        engine.messageTap = null
        Thread.sleep(1200)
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