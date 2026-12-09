package com.handemu.connect.screen

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * scrcpy v5 控制通道。
 *
 * 所有消息只在一个线程写出。MOVE 在尚未发送时按 pointer 合并，避免快速滑动
 * 产生一长串过期坐标；DOWN/UP/按键绝不丢弃，也不创建无序协程。
 */
class ControlSender(
    private val output: OutputStream,
    private val onError: (String) -> Unit = {},
) {
    private data class Event(val action: Int, val pointerId: Long, val bytes: ByteArray)

    private val lock = Object()
    private val queue = ArrayDeque<Event>()
    @Volatile private var closed = false
    private val writer = Thread {
        while (true) {
            val event = synchronized(lock) {
                while (queue.isEmpty() && !closed) {
                    runCatching { lock.wait() }
                }
                if (closed) null else queue.removeFirst()
            } ?: break
            try {
                output.write(event.bytes)
                output.flush()
            } catch (t: Throwable) {
                if (!closed) {
                    closed = true
                    onError(t.message ?: "控制通道写入失败")
                }
                break
            }
        }
    }.apply { isDaemon = true; name = "demu-control-writer"; start() }

    fun close() {
        synchronized(lock) {
            closed = true
            queue.clear()
            lock.notifyAll()
        }
        runCatching { output.close() }
    }

    fun touch(action: Int, x: Float, y: Float, width: Int, height: Int, pointerId: Long = -2L) {
        if (width <= 0 || height <= 0) return
        val buffer = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
        buffer.put(2) // INJECT_TOUCH_EVENT
        buffer.put(action.toByte())
        buffer.putLong(pointerId)
        buffer.putInt(x.toInt().coerceIn(0, width - 1))
        buffer.putInt(y.toInt().coerceIn(0, height - 1))
        buffer.putShort(width.coerceAtMost(65535).toShort())
        buffer.putShort(height.coerceAtMost(65535).toShort())
        // unsigned 16-bit fixed point：1.0 = 0xffff，而不是整数 1。
        buffer.putShort((if (action == 1 || action == 3) 0 else 0xffff).toShort())
        buffer.putInt(0) // action_button
        buffer.putInt(0) // buttons
        enqueue(Event(action, pointerId, buffer.array()))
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
        enqueue(Event(-1, Long.MIN_VALUE, buffer.array()))
    }

    private fun enqueue(event: Event) {
        synchronized(lock) {
            if (closed) return
            if (event.action == 2) {
                // 只合并尚未写入网络的同指 MOVE；最后一次坐标就是当前需要的位置。
                val index = queue.indexOfLast { it.action == 2 && it.pointerId == event.pointerId }
                if (index >= 0) queue[index] = event else queue.addLast(event)
            } else {
                queue.addLast(event)
            }
            lock.notifyAll()
        }
    }
}
