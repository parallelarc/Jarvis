package com.macedonga.visor.core.media

import org.junit.Assert.*
import org.junit.Test

class MirrorAssemblerTest {
    private fun header(ts: Long, flags: Int, chunks: Int): ByteArray = ByteArray(32).also { b ->
        for (i in 0..7) b[i] = (ts ushr (i * 8)).toByte()
        for (i in 0..3) { b[8 + i] = (flags ushr (i * 8)).toByte(); b[24 + i] = (chunks ushr (i * 8)).toByte() }
        b[12] = 0x7F
    }
    private fun assertRejects(block: () -> Unit) {
        try { block(); fail("Expected rejection") } catch (expected: IllegalArgumentException) {}
    }

    @Test
    fun assemblesFramesWith32BytePayloads() {
        val join = MirrorAssembler()
        val ts = 0x0102_0304_8506_0708L; val flags = Int.MIN_VALUE or 1
        val chunk32 = header(999L, 7, 1); val expected32 = chunk32.copyOf()
        val tail = byteArrayOf(0, 0, 0, 1, 0x65)
        assertNull(join.accept(header(ts, flags, 2)))
        assertNull(join.accept(chunk32))
        chunk32[0] = 0x5A
        val f1 = join.accept(tail)!!
        assertEquals(ts, f1.timestampMs); assertEquals(flags, f1.flags)
        assertArrayEquals(expected32 + tail, f1.data)
        assertNull(join.accept(header(42L, 0, 1)))
        assertArrayEquals(expected32, join.accept(expected32)!!.data)
    }

    @Test
    fun enforcesResetEmptyAndBounds() {
        val join = MirrorAssembler()
        assertNull(join.accept(header(10L, 1, 2))); assertNull(join.accept(byteArrayOf(9, 9)))
        join.reset()
        assertNull(join.accept(header(20L, 2, 1)))
        val f = join.accept(byteArrayOf(7, 8))!!
        assertEquals(20L, f.timestampMs); assertEquals(2, f.flags); assertArrayEquals(byteArrayOf(7, 8), f.data)
        listOf(ByteArray(0), ByteArray(31), ByteArray(33), header(1L, 0, 0), header(1L, 0, -1), header(1L, 0, 2049))
            .forEach { assertRejects { join.accept(it) } }
        assertNull(join.accept(header(1L, 0, 2))); assertRejects { join.accept(ByteArray(0)) }
        assertNull(join.accept(header(30L, 3, 2048)))
        val kb = ByteArray(1024) { it.toByte() }
        repeat(2047) { assertNull(join.accept(kb)) }
        assertEquals(2 * 1024 * 1024, join.accept(kb)!!.data.size)
        assertNull(join.accept(header(31L, 0, 2))); assertNull(join.accept(ByteArray(2 * 1024 * 1024)))
        assertRejects { join.accept(byteArrayOf(1)) }
    }
}
