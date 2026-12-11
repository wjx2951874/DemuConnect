package com.handemu.connect.screen

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 与 scrcpy v5 controller.c/control_msg.c 对齐的单线程控制队列。 */
class ControlSender(
    private val output: OutputStream,
    private val onError: (String) -> Unit = {},
) {
    private data class Event(val bytes: ByteArray)

    private val lock = Object()
    private val queue = ArrayDeque<Event>()
    @Volatile private var closed = false
    private val writer = Thread {
        while (true) {
            val event = synchronized(lock) {
                while (queue.isEmpty() && !closed) lock.wait()
                if (closed) null else queue.removeFirst()
            } ?: break
            try {
                // 等价官方 net_send_all()：控制包由唯一线程完整写出。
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

    fun touch(action: Int, x: Float, y: Float, width: Int, height: Int, pointerId: Long) {
        if (width <= 0 || height <= 0) return
        val buffer = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
        buffer.put(2) // TYPE_INJECT_TOUCH_EVENT
        buffer.put(action.toByte())
        buffer.putLong(pointerId)
        buffer.putInt(x.toInt().coerceIn(0, width - 1))
        buffer.putInt(y.toInt().coerceIn(0, height - 1))
        buffer.putShort(width.coerceAtMost(65535).toShort())
        buffer.putShort(height.coerceAtMost(65535).toShort())
        // 官方 sc_float_to_u16fp()：DOWN/MOVE=1.0 => 0xffff，UP=0。
        buffer.putShort((if (action == 1 || action == 3) 0 else 0xffff).toShort())
        buffer.putInt(0) // action_button
        buffer.putInt(0) // touch buttons must be zero
        enqueue(buffer.array(), action == 2)
    }

    /** scrcpy 的 SET_SCREEN_POWER_MODE：只点屏、不解锁，锁屏界面会亮起来。 */
    fun screenPowerMode(mode: Int) {
        val buffer = ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN)
        buffer.put(10) // TYPE_SET_SCREEN_POWER_MODE
        buffer.put(mode.toByte())
        enqueue(buffer.array(), false)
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
        enqueue(buffer.array(), false)
    }

    private fun enqueue(bytes: ByteArray, droppable: Boolean) {
        synchronized(lock) {
            if (closed) return
            // 官方 SC_CONTROL_MSG_QUEUE_LIMIT=60：MOVE 可丢，DOWN/UP/按键不可丢。
            if (queue.size >= 60 && droppable) return
            queue.addLast(Event(bytes))
            lock.notifyAll()
        }
    }
}
