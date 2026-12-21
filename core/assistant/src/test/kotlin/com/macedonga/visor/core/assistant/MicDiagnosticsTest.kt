package com.macedonga.visor.core.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class MicDiagnosticsTest {
    private var now = 0L
    private val diag = MicDiagnostics { now }
    private val rows get() = diag.state.value.recent

    @Test fun probeBindsWakeAndPcmToTheActualSession() {
        diag.enable(true, probe = true)
        diag.start("session", true)
        diag.partner("session", "turn", "3p_zh_CN.0")
        diag.verifiedWake("unrelated")
        assertNull(rows.single().wakeMs)
        now = 99
        diag.verifiedWake("session")
        now = 150
        diag.verifiedWake("session")
        diag.header("session", true, true)!!.pcm(ShortArray(320) { 900 })
        diag.closeTurn("turn", 360)
        diag.finish(MicReport.End.STREAM_END)
        assertEquals(true, diag.state.value.probe)
        val r = rows.single()
        assertEquals(MicReport.Partner.ZH_CN, r.partner)
        assertEquals(99L, r.wakeMs)
        assertEquals(20L, r.pcmMs)
        assertEquals(360, r.closeEvent)
        diag.enable(false)
        assertFalse(diag.state.value.probe)
    }

    @Test fun doesNotInferPartnerModeFromTheSelectedLanguageOrAnExpiredSession() {
        diag.enable(true, probe = true)
        diag.start("plain", false)
        diag.partner("plain", "question", "zh_CN.0")
        diag.verifiedWake("plain")
        assertNull(rows.single().partner)
        assertNull(rows.single().wakeMs)
        diag.start("other", true)
        diag.partner("other", "other-turn", "3p_zh_HK.0")
        diag.closeTurn("other", 59)
        diag.verifiedWake("other")
        assertEquals(MicReport.Partner.OTHER, rows.first().partner)
        assertNull(rows.first().wakeMs)
        diag.enable(true)
        assertFalse(diag.state.value.probe)
        assertEquals(0, rows.size)
    }

    @Test fun offByDefaultAndReopeningClearsHistory() {
        diag.start("ignored", false)
        assertNull(diag.header("ignored", false, false))
        diag.request("ignored", null, false, false)
        assertEquals(MicDiagnosticsState(), diag.state.value)
        diag.enable(true)
        val previous = diag.header("first", false, true)!!
        diag.enable(false)
        assertFalse(diag.state.value.enabled)
        assertEquals(MicReport.End.DISABLED, rows.single().end)
        diag.enable(true)
        assertEquals(0, rows.size)
        diag.header("second", false, true)
        previous.chunk(27)
        previous.pcm(ShortArray(320))
        diag.finish(MicReport.End.DISCONNECTED)
        assertEquals(0, rows.single().chunks)
        assertEquals(0L, rows.single().samples)
    }

    @Test fun measuresPcmInAudioTimeAndEventsInWallTime() {
        diag.enable(true)
        diag.start("mic", false)
        now = 50
        val meter = diag.header("mic", false, true)!!
        now = 55
        meter.chunk(45)
        meter.packet("BE8", 20_000L)
        now = 62
        meter.pcm(ShortArray(320))
        now = 85
        meter.chunk(55)
        meter.packet("BE8", 20_000L)
        meter.pcm(ShortArray(640) { Short.MIN_VALUE })
        now = 95
        meter.chunk(25)
        meter.packet("BE8", 20_000L)
        meter.pcm(ShortArray(160) { 10 })
        meter.drop()
        meter.error()
        now = 102
        diag.finish(MicReport.End.STREAM_END)
        assertEquals(MicReport(
            number = 1, session = false, headerMs = 50, firstFrameMs = 55, firstPcmMs = 62,
            endMs = 102, end = MicReport.End.STREAM_END, hasStreamId = true, chunks = 3,
            bytes = 125, packets = 3, framing = "BE8", frames20ms = 3, dropped = 1, errors = 1, samples = 1120, peak = 32768,
            firstSignalMs = 20, lastSignalMs = 60, maxGapMs = 30,
        ), rows.single())
        assertEquals(70L, rows.single().pcmMs)
        assertEquals(0, rows.single().peakDb)
    }

    @Test fun correlatesLateRequestWithItsSessionAndIgnoresDuplicates() {
        diag.enable(true)
        diag.header("private-mic", true, true)
        now = 110
        diag.finish(MicReport.End.STREAM_END)
        now = 120
        diag.start("private-request", true)
        now = 145
        diag.request("private-request", "private-mic", true, true)
        now = 180
        diag.request("private-request", "private-mic", true, false)
        diag.closeTurn("private-request", 59)
        diag.closeTurn("private-mic", 360)
        assertEquals(MicReport(
            number = 1, session = true, followUp = true, headerMs = 0, hasStreamId = true,
            requestMs = 145, endMs = 110, end = MicReport.End.STREAM_END, closeMs = 180, closeEvent = 59,
        ), rows.single())
        assertFalse(diag.state.value.toString().contains("private"))
    }

    @Test fun distinguishesNoStreamFromSilentAudio() {
        diag.enable(true)
        diag.request("no-stream", null, false, false)
        val meter = diag.header("quiet", false, false)!!
        meter.chunk(30)
        meter.pcm(ShortArray(320))
        diag.finish(MicReport.End.STREAM_END)
        assertNull(rows.last().headerMs)
        assertEquals(0L, rows.last().requestMs)
        assertEquals(20L, rows.first().pcmMs)
        assertNull(rows.first().firstSignalMs)
        assertNull(rows.first().peakDb)
    }

    @Test fun boundsHistoryAndIgnoresLatePacketsAfterReplacement() {
        diag.enable(true)
        val stale = diag.header("initial", false, false)!!
        repeat(12) {
            now += 100
            diag.header("mic-$it", false, false)!!.chunk(10)
            stale.chunk(100)
        }
        diag.finish(MicReport.End.DISCONNECTED)
        assertEquals((13 downTo 4).toList(), rows.map { it.number })
        assertEquals(100L, rows.sumOf { it.bytes })
        assertEquals(MicReport.End.DISCONNECTED, rows.first().end)
        assertEquals(setOf(MicReport.End.REPLACED), rows.drop(1).map { it.end }.toSet())
    }
}
