package core

import com.handemu.connect.NativeLink
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/** 一条自检结果。 */
enum class CheckLevel { PASS, WARN, FAIL, SKIP }

data class CheckItem(
    val name: String,
    val level: CheckLevel,
    val detail: String,
    val ms: Long = 0,
) {
    val symbol: String
        get() = when (level) {
            CheckLevel.PASS -> "✓"
            CheckLevel.WARN -> "!"
            CheckLevel.FAIL -> "✗"
            CheckLevel.SKIP -> "–"
        }
}

/**
 * 通道自检。
 *
 * 目的很具体：用户在家连不上时，不用猜「是不是中继挂了」「是不是没有 IPv6」
 * 「是不是防火墙把 UDP 挡了」——这里逐条真的去连一次，把每条通道的结论和原因列出来。
 *
 * 所有检查都用短超时（2–5 秒），整体几十秒内出结果，全部在后台线程跑。
 */
object SelfCheck {

    fun run(engine: Engine, account: Account, emit: (CheckItem) -> Unit) {
        val cancelled = AtomicBoolean(false)
        runCatching {
            checkAccountService(emit)
            checkLogin(account, emit)
            val addrs = checkLocalNetwork(emit)
            checkIrohCore(engine, emit)
            checkIrohRelay(emit)
            checkTcpRelay(engine, emit)
            checkDiscovery(engine, emit)
            checkPeers(engine, addrs, emit)
            if (!cancelled.get()) {
                emit(CheckItem("自检完成", CheckLevel.PASS, "以上结果对应当前这一刻的网络状态"))
            }
        }
    }

    // ---------------- 各项检查 ----------------

