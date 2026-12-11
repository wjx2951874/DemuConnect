package com.handemu.connect

import java.io.File

/**
 * 桌面端复用 Android 的 iroh 内核（`native/src/lib.rs`）。
 *
 * JNI 符号名是 `Java_com_handemu_connect_NativeLink_nativeXxx`，所以这里必须保持
 * **同包同名同方法签名**——这样同一份 Rust 代码编出来的 .dll/.so 两边都能用，
 * Rust 侧一行都不用改。
 */
object NativeLink {
    var available: Boolean = false
        private set

    @Volatile
    var loadedFrom: String = ""

    init {
        available = runCatching {
            val candidates = buildList {
                System.getenv("DEMU_NATIVE_LIB")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
                // 开发态：直接用 cargo 产物
                add(File("native/target/release/libdemulink.so"))
                add(File("native/target/release/demulink.dll"))
                // 打包态：与可执行文件同级的 native 目录
                System.getProperty("jpackage.app-path")?.let { appPath ->
                    val dir = File(appPath).parentFile
                    add(File(dir, "native/demulink.dll"))
                    add(File(dir, "native/libdemulink.so"))
                }
                add(File("native/demulink.dll"))
                add(File("native/libdemulink.so"))
            }
            val direct = candidates.firstOrNull { it.isFile }
            when {
                direct != null -> {
                    System.load(direct.absolutePath)
                    loadedFrom = direct.absolutePath
                }
                else -> {
                    System.loadLibrary("demulink")
                    loadedFrom = "java.library.path"
                }
            }
            true
        }.getOrDefault(false)
    }

    external fun nativeStart(seedHex: String): String?

    /** 自建中转（逗号分隔）；必须在 nativeStart 之前调用，传空串恢复官方 relay。 */
    external fun nativeSetRelays(urls: String)
    external fun nativeDial(nodeId: String): Long
    external fun nativeTakeIncoming(): Long
    external fun nativePrepareIncoming(handle: Long): Boolean
    external fun nativeChan(handle: Long, index: Int): Long
    /** 在已有连接上按需开一条通道（屏幕/文件/短信），已存在则返回已有的。 */
    external fun nativeOpenChannel(handle: Long, index: Int): Long
    external fun nativeRead(chan: Long, max: Int): ByteArray?
    external fun nativeWrite(chan: Long, data: ByteArray): Int
    /** 取走已经注册好的通道（对端开过来的流），取一次就摘掉。 */
    external fun nativeTakeChannel(handle: Long, index: Int): Long

    /** 只回收一条通道（文件/画面流），不动整条连接。 */
    external fun nativeReleaseChannel(chan: Long): Boolean

    external fun nativeClose(handle: Long)
    external fun nativePath(handle: Long): String
    external fun nativeSelfTest(): String
    external fun nativeLastError(): String?
    external fun nativeDiagnose(): String?
}