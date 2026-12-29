package com.parallelarc.jarvis.core.assistant

import com.parallelarc.jarvis.core.protocol.Thrift
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomWakeWordTest {

    private class FakeStreamOpusDecoder : StreamOpusDecoder {
        override fun decode16k(packet: ByteArray): List<ShortArray> =
            listOf(ShortArray(320) { 1_500 })

        override fun close() = Unit
    }

    @Test fun cancellingASampleStopsCaptureBeforeClosingTheSession() = runBlocking {
        val actions = mutableListOf<String>()
        val started = CompletableDeferred<Unit>()
        lateinit var wake: CustomWakeWord
        wake = CustomWakeWord(
            send = { event, body ->
                when (event) {
                    394 -> if (Thrift.loads(body)[1] == true) {
                        actions += "start"
                        started.complete(Unit)
                    } else {
                        actions += "stop"
                        wake.onStream(CustomWakeWord.MT_STREAMER_END, byteArrayOf())
                    }
                    391 -> actions += "close"
                }
                true
            },
            headset = { _, _, _ -> null },
            createStreamDecoder = { FakeStreamOpusDecoder() },
        )
        val sample = launch { wake.record() }
        withTimeout(2_000) { started.await() }
        wake.onStream(CustomWakeWord.MT_STREAMER_DATA, byteArrayOf(1, 2, 3))
        assertTrue(wake.level.value > 0)
        sample.cancelAndJoin()
        wake.end("fixture")
        assertEquals(listOf("start", "stop", "close"), actions)
        assertEquals(0f, wake.level.value)
    }

    @Test fun lateAnswerCannotCompleteANewerEnrollment() = runBlocking {
        val wake = CustomWakeWord(send = { _, _ -> true }, headset = { _, _, _ -> null })
        val first = launch { wake.enroll("hello", emptyList(), "first") }
        yield()
        first.cancelAndJoin()
        val second = async { wake.enroll("hello", emptyList(), "second") }
        yield()
        wake.onResult(mapOf(1 to true, 3 to "hello", 5 to "first"))
        wake.onResult(mapOf(1 to true, 3 to "other"))
        yield()
        assertFalse(second.isCompleted)
        wake.onResult(mapOf(1 to true, 3 to "hello", 5 to "second"))
        assertEquals("second", withTimeout(2_000) { second.await() }?.enrollmentId)
    }

    @Test
    fun waitsForStreamerEnd6101BeforeSendingSessionEnd391OnCancel() = runBlocking {
        val timeline = CopyOnWriteArrayList<String>()
        val sessionChanges = CopyOnWriteArrayList<Pair<String, Boolean>>()
        lateinit var wakeWord: CustomWakeWord

        wakeWord = CustomWakeWord(
            send = { eventId, body ->
                val fields = runCatching { Thrift.loads(body) }.getOrDefault(emptyMap())
                when (eventId) {
                    390 -> timeline.add("390_begin")
                    394 -> {
                        val start = fields[1] == true
                        timeline.add(if (start) "394_start" else "394_stop")
                        if (!start) {
                            launch {
                                delay(45L)
                                timeline.add("6101_end")
                                wakeWord.onStream(CustomWakeWord.MT_STREAMER_END, ByteArray(0))
                            }
                        }
                    }
                    391 -> timeline.add("391_end")
                }
                true
            },
            headset = { _, _, _ -> null },
            createStreamDecoder = { FakeStreamOpusDecoder() },
        )
        wakeWord.onSessionStateChanged = { sid, open -> sessionChanges.add(sid to open) }

        val started = CompletableDeferred<Unit>()
        val job = launch {
            wakeWord.streamContinuous(
                onStarted = { started.complete(Unit) },
                onPcm16k = {},
            )
        }

        // Wait until 394_start has gone out, then simulate 6106 header + initial empty 6101 + real 6100 audio frame.
        withTimeout(2_000L) {
            while ("394_start" !in timeline) delay(5L)
        }
        wakeWord.onStream(CustomWakeWord.MT_ENROLLMENT_HEADER, byteArrayOf(1, 2, 3))
        // Firmware quirk: initial empty 6101 right after 6106 must be ignored!
        wakeWord.onStream(CustomWakeWord.MT_STREAMER_END, ByteArray(0))
        wakeWord.onStream(CustomWakeWord.MT_STREAMER_DATA, byteArrayOf(0x11, 0x22, 0x33, 0x44))

        withTimeout(2_000L) { started.await() }
        assertEquals(1, wakeWord.activeOpenSessionsForTest().size)

        // Cancel streamContinuous (as auto-endpoint / stopLocalMic does): must wait for 6101_end before 391_end!
        job.cancelAndJoin()

        assertEquals(
            listOf("390_begin", "394_start", "394_stop", "6101_end", "391_end"),
            timeline.toList(),
        )
        assertTrue("All 390 sessions must be closed and cleared", wakeWord.activeOpenSessionsForTest().isEmpty())
        assertEquals(2, sessionChanges.size)
        assertEquals(true, sessionChanges[0].second)
        assertEquals(false, sessionChanges[1].second)
        assertEquals(sessionChanges[0].first, sessionChanges[1].first)
    }

    @Test
    fun serializesBackToBackStreamContinuousWithoutAudioBusy() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        lateinit var wakeWord: CustomWakeWord

        wakeWord = CustomWakeWord(
            send = { eventId, body ->
                val fields = runCatching { Thrift.loads(body) }.getOrDefault(emptyMap())
                when (eventId) {
                    390 -> events.add("390")
                    394 -> {
                        val start = fields[1] == true
                        events.add(if (start) "394_true" else "394_false")
                        if (!start) {
                            launch {
                                delay(60L)
                                wakeWord.onStream(CustomWakeWord.MT_STREAMER_END, ByteArray(0))
                            }
                        }
                    }
                    391 -> events.add("391")
                }
                true
            },
            headset = { _, _, _ -> null },
            createStreamDecoder = { FakeStreamOpusDecoder() },
        )

        val firstStarted = CompletableDeferred<Unit>()
        val job1 = launch {
            wakeWord.streamContinuous(
                onStarted = { firstStarted.complete(Unit) },
                onPcm16k = {},
            )
        }
        withTimeout(2_000L) { while ("394_true" !in events) delay(5L) }
        wakeWord.onStream(CustomWakeWord.MT_STREAMER_DATA, byteArrayOf(0x01, 0x02))
        withTimeout(2_000L) { firstStarted.await() }

        // Cancel job1 WITHOUT joining yet, and immediately launch job2 while job1 is waiting 60ms for 6101 teardown!
        job1.cancel()
        val secondOpened390 = CompletableDeferred<Unit>()
        val job2 = launch {
            wakeWord.streamContinuous(
                onStarted = {},
                onPcm16k = {},
            )
        }
        withTimeout(3_000L) {
            while (events.count { it == "390" } < 2) delay(10L)
            secondOpened390.complete(Unit)
        }
        secondOpened390.await()
        job2.cancelAndJoin()
        job1.join()

        // First turn must fully close with 391 BEFORE second turn opens its 390!
        val idxFirst391 = events.indexOf("391")
        val idxSecond390 = events.lastIndexOf("390")
        assertTrue("First session 391 ($idxFirst391) must precede second 390 ($idxSecond390): $events", idxFirst391 in 0 until idxSecond390)
        assertTrue(wakeWord.activeOpenSessionsForTest().isEmpty())
    }
}
