package com.handemu.connect.screen

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.InputStream

/** 读取 scrcpy 控制 socket 的反向消息，包含 Demu 的真实触摸注入 ACK。 */
class ControlReceiver(
    input: InputStream,
    private val onTouchAck: (Boolean) -> Unit,
) {
    private val input = DataInputStream(BufferedInputStream(input))

    fun run() {
        while (true) {
            when (val type = input.readUnsignedByte()) {
                TYPE_CLIPBOARD -> skipBytes(input.readInt())
                TYPE_ACK_CLIPBOARD -> input.readLong()
                TYPE_UHID_OUTPUT -> {
                    input.readUnsignedShort()
                    skipBytes(input.readUnsignedShort())
                }
                TYPE_DEMUTOUCH_ACK -> onTouchAck(input.readLong() == 1L)
                else -> throw IllegalStateException("未知控制响应：$type")
            }
        }
    }

    private fun skipBytes(length: Int) {
        if (length < 0 || length > 256 * 1024) throw IllegalStateException("控制响应长度异常")
        input.readFully(ByteArray(length))
    }

    private companion object {
        const val TYPE_CLIPBOARD = 0
        const val TYPE_ACK_CLIPBOARD = 1
        const val TYPE_UHID_OUTPUT = 2
        const val TYPE_DEMUTOUCH_ACK = 100
    }
}
