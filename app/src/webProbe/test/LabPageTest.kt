package com.parallelarc.jarvis.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabPageTest {
    private val target = LabPage.BASE + "lab/" + "ab".repeat(12) + "/"

    @Test fun answersOnlyAnActiveLocalPageAndItsOwnReceipt() {
        val probe = LabPage()
        assertNull(probe.get(target))
        assertTrue(runCatching { probe.start(target.replace(".invalid", ".example")) }.isFailure)
        assertTrue(runCatching { probe.start(target + "other") }.isFailure)
        probe.start(target)
        assertNull(probe.get(target + "ack"))
        assertNull(probe.get(target.replace("ab", "de")))
        val page = checkNotNull(probe.get(target)).decodeToString()
        assertTrue("fetch('ack'" in page && "https:" !in page && "bluetooth" !in page)
        assertEquals("OK", probe.get(target + "ack")?.decodeToString())
        assertTrue(probe.status().orEmpty().contains("loads=1 replies=1"))
        probe.stop()
        assertNull(probe.get(target + "ack"))
        assertNull(probe.get(target))
    }
}
