package com.parallelarc.jarvis.connection

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PortalAnswersTest {
    private val address = byteArrayOf(10, 0, 0, 1)
    private fun reply(ip: ByteArray, host: String = "portal"): ByteArray {
        val kind = if (ip.size == 4) 1.toByte() else 28.toByte()
        return byteArrayOf(1, 2, -127, -128, 0, 1, 0, 1, 0, 0, 0, 0, host.length.toByte()) +
            host.encodeToByteArray() + "\u0002fb\u0003com".encodeToByteArray() +
            byteArrayOf(0, 0, kind, 0, 1, -64, 12, 0, kind, 0, 1, 0, 0, 0, 10, 0, ip.size.toByte()) + ip
    }

    @Test fun scopesByAddressAndPortAndExpires() {
        var now = 0L
        val answers = PortalAnswers { now }
        val v6 = ByteArray(16) { it.toByte() }
        answers.observe(reply(address))
        answers.observe(reply(v6))
        assertTrue(answers.matches(address, 80))
        assertTrue(answers.matches(v6, 80))
        assertFalse(answers.matches(address, 443))
        assertFalse(answers.matches(byteArrayOf(10, 0, 0, 2), 80))
        now = 10_000
        assertFalse(answers.matches(address, 80))
    }

    @Test fun ignoresUnrelatedOrIncompleteResponses() {
        val answers = PortalAnswers { 0 }
        val data = reply(address)
        for (size in data.indices) answers.observe(data.copyOf(size))
        answers.observe(reply(address, "other"))
        answers.observe(data.clone().apply { this[2] = 1 })
        answers.observe(data.clone().apply { this[12] = -64; this[13] = 12 })
        assertFalse(answers.matches(address, 80))
    }
}
