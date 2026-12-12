package com.handemu.connect.system

import com.handemu.connect.pairing.RemoteDeviceInfo

/**
 * 判断对端是电脑还是手机。
 *
 * 优先看对端自己报的 os / brand：桌面端上报 "Windows 11 23H2" 这类串，
 * 安卓端上报 "Android 15" 且 sdk > 0，两边都足够确定。
 * 只有老版本对端一个字段都不带时才退回看设备名——那是最不可靠的一层，
 * 用户给电脑随便起个名字（比如 "wjx"）就猜不出来了。
 */
object DeviceKind {

    private val COMPUTER_WORDS = listOf(
        "windows", "win10", "win11", "macos", "mac os", "darwin", "linux",
        "ubuntu", "debian", "fedora", "chromeos", "chrome os",
    )

    private val NAME_HINTS = listOf(
        "windows", "win10", "win11", "mac", "macbook", "linux", "pc", "desktop",
        "电脑", "笔记本", "台式", "桌面", "网页", "web", "console", "chrome",
    )

    fun isComputer(info: RemoteDeviceInfo?): Boolean = info != null && isComputer(
        os = info.os,
        brand = info.brand,
        sdk = info.sdk,
        name = info.deviceModel.ifBlank { info.model },
    )

    fun isComputer(os: String, brand: String, sdk: Int, name: String): Boolean {
        val platform = "$os $brand".trim().lowercase()
        if (platform.isNotBlank() && COMPUTER_WORDS.any { platform.contains(it) }) return true
        // 有平台信息又不含电脑关键词，就是安卓——不用再看名字。
        if (sdk > 0 || platform.contains("android")) return false
        if (os.isNotBlank() || brand.isNotBlank()) return false
        val lower = name.lowercase()
        return NAME_HINTS.any { lower.contains(it) }
    }

    /** 电脑图标旁边那行小字，例如 "Windows 11" / "Android 15"。 */
    fun platformLabel(info: RemoteDeviceInfo?): String {
        if (info == null) return ""
        if (info.os.isNotBlank()) return info.os
        if (info.sdk > 0) return "Android ${info.sdk}"
        return info.brand
    }
}
