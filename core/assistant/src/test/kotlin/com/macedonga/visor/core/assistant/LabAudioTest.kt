package com.macedonga.visor.core.assistant

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class LabAudioTest {
    @Test fun fullFramesAndUnpaddedTail() {
        val output = mutableListOf<ByteArray>()
        val frames = LabPcmFrames { output += it }
        val samples = ShortArray(1345) { (it - 30).toShort() }
        frames.accept(samples.copyOfRange(0, 319))
        assertEquals(0, output.size)
        frames.accept(samples.copyOfRange(319, samples.size))
        assertEquals(2, output.size)
        frames.finish()
        frames.finish()
        assertEquals(listOf(1280, 1280, 130), output.map { it.size })
        assertArrayEquals(pcmToBytes(samples), output.reduce { a, b -> a+b })
    }

    @Test fun noEmptyTailAndExplicitLittleEndian() {
        val output = mutableListOf<ByteArray>()
        val frames = LabPcmFrames { output += it }
        frames.accept(ShortArray(640) { 0x1234 })
        frames.finish()
        assertArrayEquals(byteArrayOf(0x34, 0x12), output.single().copyOf(2))
    }

    @Test fun proofBindsRolesModeAndNonces() {
        val proof = labProof("test", "client", "mock", "left", "right")
        assertNotEquals(proof, labProof("test", "server", "mock", "left", "right"))
        assertNotEquals(proof, labProof("test", "client", "codex", "left", "right"))
        assertNotEquals(proof, labProof("test", "client", "mock", "left", "other"))
    }
}
