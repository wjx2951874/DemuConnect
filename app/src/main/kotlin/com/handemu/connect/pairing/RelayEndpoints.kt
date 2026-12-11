package com.handemu.connect.pairing

import java.net.InetSocketAddress
import java.net.Socket

/**
 * 一个中继端点（host:port）。
 */
data class RelayEndpoint(val host: String, val port: Int) {
    val address: InetSocketAddress get() = InetSocketAddress(host, port)
    override fun toString(): String = "$host:$port"
}

/**
 * 中继候选端点与主备选路。
 *
 * 列表顺序即主备：国内主（低延迟），香港备（大带宽兜底）。两端用同一份顺序，
 * 主台都不可达时才一起落到备台，避免两端各连一台、在中继上互相看不到。
 *
 * 注意：两台中继后端不共享配对状态，所以选路必须在两端保持一致——这里用固定
 * 主备顺序，而不是各自按延迟择优，保证同一时刻两端落在同一台。
 */
object RelayEndpoints {
    /** 配对共享口令：客户端连中继时校验，不是云账号密码。 */
    const val TOKEN = "be55628694d58da7"

    val candidates: List<RelayEndpoint> = listOf(
        RelayEndpoint("122.51.16.195", 8443), // 国内上海 · 主
        RelayEndpoint("47.86.39.70", 8443),    // 香港 · 备
    )

    /** 当前正在使用的端点；presence 建连时确定，运行期保持。 */
    @Volatile
    var active: RelayEndpoint = candidates.first()
        private set

    fun markActive(ep: RelayEndpoint) {
        active = ep
    }

    /** 按主备顺序返回第一个 TCP 可连通的端点；都不通返回 null。 */
    fun firstReachable(connectTimeoutMs: Int = 4_000): RelayEndpoint? {
        for (ep in candidates) {
            val ok = runCatching {
                Socket().use { it.connect(ep.address, connectTimeoutMs); true }
            }.getOrDefault(false)
            if (ok) return ep
        }
        return null
    }
}
