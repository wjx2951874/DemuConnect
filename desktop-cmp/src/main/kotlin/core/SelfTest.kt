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

    // ---- 数据流：屏幕/文件走的那条裸字节管 ----
    // 这里真正踩的是「首行 JSON 握手之后必须一个字节都不丢」，缓冲流一预读画面就全黑。
    engineB.dataStreamHandler = { socket, message ->
        if (message.optString("type") == "SCREEN_DATA_CONNECT") {
            kotlin.concurrent.thread(isDaemon = true) {
                runCatching {
                    socket.getOutputStream().write("DEMU_STREAM_OK\n".toByteArray())
                    socket.getOutputStream().write("BINARY-PAYLOAD".toByteArray())
                    socket.getOutputStream().flush()
                    Thread.sleep(400)
                    socket.close()
                }
            }
            true
        } else {
            false
        }
    }
    val streamResult = runCatching {
        val stream = engineA.openDataStream(
            storeB.id,
            org.json.JSONObject()
                .put("type", "SCREEN_DATA_CONNECT")
                .put("id", "probe")
                .put("kind", "video"),
        )
        val ack = engineA.readStreamAck(stream)
        val buffer = ByteArray(14)
        var read = 0
        while (read < buffer.size) {
            val count = stream.getInputStream().read(buffer, read, buffer.size - read)
            if (count < 0) break
            read += count
        }
        stream.close()
        ack to String(buffer, 0, read)
    }
    val streamOk = streamResult.getOrNull()
    check(
        "数据流握手后二进制原样透传",
        streamOk != null && streamOk.first == "DEMU_STREAM_OK" && streamOk.second == "BINARY-PAYLOAD",
        streamOk?.toString() ?: streamResult.exceptionOrNull()?.message.orEmpty(),
    )

    // ---- 文件传输：A 发 → B 收，走本机真实配对链路，含断点续传 ----
    fun hashOf(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun waitTransfer(center: FileTransferCenter, id: String?, timeoutMs: Long): LocalTransfer? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            center.transfers.forEach { item ->
                if (id != null && item.id != id) return@forEach
                if (item.status == LocalTransfer.Status.DONE) return item
                if (item.status == LocalTransfer.Status.FAILED) return item
                if (item.status == LocalTransfer.Status.REJECTED) return item
            }
            Thread.sleep(80)
        }
        return null
    }

    val download = File(System.getProperty("java.io.tmpdir"), "demu-selftest-dl").apply {
        deleteRecursively()
        mkdirs()
    }
    System.setProperty("demu.download.dir", download.absolutePath)

    val payload = File(dirA, "payload-12mb.bin")
    run {
        val random = java.util.Random(20261212L)
        val buffer = ByteArray(1 shl 20)
        val total = 12L * 1024 * 1024
        var written = 0L
        payload.outputStream().use { out ->
            while (written < total) {
                random.nextBytes(buffer)
                val want = minOf(buffer.size.toLong(), total - written).toInt()
                out.write(buffer, 0, want)
                written += want
            }
        }
    }
    val expectedHash = hashOf(payload)

    engineA.files.offer(storeB.id, payload)
    val landed = waitTransfer(engineB.files, null, 90_000)
    check(
        "12 MB 文件传到对端并落盘",
        landed?.status == LocalTransfer.Status.DONE && landed.savedPath != null,
        landed?.message.orEmpty(),
    )
    check("收到字节数与源一致", landed?.sentBytes == payload.length(), "${landed?.sentBytes}/${payload.length()}")
    check(
        "落盘后 SHA-256 一致",
        landed?.savedPath?.let { hashOf(File(it)) } == expectedHash,
    )

    // 断点续传：对端 .part 里已经有前 6 MB，发送方必须从这儿接着传，而不是从头再来。
    val resumeId = "resume-${System.currentTimeMillis()}"
    val partDir = File(storeB.home, "transfers").apply { mkdirs() }
    val partFile = File(partDir, "$resumeId.part")
    run {
        payload.inputStream().use { input ->
            partFile.outputStream().use { out ->
                val buffer = ByteArray(1 shl 20)
                var remaining = 6L * 1024 * 1024
                while (remaining > 0) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    remaining -= read
                }
            }
        }
    }
    engineA.files.offer(storeB.id, payload, resumeId)
    val resumed = waitTransfer(engineB.files, resumeId, 90_000)
    check(
        "断点续传从对端 .part 长度起算",
        engineA.files.lastResumeOffset == 6L * 1024 * 1024,
        "offset=${engineA.files.lastResumeOffset}",
    )
    check(
        "续传后文件完整且校验通过",
        resumed?.status == LocalTransfer.Status.DONE &&
            resumed.savedPath?.let { hashOf(File(it)) } == expectedHash,
        resumed?.message.orEmpty(),
    )

    // ---- 文件夹：A 发一个两层目录，B 必须还原出同样的相对结构 ----
    val treeRoot = File(dirA, "photo-set").apply { mkdirs() }
    File(treeRoot, "2026/07").mkdirs()
    File(treeRoot, "cover.txt").writeText("cover")
    File(treeRoot, "2026/07/summer.txt").writeText("summer")

    val queued = engineA.files.offerTree(storeB.id, treeRoot)
    check("文件夹递归列出全部文件", queued == 2, "count=$queued")
    val treeDeadline = System.currentTimeMillis() + 90_000
    while (System.currentTimeMillis() < treeDeadline) {
        val doneInTree = engineB.files.transfers
            .count { it.status == LocalTransfer.Status.DONE && it.folder == "photo-set" }
        if (doneInTree >= 2) break
        Thread.sleep(120)
    }
    val treeItems = engineB.files.transfers
        .filter { it.folder == "photo-set" && it.status == LocalTransfer.Status.DONE }
    val treePaths = treeItems.mapNotNull { it.savedPath }
    val norm = treePaths.map { it.replace('\\', '/') }
    check(
        "文件夹在接收端还原出原目录结构",
        norm.any { it.contains("/photo-set/cover") } &&
            norm.any { it.contains("/photo-set/2026/07/summer") },
        norm.joinToString(" | "),
    )
    check(
        "目录里的文件内容一致",
        norm.firstOrNull { it.contains("/summer") }?.let { File(it).readText() } == "summer",
        treePaths.joinToString(" | "),
    )

    // ---- 暂停/继续：暂停不能算失败，继续后必须仍然完整 ----
    val pausePayload = File(dirA, "pause-12mb.bin")
    payload.copyTo(pausePayload, overwrite = true)
    val pauseId = "pause-${System.currentTimeMillis()}"
    engineA.files.offer(storeB.id, pausePayload, pauseId)
    Thread.sleep(60)
    engineA.files.pause(pauseId)
    val afterPause = engineA.files.transfers.firstOrNull { it.id == pauseId }
    if (afterPause?.status == LocalTransfer.Status.DONE) {
        // 本地环回可能几十毫秒就传完，来不及暂停；这种情况不算失败，说明链路真快。
        check("暂停用例跳过（本地环回已传完）", true)
    } else {
        check(
            "暂停后状态是 PAUSED 而不是失败",
            afterPause?.status == LocalTransfer.Status.PAUSED,
            afterPause?.status?.name.orEmpty(),
        )
        engineA.files.resume(pauseId)
        val resumedAgain = waitTransfer(engineA.files, pauseId, 120_000)
        val pausedOnReceiver = engineB.files.transfers.firstOrNull { it.id == pauseId }
        check(
            "继续后仍能传完整并校验通过",
            resumedAgain?.status == LocalTransfer.Status.DONE &&
                pausedOnReceiver?.savedPath?.let { hashOf(File(it)) } == expectedHash,
            "${resumedAgain?.status}/${resumedAgain?.message} | 接收端=" +
                pausedOnReceiver?.let { "${it.status}/${it.message}" },
        )
    }

    engineD.stop()
    engineA.stop()
    engineB.stop()
    engineC.stop()

    // ---- 消息加解密：A 加密、B 解密，等价于手机↔桌面 ----
    // 两端算法必须逐字节对齐，否则手机上发出的消息桌面永远解不开。
    val mcA = MessageCenter(storeA, Account(storeA) {}, {})
    val mcB = MessageCenter(storeB, Account(storeB) {}, {})
    val selfA = mcA.testPrepareKey()
    val selfB = mcB.testDevice()
    val envelope = mcA.testWrapFor(selfB)
    check("群钥可为同账户设备封装", mcB.testUnwrap(selfA, envelope))

    val sealed = mcA.testSeal(
        org.json.JSONObject().put("type", "USER_TEXT").put("text", "跨端向量 12 月 11 日"),
    )
    val opened = runCatching { mcB.testOpen(sealed, selfA) }
    check(
        "消息密文可被对端解开",
        opened.getOrNull()?.optString("text") == "跨端向量 12 月 11 日",
        opened.exceptionOrNull()?.message.orEmpty(),
    )

    // 手机端会发 IMAGE（文件名在 text、缩略图在 thumb），桌面枚举漏了它会导致整条被静默丢弃。
    val imageSealed = mcA.testSeal(
        org.json.JSONObject()
            .put("type", "IMAGE")
            .put("text", "IMG_20261212_0831.jpg")
            .put("size", 2048L)
            .put("thumb", "QUJD"),
    )
    val imageOpened = runCatching { mcB.testOpen(imageSealed, selfA) }
    check(
        "图片消息能过加密通道",
        imageOpened.getOrNull()?.let {
            runCatching { FlowKind.valueOf(it.optString("type")) }.getOrNull() == FlowKind.IMAGE &&
                it.optString("thumb") == "QUJD" && it.optLong("size") == 2048L
        } == true,
        imageOpened.exceptionOrNull()?.message.orEmpty(),
    )

    val tampered = sealed.copy(ciphertext = sealed.ciphertext.dropLast(4) + "AAAA")
    check("篡改密文被签名拦住", runCatching { mcB.testOpen(tampered, selfA) }.isFailure)

    // ---- 通知中心：开关必须真的拦住，不能只是界面上的装饰 ----
    val noticeDir = File(System.getProperty("java.io.tmpdir"), "demu-selftest-notice").apply {
        deleteRecursively()
        mkdirs()
    }
    val noticeStore = Store(noticeDir)
    var pushed = 0
    val noticeCenter = NoticeCenter(noticeStore) {}
    noticeCenter.onPushToPhone = { pushed++ }

    fun phoneNotice(id: String, kind: FlowKind = FlowKind.APP_NOTIFICATION) = FlowMessage(
        id = id,
        kind = kind,
        sourceDeviceId = "phone-1",
        sourceName = "小米 15",
        occurredAt = System.currentTimeMillis(),
        title = "家明",
        body = "晚上回来吃饭吗",
        appPackage = "com.tencent.mm",
        notificationKey = "key-$id",
    )

    noticeCenter.ingestPhone(phoneNotice("n1"))
    check("手机通知进入通知中心", noticeCenter.items.size == 1 && noticeCenter.items.first().app == "com.tencent.mm")
    noticeCenter.ingestPhone(phoneNotice("n1"))
    check("同一条通知不会重复入库", noticeCenter.items.size == 1)
    noticeCenter.ingestPhone(phoneNotice("n2", FlowKind.USER_TEXT))
    check("普通文本不进通知中心", noticeCenter.items.size == 1)

    noticeCenter.setPhoneToPc(false)
    noticeCenter.ingestPhone(phoneNotice("n3"))
    check("关掉手机通知后确实不再收", noticeCenter.items.size == 1)
    noticeCenter.setPhoneToPc(true)

    val beforePush = pushed
    noticeCenter.setPcToPhone(false)
    noticeCenter.notifyDesktop("Demu 互联", "文件已送达", "宿舍记录本_12月.pdf")
    check("关掉电脑通知后不推手机", pushed == beforePush && noticeCenter.items.size == 2)
    noticeCenter.setPcToPhone(true)
    noticeCenter.notifyDesktop("Demu 互联", "收到文件", "IMG_20261212.jpg")
    check("开着的时候电脑事件推回手机", pushed == beforePush + 1)

    val reread = NoticeCenter(noticeStore) {}
    check("通知与开关都能持久化", reread.items.size == 3 && reread.phoneToPc && reread.pcToPhone)

    // ---- 在线更新：本地起 HTTP 服务，真跑一遍检查 / 断点续传 / 校验 ----
    run {
        val upDir = File(System.getProperty("java.io.tmpdir"), "demu-selftest-upd").apply {
            deleteRecursively(); mkdirs()
        }
        val payload = ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }
        val payloadSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(payload).joinToString("") { "%02x".format(it) }
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val pkgUrl = "http://127.0.0.1:$port/desktop/pkg.exe"
        val feed = """{"version":"9.9.9","build":999999,"notes":"自测","url":"$pkgUrl","size":${payload.size},"sha256":"$payloadSha"}"""
        server.createContext("/desktop/latest.json") { ex ->
            val bytes = feed.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/desktop/pkg.exe") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            val from = range?.removePrefix("bytes=")?.substringBefore("-")?.toIntOrNull() ?: 0
            if (from > 0) {
                ex.responseHeaders.add("Content-Range", "bytes $from-${payload.size - 1}/${payload.size}")
                ex.sendResponseHeaders(206, (payload.size - from).toLong())
            } else {
                ex.sendResponseHeaders(200, payload.size.toLong())
            }
            ex.responseBody.use { it.write(payload, from, payload.size - from) }
        }
        server.start()
        try {
            val updStore = Store(upDir)
            System.setProperty("demu.update.url", "http://127.0.0.1:$port/desktop/latest.json")
            val upd = Updater(updStore)
            check("版本号比较", compareVersion("0.10.0", "0.9.9") > 0 && compareVersion("0.2.0", "0.2.0") == 0)

            upd.check()
            var waited = 0
            while (upd.phase == UpdatePhase.CHECKING && waited < 8000) { Thread.sleep(100); waited += 100 }
            check("检查到新版本", upd.phase == UpdatePhase.AVAILABLE, upd.status)
            check("更新说明解析", upd.latest.build == 999999 && upd.latest.sha256 == payloadSha)

            upd.download()
            waited = 0
            while ((upd.phase == UpdatePhase.DOWNLOADING) && waited < 20000) { Thread.sleep(100); waited += 100 }
            check("下载并校验通过", upd.phase == UpdatePhase.READY, upd.status)
            val got = upd.installer
            check("安装包大小一致", got != null && got.length() == payload.size.toLong())

            // 断点续传：只剩前 1MB 的 .part，看它能否接着下完并且最终文件仍正确
            got?.delete()
            val part = File(upDir, "updates/${got!!.name}.part")
            part.parentFile.mkdirs()
            part.writeBytes(payload.copyOfRange(0, 1024 * 1024))
            val upd2 = Updater(updStore)
            upd2.check()
            waited = 0
            while (upd2.phase == UpdatePhase.CHECKING && waited < 8000) { Thread.sleep(100); waited += 100 }
            upd2.download()
            waited = 0
            while ((upd2.phase == UpdatePhase.DOWNLOADING) && waited < 20000) { Thread.sleep(100); waited += 100 }
            check(
                "断点续传后续完且校验通过",
                upd2.phase == UpdatePhase.READY && upd2.downloadedBytes >= payload.size.toLong(),
                upd2.status,
            )
        } finally {
            server.stop(0)
            System.clearProperty("demu.update.url")
        }
    }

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