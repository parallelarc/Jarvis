package com.macedonga.visor.core.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LabPartnerTest {
    private val silence = ShortArray(320)
    private val voice = ShortArray(320) { 520 }

    @Test fun silenceAndIsolatedTapsDoNotTriggerFollowUp() {
        val gate = FollowOnset()
        repeat(250) { n ->
            assertNull(gate.accept(n * 20L, if (n % 20 == 0) voice else silence))
        }
        assertEquals(16, gate.take().size)
    }

    @Test fun preservesSpeechOnsetAndBoundedPreRoll() {
        val gate = FollowOnset()
        repeat(40) { assertNull(gate.accept(20L * it, silence)) }
        repeat(5) { assertNull(gate.accept(800L + 20L * it, voice)) }
        assertEquals(800L, gate.accept(900L, voice))
        val chunks = gate.take()
        assertEquals(16, chunks.size)
        assertEquals(6, chunks.count { it === voice })
        assertEquals(0, gate.take().size)
        assertNull(gate.accept(920L, voice))
    }
}
