package com.parallelarc.jarvis.connection

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LabCardsTest {
    private val cards = LabCards()

    private fun JSONObject.send(type: String, direction: Int = 1): String? = cards.receive(
        JSONObject().put("type", type).put("session", getString("session")).put("revision", getInt("revision"))
            .put("direction", direction).put("width", 600).put("height", 600).toString()
    )

    @Test fun requiresDrawAndIgnoresRepeatedOrStaleInput() {
        val first = JSONObject(cards.snapshot())
        assertNull(first.send("step"))
        first.send("drawn")
        assertTrue(cards.status().contains("viewport=600x600"))
        assertNull(first.send("step", 0))
        val second = JSONObject(checkNotNull(first.send("step")))
        assertEquals(1, second.getInt("card"))
        assertNotEquals(first.getString("image"), second.getString("image"))
        assertNull(first.send("drawn"))
        assertNull(first.send("step"))
        assertTrue(cards.status().contains("drawn=false"))
        assertTrue(cards.status().contains("steps=1"))
    }

    @Test fun reconnectResendsLatestOnly() {
        val old = JSONObject(cards.snapshot())
        old.send("drawn")
        cards.receive("""{"type":"offline"}""")
        assertNull(old.send("step"))
        cards.next()
        cards.next()
        val resumed = JSONObject(checkNotNull(cards.receive("""{"type":"sync"}""")))
        assertEquals(2, resumed.getInt("card"))
        assertNull(old.send("step"))
        resumed.send("drawn")
        assertEquals(1, JSONObject(checkNotNull(resumed.send("step", -1))).getInt("card"))
    }

    @Test fun ignoresUnrelatedMessagesAndOtherSessions() {
        val first = JSONObject(cards.snapshot())
        JSONObject(first.toString()).put("session", "old").send("drawn")
        assertNull(first.send("step"))
        for (text in listOf("not json", "{}", """{"type":"wake"}""", "x".repeat(513))) {
            assertNull(cards.receive(text))
        }
        assertTrue(cards.status().contains("steps=0"))
    }
}
