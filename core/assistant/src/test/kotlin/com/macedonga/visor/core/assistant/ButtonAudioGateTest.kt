package com.macedonga.visor.core.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ButtonAudioGateTest {
    @Test fun mutedAndShortRoutesDoNotSignalReady() {
        val out = mutableListOf<ShortArray>()
        val gate = ButtonAudioGate { out.add(it) }
        repeat(20) { gate.accept(ShortArray(800)) }
        assertTrue(out.isEmpty())
        ButtonAudioGate { out.add(it) }.accept(ShortArray(1600) { 42 })
        assertTrue(out.isEmpty())
    }

    @Test fun firstUpdateIncludesTheSoundAndTheWholeLeadIn() {
        val out = mutableListOf<ShortArray>()
        val gate = ButtonAudioGate { out.add(it) }
        val reused = ShortArray(320)
        repeat(23) { gate.accept(reused) }
        assertTrue(out.isEmpty())
        reused[3] = 45
        gate.accept(reused)
        assertEquals(24 * 320, out.single().size)
        assertEquals(23 * 320 + 3, out.single().indexOfFirst { it != 0.toShort() })
        assertEquals(45, out.single()[23 * 320 + 3].toInt())
    }

    @Test fun acceleratedMutedDecoderCannotBuildAnUnboundedLeadIn() {
        val gate = ButtonAudioGate { error("muted") }
        val error = assertThrows(IllegalStateException::class.java) {
            repeat(401) { gate.accept(ShortArray(320)) }
        }
        assertEquals("NO_AUDIO", error.message)
    }

    @Test fun includesTheOpeningAndPauses() {
        val out = mutableListOf<ShortArray>()
        val gate = ButtonAudioGate { out.add(it) }
        repeat(7) { gate.accept(ShortArray(800)) }
        gate.accept(ShortArray(800) { 1 })
        assertEquals(6400, out.sumOf { it.size })
        gate.accept(ShortArray(32000))
        assertEquals(38400, out.sumOf { it.size })
    }
}
