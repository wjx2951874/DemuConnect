package core

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 桌面端互通自测：两个独立 Engine 在本机真实走完配对与链路，
 * 任何一步失败都会打印具体断言，CI 里也跑这一个。
 */
fun main() {
    val results = mutableListOf<Pair<String, Boolean>>()
    fun check(name: String, ok: Boolean, detail: String = "") {
        results += name to ok
        println((if (ok) "PASS  " else "FAIL  ") + name + if (detail.isNotEmpty()) "  ($detail)" else "")
    }

    val dirA = File(System.getProperty("java.io.tmpdir"), "demu-selftest-a").apply { deleteRecursively(); mkdirs() }
    val dirB = File(System.getProperty("java.io.tmpdir"), "demu-selftest-b").apply { deleteRecursively(); mkdirs() }

    val storeA = Store(dirA)
    val storeB = Store(dirB)
    storeA.rename("电脑 A")
    storeB.rename("电脑 B")

    val engineA = Engine(storeA) {}
    val engineB = Engine(storeB) {}
    engineA.start()
    engineB.start()
    Thread.sleep(500)

    check("身份密钥 64 字节 SPKI", storeA.publicKey.isNotEmpty() && storeA.id.length == 16, "id=${storeA.id}")

    // ---- 配对：A 主动拨 B ----
    val target = DiscoveredPeer(storeB.id, storeB.name, storeB.publicKey, "127.0.0.1", engineB.port)
    engineA.pairWith(target)
    val pairLatch = CountDownLatch(1)
    repeat(50) {
        if (engineA.pairCode.isNotEmpty() && engineB.pairCode.isNotEmpty()) pairLatch.countDown()
        if (pairLatch.count > 0L) Thread.sleep(100)
    }
    val bothCodes = engineA.pairCode.isNotEmpty() && engineB.pairCode.isNotEmpty()
    check("双方都算出配对码", bothCodes, "A=${engineA.pairCode} B=${engineB.pairCode}")
    check("配对码一致", bothCodes && engineA.pairCode == engineB.pairCode, engineA.pairCode)

    // ---- 双向确认 ----
    engineA.confirmPairing()
    Thread.sleep(200)
    engineB.confirmPairing()
    Thread.sleep(1500)
    check("A 侧保存了对端", storeA.peers().any { it.id == storeB.id })
    check("B 侧保存了对端", storeB.peers().any { it.id == storeA.id })

    // ---- 链路：配对通道直接升级，应已在线 ----
    Thread.sleep(1200)
    val aSeesB = engineA.peers.firstOrNull { it.id == storeB.id }
    val bSeesA = engineB.peers.firstOrNull { it.id == storeA.id }
    check("A 看到 B 在线", aSeesB?.online == true, aSeesB?.link ?: "无")
    check("B 看到 A 在线", bSeesA?.online == true, bSeesA?.link ?: "无")

    // ---- 主动重连：A 用已保存地址再拨一次 B 的监听端口 ----
    engineA.connect(storeB.id)
    Thread.sleep(1200)
    check("重连后仍在链路", engineA.peers.firstOrNull { it.id == storeB.id }?.online == true)

    // ---- 剪贴板 ----
    var received = ""
    engineB.onClipboardReceived = { received = it }
    engineA.sendClipboard("宿舍记录本 12 月 11 日")
    Thread.sleep(1200)
    check("剪贴板 A→B", received == "宿舍记录本 12 月 11 日", received)
    var receivedBack = ""
    engineA.onClipboardReceived = { receivedBack = it }
    engineB.sendClipboard("回复：收到了")
    Thread.sleep(1200)
    check("剪贴板 B→A", receivedBack == "回复：收到了", receivedBack)

    // ---- 未配对设备冒充：用第三个身份直接发 LINK_HELLO ----
    val dirC = File(System.getProperty("java.io.tmpdir"), "demu-selftest-c").apply { deleteRecursively(); mkdirs() }
    val storeC = Store(dirC)
    val engineC = Engine(storeC) {}
    engineC.start()
    Thread.sleep(400)
    engineC.connect(storeB.id)
    Thread.sleep(1200)
    check("陌生设备无法接入 B", engineC.peers.firstOrNull { it.id == storeB.id }?.online != true)

    // ---- 账号同步：拿到云端公钥就能直接连，不用再扫码配对 ----
    val dirD = File(System.getProperty("java.io.tmpdir"), "demu-selftest-d").apply { deleteRecursively(); mkdirs() }
    val storeD = Store(dirD)
    storeD.rename("电脑 D")
    val engineD = Engine(storeD) {}
    engineD.start()
    Thread.sleep(400)

    val cloud = listOf(
        CloudDevice(
            id = storeB.id,
            name = "电脑 B",
            publicKey = storeB.publicKey,
            lastIp = "127.0.0.1",
            lastPort = engineB.port,
            pairedAt = System.currentTimeMillis(),
            node = engineB.irohNodeId.orEmpty(),
        ),
        // 云端表里可能有自己，必须跳过，否则会自己连自己
        CloudDevice(storeD.id, "电脑 D", storeD.publicKey, "127.0.0.1", engineD.port, 0, ""),
    )
    val added = engineD.importCloud(cloud)
    check("云端设备并入本地（并跳过自己）", added == 1 && storeD.peer(storeD.id) == null, "added=$added")
    check("云端设备标记来源为账号", storeD.peer(storeB.id)?.owner == "account")

    // 现实里 B 也会登录同账号并拉到 D 的记录（含 D 自己那条），双向认识才连得上
    engineB.importCloud(
        listOf(
            CloudDevice(storeD.id, "电脑 D", storeD.publicKey, "127.0.0.1", engineD.port, 0, ""),
        ),
    )

    var onlineByCloud = false
    repeat(40) {
        if (engineD.peers.firstOrNull { it.id == storeB.id }?.online == true) onlineByCloud = true
        if (!onlineByCloud) Thread.sleep(150)
    }
    check("账号互认后无需配对即建立链路", onlineByCloud)

    engineD.stop()
    engineA.stop()
    engineB.stop()
    engineC.stop()

    // 账号中心是外部依赖，默认不跑；设 DEMU_ONLINE_TEST=1 时验证错误分支
    if (System.getenv("DEMU_ONLINE_TEST") == "1") {
        val account = Account(storeC) {}
        val ok = account.login("probe@invalid.test", "wrong-password")
        check(
            "错误账号被拒绝并给出原因",
            !ok && account.lastError.contains("密码"),
            account.lastError,
        )
        check("未登录不同步设备", !account.syncDevices(storeA.peers()) && account.lastError.contains("登录"))
    }

    val passed = results.count { it.second }
    println("\n$passed / ${results.size} 项通过")
    if (passed != results.size) {
        results.filterNot { it.second }.forEach { println("未通过：${it.first}") }
        kotlin.system.exitProcess(1)
    }
    kotlin.system.exitProcess(0)
}