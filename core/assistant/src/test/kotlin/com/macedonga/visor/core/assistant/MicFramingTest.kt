package com.macedonga.visor.core.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MicFramingTest {
    private val length = byteArrayOf(0, 0, 0, 3)
    private val range = byteArrayOf(3, 1, 4, 1)
    private val data = byteArrayOf(72, 7, 8)

    @Test fun plainAndMultiplePackets() {
        val packet = length + data
        assertEquals(4, micPacketHeaderSize(packet))
        assertEquals(4, micPacketHeaderSize(packet + packet))
    }

    @Test fun excludesRangeFromPacket() {
        val packet = length + range + data
        assertEquals(8, micPacketHeaderSize(packet))
        assertEquals(8, micPacketHeaderSize(packet + packet))
    }

    @Test fun rejectsTruncationInvalidSizeAndPartialMatches() {
        assertNull(micPacketHeaderSize(byteArrayOf()))
        assertNull(micPacketHeaderSize(length + range))
        assertNull(micPacketHeaderSize(length + data + 0))
        assertNull(micPacketHeaderSize(byteArrayOf(127, -1, -1, -1, 0)))
        assertNull(micPacketHeaderSize(ByteArray(8) + length + range + data))
    }
}
