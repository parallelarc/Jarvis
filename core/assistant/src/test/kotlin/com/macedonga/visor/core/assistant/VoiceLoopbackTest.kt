package com.macedonga.visor.core.assistant

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test

/** Run via voice_loop.py. Replace only the hardware mic, output driver and physical lens. */
class VoiceLoopbackTest {
    @Test fun partnerAndFollow() {
        val folder = System.getenv("JARVIS_SYNTHETIC_TEST")
        assumeNotNull(folder)
        val files = File(checkNotNull(folder))
        val port = files.resolve("port").readText().toInt()
        val key = files.resolve("key").readText()
        require(port in 1024..65535 && key.matches(Regex("[0-9a-f]{64}")))
        runBlocking {
            val wake = UUID.randomUUID().toString()
            val history = mutableListOf<List<String>>()
            val state = MutableStateFlow(LabReport())
            val mic = LabPartnerMic(wake, "synthetic")
            val presented = CopyOnWriteArrayList<String>()
            val timeline = CopyOnWriteArrayList<String>()
            val start = System.nanoTime()
            fun mark(event: String) {
                timeline.add("${(System.nanoTime() - start) / 1_000_000}\t" + event.replace("\n", " / "))
            }
            val screen = launch {
                renderVoiceCards(state.map { voiceCard(it, LensMode.CAPTIONS) },
                    show = { mark(it); presented.add(it); true }, release = {}, unavailable = { check(!it) })
            }
            try {
                for (i in 1..2) {
                    val pcm = files.resolve("in-$i.pcm").readBytes()
                    val blocks = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    var at = 0L
                    mark("input-$i")
                    fun emit() {
                        val frame = ShortArray(minOf(320, blocks.remaining()))
                        blocks.get(frame)
                        mic.samples(frame, at)
                        at += frame.size / 16
                    }
                    if (i == 2) {
                        val open = mic.waitForSpeech { state.update { it.copy(followOpen = true) } }
                        assertFalse(state.value.followOpen)
                        emit()
                        assertTrue(state.value.followOpen)
                        withTimeout(2500) {
                            while (presented.none { it.contains("可以追问") }) delay(20)
                        }
                        while (!open.isCompleted && blocks.hasRemaining()) emit()
                        assertTrue(open.isCompleted && open.await() != null)
                    }
                    val mode = if (i == 1) "partner" else "follow"
                    state.value = LabReport(number = i, partnerTurn = i, phase = LabPhase.CONNECT)
                    val transport = LabTransport(LabDestination.loopback(), mode, key, port)
                    val turn = LabTurn(wake, "synthetic", true, LabMode.PARTNER, LabDestination.loopback(), history.toList(), i,
                        transport) { change -> state.update(change) }
                    val finished = CompletableDeferred<Unit>()
                    val audio = ByteArrayOutputStream()
                    val photo = LabPhoto(wake, { false }, { true }, { error("camera disabled") }, { null })
                    val pages = presented.size
                    mic.attach(turn)
                    var transcript = ""
                    turn.launchIn(this, null, photo = photo, onCommitted = {}, onTranscript = { transcript = it },
                        play = { _, pcmReply ->
                            pcmReply.collect { block ->
                                if (audio.size() == 0) { mark("audio-$i"); turn.sentFirst() }
                                audio.write(block)
                            }
                        }, done = { finished.complete(Unit) })
                    try {
                        withTimeout(10_000) { state.first { it.phase != LabPhase.CONNECT } }
                        while (blocks.hasRemaining() && state.value.phase == LabPhase.UPLOAD) {
                            emit()
                            delay(18)
                        }
                        // Silence must cause a real input.stop. A forced end would mask broken endpointing.
                        withTimeout(4_000) { state.first { it.phase != LabPhase.UPLOAD } }
                        withTimeout(90_000) { finished.await() }
                        val r = state.value
                        assertEquals("$mode error=${r.error}", LabPhase.SENT, r.phase)
                        assertTrue(turn.sent.await())
                        assertTrue(r.hasSound && r.sentMs in 240 until pcm.size / 32)
                        assertEquals(r.sentMs, r.confirmedMs)
                        assertTrue(transcript.isNotBlank() && r.answer.isNotBlank() && audio.size() > 0)
                        assertEquals(audio.size() / 48, r.receivedMs)
                        assertEquals(transcript, turn.transcript)
                        history.add(listOf(turn.transcript, turn.answer))
                        withTimeout(3_000) {
                            while (presented.drop(pages).none { it.startsWith("Codex  回答\n") }) delay(20)
                        }
                        val shown = presented.drop(pages)
                        assertTrue(shown.toString(), shown.any { it.contains("正在听") })
                        assertTrue(shown.toString(), shown.any { it.contains("等待回复") && it.contains(transcript) })
                        assertTrue(shown.filter { it.contains("正在听") }.all { it.lines().size == 1 })
                        assertTrue(shown.toString(), shown.any { it.contains("正在播报") })
                        assertTrue(shown.all { it.lines().size <= 3 })
                        files.resolve("out-$i.pcm").writeBytes(audio.toByteArray())
                        files.resolve("answer-$i").writeText(r.answer)
                        files.resolve("heard-$i").writeText(transcript)
                        files.resolve("pages-$i").writeText(shown.joinToString("\n") { it.replace("\n", " / ") })
                    } finally {
                        turn.stop()
                    }
                }
                files.resolve("timeline").writeText(timeline.joinToString("\n"))
                files.resolve("follow-ok").writeText(presented.single { it.contains("可以追问") })
            } finally {
                screen.cancelAndJoin()
            }
        }
    }
}
