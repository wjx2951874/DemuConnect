package tools

import core.Account
import core.CloudDevice
import core.Engine
import core.PairedPeer
import core.Store

/**
 * 无界面远程诊断：登录账号 → 登记本机 → 拉设备 → 持续拨号 → 打印每段链路的结果。
 *
 * 桌面端判"离线"只看 P2P 有没有握上手，用户在自己电脑上只能看到一句"离线"，
 * 分不清是手机没跑、端口记错、被防火墙挡了还是中继没走通。这里把四段分开打出来。
 *
 * 用法：
 *   DEMU_DIAG_USER=xxx DEMU_DIAG_PASS=yyy DEMU_DIAG_ROUNDS=10 gradle diagnose
 */
fun main() {
    val user = System.getenv("DEMU_DIAG_USER").orEmpty()
    val pass = System.getenv("DEMU_DIAG_PASS").orEmpty()
    if (user.isBlank() || pass.isBlank()) {
        println("缺少 DEMU_DIAG_USER / DEMU_DIAG_PASS")
        return
    }

    val store = Store()
    println("[0] 本机 deviceId=${store.id} name=${store.name} home=${store.home}")

    val account = Account(store) {}
    println("[1] 登录 $user …")
    if (!account.login(user, pass)) {
        println("    登录失败：${account.lastError.ifBlank { "未知原因" }}")
        return
    }
    println("    登录成功 token=${account.token.take(12)}… user=${account.user}")

    val cloud = account.listDevices()
    println("[2] 账号里有 ${cloud.size} 台设备")
    cloud.forEach {
        println("    · ${it.name}  id=${it.id}  node=${it.node.take(20).ifBlank { "(空)" }}  ip=${it.lastIp}:${it.lastPort}")
    }

    val engine = Engine(store) {}
    engine.start()

    // 关键一步：手机端握手只认「账号设备表里出现过、公钥对得上」的设备。
    // 本机不登记，中继配对能成功，但握手第一句就被掐断（服务器日志表现为 0 bytes）。
    // /api/devices 是全量覆盖，必须把账号现有设备一起带上，否则会抹掉手机和电脑。
    val me = CloudDevice(
        id = store.id,
        name = store.name,
        publicKey = store.publicKey,
        lastIp = "",
        lastPort = engine.port,
        pairedAt = 0L,
        node = "",
    )
    val others = cloud.filter { it.id != store.id }
    val registered = account.syncDevices(
        peers = others.map {
            PairedPeer(
                id = it.id, name = it.name, publicKey = it.publicKey,
                lastIp = it.lastIp, lastPort = it.lastPort, node = it.node, pairedAt = it.pairedAt,
            )
        },
        self = me,
    )
    println("[2.5] 把自己登记进账号：$registered（账号现有 ${others.size + 1} 台）")

    engine.importCloud(cloud)
    Thread.sleep(1200)
    println("[3] 导入后本地设备 ${engine.peers.size} 台")
    engine.peers.forEach { println("    · ${it.name} online=${it.online} link=${it.link}") }

    val rounds = System.getenv("DEMU_DIAG_ROUNDS")?.toIntOrNull() ?: 9
    println("[4] 持续拨号：$rounds 轮，每轮 15 秒（手机要重新同步账号表才认本机）")
    var online = 0
    repeat(rounds) { round ->
        others.forEach { d -> engine.connect(d.id) }
        repeat(5) { i ->
            Thread.sleep(3000)
            val st = engine.peers.filter { it.id != store.id }
                .joinToString(" | ") { "${it.name}=${if (it.online) "在线(${it.link})" else "离线"}" }
            println("    第${round + 1}轮 ${(i + 1) * 3}s: $st")
        }
        online = engine.peers.count { it.id != store.id && it.online }
        if (online > 0) {
            println("    ✓ 已连通 $online 台，提前结束")
            return@repeat
        }
    }

    println("[5] 拨号结论（USB / 局域网 / 中继 / iroh 分开看）")
    if (engine.dialReport.isEmpty()) println("    （没有任何失败记录）")
    engine.dialReport.forEach { (k, v) -> println("    $k → $v") }
    println("    中继在线状态：${engine.relayState.ifBlank { "(未连上)" }}")

    val live = engine.peers.filter { it.id != store.id && it.online }
    println("[6] 当前可直连设备：${live.size} 台")
    live.forEach { println("    · ${it.name} 经 ${it.link}，ip=${it.ip}") }

    engine.stop()
    println("[7] 结束")
}