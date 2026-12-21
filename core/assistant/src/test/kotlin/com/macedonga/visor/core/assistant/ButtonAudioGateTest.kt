package com.macedonga.visor.core.assistant

import org.junit.Assert.assertEquals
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