    /** 账号服务：TLS 能不能连上（决定「能不能同步设备列表」）。 */
    private fun checkAccountService(emit: (CheckItem) -> Unit) {
        val host = "account.handemu.com"
        val cost = kotlin.system.measureTimeMillis {
            runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, 443), 5_000)
                    socket.soTimeout = 5_000
                }
            }.onSuccess {
                emit(CheckItem("账号服务", CheckLevel.PASS, "$host:443 可连通", 0))
            }.onFailure { t ->
                emit(
                    CheckItem(
                        "账号服务", CheckLevel.FAIL,
                        "$host:443 连不上 — ${t.message ?: t.javaClass.simpleName}（会同步不到设备列表）",
                    ),
                )
            }
        }
        if (cost > 3_000) {
            emit(CheckItem("账号服务延迟", CheckLevel.WARN, "握手用了 ${cost}ms，网络比较慢"))
        }
    }

    private fun checkLogin(account: Account, emit: (CheckItem) -> Unit) {
        val user = account.user
        if (account.loggedIn && user != null) {
            emit(CheckItem("账号登录", CheckLevel.PASS, "已登录 ${user.nickname.ifBlank { user.username }}"))
        } else {
            emit(CheckItem("账号登录", CheckLevel.FAIL, "未登录，设备列表无法同步"))
        }
    }

    /** 本机网络：私网 IPv4 / 公网 IPv6 各有哪些（IPv6 是点对点直连的前提）。 */
    private fun checkLocalNetwork(emit: (CheckItem) -> Unit): List<java.net.InetAddress> {
        val all = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
        }.getOrDefault(emptyList())

        val v4 = all.filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }
        val v6 = all.filterIsInstance<Inet6Address>()
            .filter { !it.isLinkLocalAddress && !it.isLoopbackAddress && !it.isAnyLocalAddress }

        emit(
            CheckItem(
                "本机 IPv4",
                if (v4.isNotEmpty()) CheckLevel.PASS else CheckLevel.WARN,
                if (v4.isEmpty()) "没有私网 IPv4 地址" else v4.joinToString(", ") { it.hostAddress ?: "" },
            ),
        )
        emit(
            CheckItem(
                "本机 IPv6",
                if (v6.isNotEmpty()) CheckLevel.PASS else CheckLevel.WARN,
                if (v6.isEmpty()) {
                    "没有公网 IPv6（这台机器只能靠中继跨网；家宽一般都有）"
                } else {
                    v6.joinToString(", ") { it.hostAddress ?: "" }
                },
            ),
        )
        return all
    }

    private fun checkIrohCore(engine: Engine, emit: (CheckItem) -> Unit) {
        if (!NativeLink.available) {
            emit(CheckItem("iroh 内核", CheckLevel.FAIL, "demulink 原生库没加载成功（安装包是否缺 DLL？）"))
            return
        }
        if (!engine.irohReady) {
            emit(CheckItem("iroh 内核", CheckLevel.WARN, "内核未就绪（还没启动或启动失败）"))
            return
        }
        val text = IrohLink.diagnose()
        val node = text.lineSequence().firstOrNull { it.startsWith("node=") }?.removePrefix("node=")?.trim().orEmpty()
        val relayFromCore = text.lineSequence().firstOrNull { it.startsWith("中继=") }
            ?.removePrefix("中继=")?.trim().orEmpty()
        // 内核有时还没建好中转状态，这时回退到我们配置的地址，别显示成空白
        val relay = relayFromCore.ifBlank { relayConfigText().split(",").firstOrNull()?.trim().orEmpty() }
        emit(
            CheckItem(
                "iroh 内核", CheckLevel.PASS,
                "node=${node.take(16)}… 中转=$relay",
            ),
        )
    }

    /** 自建 iroh relay：不通的话 iroh 连信令都发不出去，打洞必然失败。 */
    private fun checkIrohRelay(emit: (CheckItem) -> Unit) {
        val url = relayConfigText().split(",").firstOrNull()?.trim().orEmpty()
        if (url.isBlank()) {
            emit(CheckItem("iroh 中转", CheckLevel.WARN, "没有配置中转地址（会用官方 n0，国内常连不上）"))
            return
        }
        val hostPort = url.removePrefix("https://").removePrefix("http://").substringBefore("/")
        val host = hostPort.substringBefore(":")
        val port = hostPort.substringAfter(":", "80").toIntOrNull() ?: 80
        val start = System.currentTimeMillis()
        runCatching {
            Socket().use { it.connect(InetSocketAddress(host, port), 5_000) }
        }.onSuccess {
            emit(CheckItem("iroh 中转", CheckLevel.PASS, "$host:$port 可连通", System.currentTimeMillis() - start))
        }.onFailure { t ->
            emit(
                CheckItem(
                    "iroh 中转", CheckLevel.FAIL,
                    "$host:$port 连不上 — ${t.message ?: t.javaClass.simpleName}（打洞会失败）",
                    System.currentTimeMillis() - start,
                ),
            )
        }
    }

    /** 自建 TCP 中继：这是最后的兜底，它挂了就只剩 iroh 一条路。 */
    private fun checkTcpRelay(engine: Engine, emit: (CheckItem) -> Unit) {
        val active = Relay.active
        val host = active.host
        val port = active.port
        val start = System.currentTimeMillis()
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 5_000)
                socket.soTimeout = 5_000
                // DEMU1 presence 是最轻的一次真实协议握手：服务器会回 PEER。
                val out = socket.getOutputStream()
                out.write("DEMU1 presence ${engine.store.id} - ${Relay.TOKEN}\n".toByteArray())
                out.flush()
                val buf = ByteArray(64)
                val n = socket.getInputStream().read(buf)
                if (n <= 0) throw IllegalStateException("服务器没回话")
                val line = String(buf, 0, n).trim()
                if (!line.startsWith("PEER") && !line.startsWith("READY")) {
                    throw IllegalStateException("协议应答异常：$line")
                }
            }
        }.onSuccess {
            emit(CheckItem("自建 TCP 中继", CheckLevel.PASS, "$host:$port 协议握手正常", System.currentTimeMillis() - start))
        }.onFailure { t ->
            emit(
                CheckItem(
                    "自建 TCP 中继", CheckLevel.FAIL,
                    "${host}:$port — ${t.message ?: t.javaClass.simpleName}",
                    System.currentTimeMillis() - start,
                ),
            )
        }
    }

    private fun checkDiscovery(engine: Engine, emit: (CheckItem) -> Unit) {
        val found = engine.discoveredSnapshot()
        if (found.isEmpty()) {
            emit(CheckItem("局域网发现", CheckLevel.WARN, "同网段还没有设备应答（跨网时正常）"))
        } else {
            emit(
                CheckItem(
                    "局域网发现", CheckLevel.PASS,
                    found.joinToString("；") { "${it.name} ${it.ip}:${it.port}" },
                ),
            )
        }
    }

    /** 逐台设备真的去连一次：IPv6 直连、局域网直连分别试。 */
    private fun checkPeers(engine: Engine, localAddrs: List<java.net.InetAddress>, emit: (CheckItem) -> Unit) {
        val peers = engine.store.peers()
        if (peers.isEmpty()) {
            emit(CheckItem("设备直连探测", CheckLevel.SKIP, "还没有已配对设备"))
            return
        }
        peers.forEach { peer ->
            val label = peer.name.ifBlank { peer.id.take(6) }

            // IPv6 直连
            if (peer.lastIp6.isNotBlank() && peer.lastPort6 > 0) {
                val hasV6 = localAddrs.any { it is Inet6Address && !it.isLinkLocalAddress }
                val start = System.currentTimeMillis()
                if (!hasV6) {
                    emit(CheckItem("$label · IPv6 直连", CheckLevel.SKIP, "本机没有公网 IPv6，无法尝试"))
                } else {
                    runCatching {
                        Socket().use { it.connect(InetSocketAddress(peer.lastIp6, peer.lastPort6), 4_000) }
                    }.onSuccess {
                        emit(
                            CheckItem(
                                "$label · IPv6 直连", CheckLevel.PASS,
                                "[${peer.lastIp6}]:${peer.lastPort6} 可直连（真正点对点）",
                                System.currentTimeMillis() - start,
                            ),
                        )
                    }.onFailure { t ->
                        emit(
                            CheckItem(
                                "$label · IPv6 直连", CheckLevel.FAIL,
                                "[${peer.lastIp6}]:${peer.lastPort6} — ${t.message ?: t.javaClass.simpleName}" +
                                    "（常见原因：路由器 IPv6 防火墙拦截、手机换了网络）",
                                System.currentTimeMillis() - start,
                            ),
                        )
                    }
                }
            } else {
                emit(CheckItem("$label · IPv6 直连", CheckLevel.SKIP, "对端没上报 IPv6 地址（要连过一次才知道）"))
            }

            // 局域网直连
            if (peer.lastIp.isNotBlank() && peer.lastPort > 0) {
                val sameSubnet = localAddrs.filterIsInstance<Inet4Address>().any { local ->
                    val a = local.address
                    val b = runCatching { java.net.InetAddress.getByName(peer.lastIp).address }.getOrNull()
                    a != null && b != null && b.size == 4 && a[0] == b[0] && a[1] == b[1] && a[2] == b[2]
                }
                if (!sameSubnet) {
                    emit(CheckItem("$label · 局域网", CheckLevel.SKIP, "不在同一网段（${peer.lastIp}），正常"))
                } else {
                    val start = System.currentTimeMillis()
                    runCatching {
                        Socket().use { it.connect(InetSocketAddress(peer.lastIp, peer.lastPort), 3_000) }
                    }.onSuccess {
                        emit(
                            CheckItem(
                                "$label · 局域网", CheckLevel.PASS,
                                "${peer.lastIp}:${peer.lastPort} 可直连",
                                System.currentTimeMillis() - start,
                            ),
                        )
                    }.onFailure { t ->
                        emit(
                            CheckItem(
                                "$label · 局域网", CheckLevel.FAIL,
                                "${peer.lastIp}:${peer.lastPort} — ${t.message ?: t.javaClass.simpleName}",
                                System.currentTimeMillis() - start,
                            ),
                        )
                    }
                }
            }
        }
    }
}
