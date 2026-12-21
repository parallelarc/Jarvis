package com.macedonga.visor.core.media

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Ordered DataX packets. A 32-byte chunk within a frame is still data.
 * Never carry partial frames between sessions. There is no magic marker to recover a dropped packet. */
internal class MirrorAssembler {
    private var bytes = ByteArrayOutputStream()
    private var timestamp = 0L
    private var flags = 0
    private var remaining = 0

    fun reset() {
        remaining = 0
        bytes = ByteArrayOutputStream()
    }

    fun accept(packet: ByteArray): ScreencastFrame? {
        if (remaining == 0) {
            require(packet.size == 32)
            val header = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
            val count = header.getInt(24)
            require(count in 1..2048)
            timestamp = header.getLong(0)
            flags = header.getInt(8)
            remaining = count
            return null
        }
        if (packet.isEmpty() || packet.size > 2 * 1024 * 1024 - bytes.size()) {
            reset()
            throw IllegalArgumentException("Invalid mirror chunk")
        }
        bytes.write(packet)
        if (--remaining != 0) return null
        return ScreencastFrame(timestamp, flags, bytes.toByteArray()).also { reset() }
    }
}
