package com.handemu.connect.screen

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** scrcpy v5 control 协议。每个写操作整体加锁，避免多指/按键交错破坏包边界。 */
class ControlSender(private val output: OutputStream) {
    @Volatile private var closed = false

    fun close() {
        closed = true
        runCatching { output.close() }
    }

    fun touch(action: Int, x: Float, y: Float, width: Int, height: Int, pointerId: Long = -2L) {
        if (width <= 0 || height <= 0) return
        val buffer = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
        buffer.put(2) // INJECT_TOUCH_EVENT
        buffer.put(action.toByte())
        buffer.putLong(pointerId) // 首指 -2；后续触点保留各自 ID，服务端负责 pointer index。
        buffer.putInt(x.toInt().coerceIn(0, width - 1))
        buffer.putInt(y.toInt().coerceIn(0, height - 1))
        buffer.putShort(width.coerceAtMost(65535).toShort())
        buffer.putShort(height.coerceAtMost(65535).toShort())
        val pressure = if (action == 1 || action == 3) 0 else 1
        buffer.putShort(pressure.toShort())
        buffer.putInt(0) // action_button
        buffer.putInt(0) // buttons
        write(buffer.array())
    }

    fun key(keyCode: Int) {
        sendKey(0, keyCode)
        sendKey(1, keyCode)
    }

    private fun sendKey(action: Int, keyCode: Int) {
        val buffer = ByteBuffer.allocate(14).order(ByteOrder.BIG_ENDIAN)
        buffer.put(0)
        buffer.put(action.toByte())
        buffer.putInt(keyCode)
        buffer.putInt(0)
        buffer.putInt(0)
        write(buffer.array())
    }

    private fun write(bytes: ByteArray) {
        if (closed) return
        synchronized(output) {
            if (!closed) runCatching { output.write(bytes); output.flush() }
        }
    }
}
