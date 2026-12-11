package com.handemu.connect

/**
 * 原生连接内核（Rust + iroh）的 JNI 门面。
 *
 * 这里只做方法声明，真正的实现在 `native/src/lib.rs`，CI 编译成
 * `libdemulink.so` 打进 APK。方法名必须和 Rust 侧一一对应，改一边就要改另一边。
 */
object NativeLink {
    /** 加载失败（比如 ABI 没打进包）时置为 false，调用方要能容忍。 */
    var available: Boolean = false
        private set

    init {
        available = runCatching {
            System.loadLibrary("demulink")
            true
        }.getOrDefault(false)
    }

    /** 启动端点。种子是 32 字节的 hex；返回本机 node id，失败返回 null。 */
    external fun nativeStart(seedHex: String): String?

    /** 自建中转（逗号分隔）；必须在 nativeStart 之前调用，传空串恢复官方 relay。 */
    external fun nativeSetRelays(urls: String)

    /** 按公钥拨号，返回连接句柄；0 表示失败。 */
    external fun nativeDial(nodeId: String): Long

    /** 被动方取一个来连；0 表示暂时没有。 */
    external fun nativeTakeIncoming(): Long

    /** 被动方按固定顺序接齐四路流。 */
    external fun nativePrepareIncoming(handle: Long): Boolean

    /** 取通道句柄：0 控制 / 1 屏幕 / 2 文件 / 3 短信。 */
    external fun nativeChan(handle: Long, index: Int): Long
    /** 在已有连接上按需开一条通道（屏幕/文件/短信），已存在则返回已有的。 */
    external fun nativeOpenChannel(handle: Long, index: Int): Long

    /** 读一段；null 表示对端关闭。 */
    external fun nativeRead(chan: Long, max: Int): ByteArray?

    /** 写一段；返回字节数，-1 表示失败。 */
    external fun nativeWrite(chan: Long, data: ByteArray): Int

    external fun nativeClose(handle: Long)

    /** 当前真实路径：「direct 2409:...」或「relay」或「connecting」「closed」。 */
    external fun nativePath(handle: Long): String

    external fun nativeSelfTest(): String

    /** 内核上一次失败/panic 的原文；空串表示没出过错。 */
    external fun nativeLastError(): String?

    /** 内核自检报告：node id、连接数、失败原因、绑定时长、mDNS 是否装上。 */
    external fun nativeDiagnose(): String?
}