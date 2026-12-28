package com.parallelarc.jarvis.connection

import com.parallelarc.jarvis.core.protocol.Wire
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalCardsTest {
    private val nonce = LabFrames.nonce("0123456789abcdef01234567")
    private val tab = nonce + byteArrayOf(2, 4, 6, 8)
    private val cards = LocalCards(nonce)
    private fun state(bytes: ByteArray) = JSONObject(bytes.decodeToString(tab.size))
    private fun input(s: JSONObject, type: String, page: ByteArray = tab) = page + JSONObject()
        .put("session", s.getString("session")).put("revision", s.getInt("revision"))
        .put("type", type).put("width", 600).put("height", 600).put("direction", 1).toString().encodeToByteArray()

    @Test fun scanEnvelopeAndAdvertisementAgree() {
        fun filter(company: Long, frame: ByteArray) = Wire.fieldBytes(4, Wire.fieldVarint(1, company) +
            Wire.fieldBytes(2, Wire.fieldBytes(1, frame)))
        assertNull(LabFrames.find(listOf(filter(1, tab), filter(65535, "VDK1".encodeToByteArray()))))
        val frame = checkNotNull(LabFrames.find(listOf(filter(65535, tab))))
        val reply = Wire.parse(LabFrames.advertisement("req", cards.subscribe(frame)))
        assertEquals("req", reply.bytes(1).decodeToString())
        assertEquals(-40L, reply.varint(4))
        val data = Wire.parse(reply.bytes(8))
        assertEquals(65535L, data.varint(1))
        assertArrayEquals(tab, data.bytes(2).copyOf(tab.size))
        assertEquals(0, state(data.bytes(2)).getInt("card"))
    }

    @Test fun localInputNeedsTheActivePageAndDrawReceipt() {
        val first = state(cards.subscribe(tab))
        assertNull(cards.event(input(first, "step")))
        cards.event(input(first, "drawn"))
        val second = state(checkNotNull(cards.event(input(first, "step"))))
        assertEquals(1, second.getInt("card"))
        assertNull(cards.event(input(first, "step")))
        cards.disconnect()
        assertNull(cards.next())
        val other = tab.copyOf().also { it[it.lastIndex]++ }
        val third = state(cards.subscribe(other))
        assertEquals(2, third.getInt("card"))
        assertNull(cards.event(input(third, "drawn")))
        assertNull(cards.event(input(third, "step", other)))
        assertFalse(cards.accepts(tab.copyOf().also { it[4]++ }))
        assertFalse(cards.accepts(tab + ByteArray(513)))
    }
}
