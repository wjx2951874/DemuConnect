package core

import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * 多个自建中继里挑最快的那个。
 *
 * 为什么自己挑：iroh 的 `RelayMap` 只表示「有这些候选」，端点实际只挂一条 home relay，
 * 并不会按延迟选优。配了两台却不挑，等于抽签——抽到跨境劣化的那台整条链路就废了。
 *
 * 测法：对 http 候选发一个 `GET /` 并读首字节（真实往返，穿不过本地代理的「秒接」），
 * 对 https 候选退化为 TCP 握手时间。各测 3 次取最小值，谁小用谁。
 * 只比延迟不比带宽——带宽要传真实数据才有意义，那个交给用户在设置页手动指定。
 */
fun splitRelays(text: String): List<String> =
    text.split(',', '\n')
        .map { it.substringBefore('#').trim() }
        .filter { it.isNotEmpty() }
        .distinct()

fun pickFastestRelay(
    urls: List<String>,
    attempts: Int = 3,
    timeoutMs: Int = 1200,
): Pair<String?, Map<String, Int>> {
    if (urls.isEmpty()) return null to emptyMap()
    if (urls.size == 1) return urls.first() to emptyMap()

    val scores = ConcurrentHashMap<String, Int>()
    val threads = urls.map { url ->
        Thread({
            var best = Int.MAX_VALUE
            repeat(attempts) {
                val rtt = roundTrip(url, timeoutMs)
                if (rtt != null && rtt < best) best = rtt
            }
            if (best != Int.MAX_VALUE) scores[url] = best
        }, "relay-pick").apply {
            isDaemon = true
            start()
        }
    }
    threads.forEach { runCatching { it.join((timeoutMs.toLong() * attempts) + 500) } }

    return scores.minByOrNull { it.value }?.key to scores.toMap()
}

private data class RelayAddr(val host: String, val port: Int, val plain: Boolean)

private fun parse(url: String): RelayAddr? = runCatching {
    val uri = URI(url)
    val host = uri.host ?: return null
    val scheme = uri.scheme?.lowercase() ?: "https"
    val https = scheme == "https" || scheme == "wss"
    RelayAddr(host, if (uri.port > 0) uri.port else if (https) 443 else 80, !https)
}.getOrNull()

/** 一次往返的毫秒数；连不上返回 null。 */
private fun roundTrip(url: String, timeoutMs: Int): Int? {
    val addr = parse(url) ?: return null
    val started = System.nanoTime()
    return runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(addr.host, addr.port), timeoutMs)
            socket.soTimeout = timeoutMs
            if (addr.plain) {
                // 走一个真实请求，避免中间盒把 TCP 握手「秒接」导致所有候选都是 0ms
                socket.getOutputStream().write(
                    "GET / HTTP/1.1\r\nHost: ${addr.host}\r\nConnection: close\r\n\r\n".toByteArray()
                )
                socket.getInputStream().read()
            }
        }
        ((System.nanoTime() - started) / 1_000_000).toInt()
    }.getOrNull()
}
