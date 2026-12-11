package com.handemu.connect.screen

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * 以「和服务端同一个身份」跑的中转进程。
 *
 * 场景：被控机只有 Shizuku（没有 Root）时，scrcpy 服务端跑在 shell 身份下，
 * 它监听的抽象 unix socket 属于 shell 域；本应用是 untrusted_app，
 * 直接 connect 会被 SELinux 拒绝，报 EACCES（界面上就是「屏幕服务未就绪：Permission denied」）。
 * Root 通道（KernelSU 的域）不受这条限制，所以以前只有 Root 能用。
 *
 * 这个进程由 Shizuku 以 shell 身份启动，去连那个抽象 socket 是允许的；
 * 连上之后在本机回环上开 TCP 端口，应用连 127.0.0.1 即可——回环 TCP 跨域是放行的
 * （adb 5555 就是这么连的）。
 *
 * 用法：app_process / com.handemu.connect.screen.ScrcpyRelay <抽象socket名> <端口个数>
 * 启动后往 stdout 打一行端口号（空格分隔，顺序即连接顺序：video → audio → control）。
 */
object ScrcpyRelay {
    @JvmStatic
    fun main(args: Array<String>) {
        val socketName = args.getOrNull(0) ?: return
        val count = args.getOrNull(1)?.toIntOrNull() ?: 3
        val servers = ArrayList<ServerSocket>(count)
        try {
            repeat(count) {
                servers += ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
            }
        } catch (t: Throwable) {
            System.err.println("relay bind failed: ${t.message}")
            return
        }
        println(servers.joinToString(" ") { it.localPort.toString() })
        System.out.flush()
        servers.forEach { server ->
            Thread {
                while (true) {
                    val client = try {
                        server.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    Thread { serve(client, socketName) }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true; this.name = "demu-relay-accept" }.start()
        }
        Thread.currentThread().join()
    }

    private fun serve(client: Socket, socketName: String) {
        val local = LocalSocket()
        // 服务端可能还没开始 accept，抽象 socket 会短暂 connect 不上，重试几秒。
        var connected = false
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline) {
            try {
                local.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                connected = true
                break
            } catch (_: Throwable) {
                Thread.sleep(60)
            }
        }
        if (!connected) {
            runCatching { local.close() }
            runCatching { client.close() }
            return
        }
        Thread {
            runCatching {
                val buffer = ByteArray(256 * 1024)
                val input = local.inputStream
                val output = client.getOutputStream()
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    output.flush()
                }
            }
            runCatching { client.close() }
            runCatching { local.close() }
        }.apply { isDaemon = true; this.name = "demu-relay-in" }.start()
        runCatching {
            val buffer = ByteArray(256 * 1024)
            val input = client.getInputStream()
            val output = local.outputStream
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                output.flush()
            }
        }
        runCatching { local.close() }
        runCatching { client.close() }
    }
}