package com.macedonga.visor.core.assistant

import java.nio.ByteBuffer

/**
 * Plain microphone streams carry a big-endian packet length. Some also carry the
 * four-byte range field that appears in timestamped records. Check the *whole*
 * chunk before handing a single packet to MediaCodec. Passing a range field as
 * Opus data can put Android's decoder into an unrecoverable error state.
 */
internal fun micPacketHeaderSize(chunk: ByteArray): Int? {
    val data = ByteBuffer.wrap(chunk)
    fun fits(header: Int): Boolean {
        var at = 0
        while (at < chunk.size) {
            val available = chunk.size - at - header
            if (available <= 0) return false
            val size = data.getInt(at)
            if (size !in 1..available) return false
            at += header + size
        }
        return at != 0
    }
    return when {
        fits(4) -> 4
        fits(8) -> 8
        else -> null
    }
}
