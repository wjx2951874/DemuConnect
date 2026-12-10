package com.handemu.connect.pairing

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

/**
 * 挑“真正能用来互相连”的地址。
 *
 * 之前直接拿「当前默认网络的第一条地址」，结果装了 Tailscale 的手机把
 * 100.64/10 的 Tailscale 地址报成了自己的 IP，界面上也就显示成 100.87.x.x，
 * 对端拿着这个地址直连当然连不上（那是 Tailscale 自己的虚拟网段）。
 * IPv6 同理，fe80:: 开头的链路本地地址一报出去，对面根本没法用。
 */
object NetAddresses {

    /** 虚拟网卡一律不参与直连：包会绕进 VPN，或者干脆是假地址。 */
    private val VPN_PREFIX = listOf("tun", "tap", "tailscale", "ppp", "ipsec", "wg", "utun", "clat")

    private fun usable(network: NetworkInterface): Boolean {
        if (!network.isUp || network.isLoopback) return false
        val name = network.name?.lowercase().orEmpty()
        return VPN_PREFIX.none { name.startsWith(it) }
    }

    /** 是不是同一局域网里能直接拨的私有地址（用来判断值不值得从 P2P 降回局域网）。 */
    fun isPrivate(ip: String): Boolean {
        if (ip.isBlank()) return false
        val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return false
        val a = parts[0]
        val b = parts[1]
        return when {
            a == 192 && b == 168 -> true
            a == 10 -> true
            a == 172 && b in 16..31 -> true
            a == 100 && b in 64..127 -> false // 运营商大内网 / Tailscale，不算同一局域网
            else -> false
        }
    }

    /** 对方这个 IPv4 是不是和本机某个局域网地址在同一段（/24），同段才值得当场切局域网。 */
    fun sameSubnet(ip: String): Boolean {
        if (!isPrivate(ip)) return false
        val prefix = ip.split('.').take(3).joinToString(".")
        return lanIPv4().any { mine -> mine.split('.').take(3).joinToString(".") == prefix }
    }

    private fun isCarrierNatOrVirtual(ip: String): Boolean {
        // 100.64/10：运营商大内网与 Tailscale 共用这一段，直连语义上不可信
        if (ip.startsWith("100.")) {
            val second = ip.split('.').getOrNull(1)?.toIntOrNull() ?: -1
            if (second in 64..127) return true
        }
        return ip.startsWith("169.254.") || ip.startsWith("0.") || ip == "127.0.0.1"
    }

    /** 局域网 IPv4，私有网段排前面（同 Wi-Fi 直连优先用它）。 */
    fun lanIPv4(): List<String> {
        val found = runCatching {
            java.util.Collections.list(NetworkInterface.getNetworkInterfaces())
                .filter { usable(it) }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }
                .filter { !isCarrierNatOrVirtual(it) }
                .distinct()
        }.getOrDefault(emptyList())
        fun rank(ip: String): Int = when {
            ip.startsWith("192.168.") -> 0
            ip.startsWith("10.") -> 1
            ip.startsWith("172.") -> 2
            else -> 3
        }
        return found.sortedBy { rank(it) }
    }

    /** 公网可路由的 IPv6（跳过 fe80 链路本地与 fc00::/7 私有段）。 */
    fun globalIPv6(): List<String> {
        return runCatching {
            java.util.Collections.list(NetworkInterface.getNetworkInterfaces())
                .filter { usable(it) }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet6Address>()
                .mapNotNull { it.hostAddress?.substringBefore('%') }
                .filter { ip ->
                    val head = ip.lowercase()
                    !head.startsWith("fe80") && !head.startsWith("fc") && !head.startsWith("fd") &&
                        head != "::1" && head.isNotBlank()
                }
                .distinct()
        }.getOrDefault(emptyList())
    }

    /** 界面展示用：优先局域网 IPv4，其次公网 IPv6，最后老实说未知。 */
    fun preferred(): String =
        lanIPv4().firstOrNull() ?: globalIPv6().firstOrNull() ?: "未知"
}