package com.handemu.connect.pairing

import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * 多个自建中继里挑最快的那个（与桌面端 core/RelayPick.kt 同一套策略）。
 *
 * iroh 的 RelayMap 只表示「有这些候选」，实际只挂一条 home relay，不按延迟选优。
 * 配置里填了多台却不挑，等于抽签抽到跨境劣化线路。
 */
object RelayPick {

    fun split(text: String): List<String> = splitRelays(text)

    fun fastest(urls: List<String>, attempts: Int = 3, timeoutMs: Int = 1200): Pair<String?, Map<String, Int>> =
        pickFastestRelay(urls, attempts, timeoutMs)
}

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
