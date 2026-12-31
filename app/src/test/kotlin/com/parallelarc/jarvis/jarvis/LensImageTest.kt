package com.parallelarc.jarvis.jarvis

import com.parallelarc.jarvis.band.VirtualGesture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LensImageTest {
    @Test fun leaveQuickControlsOnceAndOpenWithoutSelectingAnything() = runBlocking {
        val steps = mutableListOf<String>()
        enterBriefing({ steps += "prepare" }, { false }, { steps += it.wireName }, { steps += "wait" })
        assertEquals(listOf("prepare", "back", "wait", "scroll_up"), steps)
    }

    @Test fun backThatSleepsWakesOnlyOnceWithoutAnotherBack() = runBlocking {
        val steps = mutableListOf<String>()
        var asleep = true
        enterBriefing({ steps += "prepare"; asleep = false }, { asleep }, { steps += it.wireName }, { asleep = true })
        assertEquals(listOf("prepare", "back", "prepare", "scroll_up"), steps)
    }

    @Test fun sleepingDisplayDoesNotReceiveBlindGestures() = runBlocking {
        val failure = runCatching {
            enterBriefing({}, { true }, { error("unexpected gesture") }, {})
        }.exceptionOrNull()
        assertEquals("DISPLAY_CONTROL_UNAVAILABLE", (failure as ImageFailure).code)
    }

    @Test fun wakeBetweenBackAndSwipeCancelsTheRestOfNavigation() = runBlocking {
        val display = LensImage()
        val gestures = mutableListOf<VirtualGesture>()
        val replies = mutableListOf<JSONObject>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            display.show({ LensPhoto(byteArrayOf(1), true) }, { null }, { image ->
                image.submitted.complete(Unit)
                image.transferred.complete(Unit)
                enterBriefing({}, { false }, { gestures += it }, { awaitCancellation() })
            }, { replies += it }, { error("stale restore") })
        }
        display.show({ LensPhoto(byteArrayOf(2), true) }, { null }, { error("unexpected replacement") },
            { replies += it }, { error("stale restore") })
        assertEquals("IMAGE_BUSY", replies.single().getString("error"))
        display.dismiss()
        job.join()
        assertEquals(listOf(VirtualGesture.BACK), gestures)
        assertEquals("IMAGE_CANCELLED", replies.last().getString("error"))
        assertFalse(display.active)
    }

    @Test fun replacingAPrefetchedPictureAfterSleepReopensThePanel() = runBlocking {
        val display = LensImage()
        var opens = 0
        val jobs = listOf(false, true).map { asleep ->
            val image = LensPhoto(byteArrayOf(1), true)
            image.submitted.complete(Unit)
            image.transferred.complete(Unit)
            launch(start = CoroutineStart.UNDISPATCHED) {
                display.show({ image }, { null }, { opens++ }, { assertTrue(it.getBoolean("ok")) }, {}, { asleep })
            }
        }
        assertEquals(2, opens)
        display.dismiss()
        jobs.forEach { it.join() }
    }

    @Test fun scalesByTheLimitingSideWithoutCroppingOrUpscaling() {
        assertEquals(240 to 320, imageSize(3024, 4032))
        assertEquals(504 to 252, imageSize(2000, 1000))
        assertEquals(1 to 320, imageSize(1, 6000))
        assertEquals(210 to 140, imageSize(210, 140))
    }

    @Test fun appImagesAreInvisibleToSystemCardsEvenWhileDrawing() = runBlocking {
        val display = LensImage()
        val photo = LensPhoto(byteArrayOf(1), true, fullScreen = true)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            display.show({ photo }, { null }, { awaitCancellation() }, {}, {})
        }
        assertTrue(display.active)
        assertNull(display.panelPhoto)
        assertNull(display.lookup(photo.url))
        display.dismiss()
        job.join()
    }

    @Test fun appImagesOnlyTakeIdleOrThinkingAndWebGapsCannotOverrideCaptureOrReading() {
        for (phase in JarvisPhase.entries) {
            val expected = if (phase in listOf(JarvisPhase.IDLE, JarvisPhase.THINKING)) null else "VOICE_BUSY"
            assertEquals(expected, imageBlock(true, false, phase, true))
        }
        assertEquals("MANUAL_READING", imageBlock(true, true, JarvisPhase.IDLE, true))
        assertEquals("DISPLAY_UNAVAILABLE", imageBlock(false, false, JarvisPhase.THINKING, true))
        assertEquals("DISPLAY_UNAVAILABLE", imageBlock(true, false, JarvisPhase.IDLE, false))
        for (phase in listOf(JarvisPhase.STARTING, JarvisPhase.RECORDING)) {
            assertEquals("VOICE_BUSY", imageBlock(true, false, phase, true, webSpeechGap = true))
        }
        assertEquals("MANUAL_READING", imageBlock(true, true, JarvisPhase.SPEAKING, true, webSpeechGap = true))
        assertEquals("DISPLAY_UNAVAILABLE", imageBlock(false, false, JarvisPhase.SPEAKING, true, webSpeechGap = true))
    }

    @Test fun completedProgressCanShowChartBeforeTtsEndAndRestoreFinalPage() = runBlocking {
        val firstPcm = CompletableDeferred<Unit>()
        val finishProgress = CompletableDeferred<Unit>()
        val resumeSpeech = CompletableDeferred<Unit>()
        val speaker = PhoneClauseSpeaker(
            this, maxConcurrentSynthesis = 1,
            synthesize = { text, emit ->
                if (text == "进度") {
                    emit(ByteArray(8))
                    finishProgress.await()
                } else {
                    resumeSpeech.await()
                    emit(ByteArray(4))
                }
            },
            onPcm = { firstPcm.complete(Unit) },
        )
        val display = LensImage()
        val owner = Any()
        val lens = LiveLens().apply { now = { 0L }; enable(true); attach(owner) }
        val progress = LensFrame("speak", "进度", turn = "one")
        lens.present(progress)
        fun blocked(head: Long) = imageBlock(
            true, false, JarvisPhase.SPEAKING, true, webSpeechGap = lens.active() && speaker.playbackCaughtUp(head),
        )
        try {
            speaker.onClause(PhoneTtsClause(0, "进度"))
            withTimeout(2000) { firstPcm.await() }
            assertEquals("VOICE_BUSY", blocked(8))
            finishProgress.complete(Unit)
            withTimeout(2000) { while (blocked(8) != null) yield() }
            assertEquals("VOICE_BUSY", blocked(6))

            val receipt = CompletableDeferred<JSONObject>()
            val sent = CompletableDeferred<CompletableDeferred<Boolean>>()
            val job = launch {
                display.show({ LensPhoto(byteArrayOf(1), true) }, { blocked(8) }, { photo ->
                    val ack = lens.picture("chart")!!
                    sent.complete(ack)
                    photo.submitted.complete(Unit)
                    if (ack.await()) photo.transferred.complete(Unit)
                }, { receipt.complete(it) }, {})
            }
            val ack = withTimeout(2000) { sent.await() }
            assertFalse(receipt.isCompleted)
            assertTrue(lens.acknowledge(owner, lens.frames.value.revision))
            assertTrue(withTimeout(2000) { receipt.await() }.getBoolean("imageTransferred"))
            speaker.onClause(PhoneTtsClause(1, "正文"))
            assertEquals("VOICE_BUSY", blocked(8))
            resumeSpeech.complete(Unit)
            withTimeout(2000) { while (blocked(12) != null) yield() }
            assertEquals("VOICE_BUSY", blocked(10))
            lens.rememberUnderPicture(progress.copy(mode = "read", text = "正文"))
            lens.rememberUnderPicture(progress.copy(turn = "stale"))
            assertEquals("chart", lens.frames.value.picture)
            display.dismiss()
            job.join()
            lens.restorePicture(ack)
            assertEquals("正文", lens.frames.value.text)
            assertEquals("read", lens.frames.value.mode)
        } finally {
            display.dismiss()
            speaker.cancel()
        }
        assertEquals("VOICE_BUSY", blocked(12))
    }

    @Test fun threeSequentialPhotosUseDistinctUrlsAndOnlyOneOpeningGesture() = runBlocking {
        val display = LensImage()
        var opens = 0
        var restores = 0
        val replies = mutableListOf<JSONObject>()
        val photos = listOf(1, 2, 1).map { LensPhoto(byteArrayOf(it.toByte()), it == 2) }
        val jobs = photos.mapIndexed { index, image ->
            val receipt = CompletableDeferred<Unit>()
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                display.show({ image }, { null }, { opens++ }, {
                    replies += it
                    receipt.complete(Unit)
                }, { restores++ })
            }
            assertTrue(display.lookup(image.url) === image)
            photos.take(index).forEach { assertNull(display.lookup(it.url)) }
            image.submitted.complete(Unit)
            assertFalse(receipt.isCompleted)
            image.transferred.complete(Unit)
            withTimeout(1000) { receipt.await() }
            job
        }
        assertEquals(3, photos.map { it.url }.distinct().size)
        assertNotEquals(photos.first().card.payload, photos.last().card.payload)
        assertEquals(1, opens)
        display.dismiss()
        jobs.forEach { it.join() }
        assertEquals(0, restores)
        assertFalse(display.active)
        assertNull(display.lookup(photos.last().url))
        assertEquals(3, replies.size)
        for (reply in replies) {
            assertTrue(reply.getBoolean("submitted") && reply.getBoolean("imageTransferred"))
            assertTrue(reply.isNull("displayed"))
        }
    }

    @Test fun aPrefetchDoesNotSkipOpeningThePanelOnTheFirstImage() = runBlocking {
        val display = LensImage()
        val first = LensPhoto(byteArrayOf(1), false)
        first.submitted.complete(Unit)
        first.transferred.complete(Unit)
        var opens = 0
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            display.show({ first }, { null }, { opens++ }, { assertTrue(it.getBoolean("ok")) }, {})
        }
        assertEquals(1, opens)
        display.dismiss()
        job.join()
    }

    @Test fun aNewWakeCancelsAnUnfinishedImageWithoutRestoringOrTakingAnotherPage() = runBlocking {
        val display = LensImage()
        val replies = mutableListOf<JSONObject>()
        val first = LensPhoto(byteArrayOf(1), true)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            display.show({ first }, { null }, {
                it.submitted.complete(Unit)
                awaitCancellation()
            }, { replies += it }, { error("stale restore") })
        }
        display.show({ LensPhoto(byteArrayOf(2), false) }, { null }, { error("unexpected gesture") },
            { replies += it }, { error("stale restore") })
        assertEquals("IMAGE_BUSY", replies.single().getString("error"))
        display.dismiss()
        job.join()
        assertEquals(2, replies.size)
        assertEquals("IMAGE_CANCELLED", replies.last().getString("error"))
        assertTrue(replies.last().getBoolean("submitted"))
        assertFalse(replies.last().getBoolean("imageTransferred"))
        assertNull(display.lookup(first.url))
    }

    @Test fun aNewHudDuringDecodePreventsLateGestures() = runBlocking {
        val display = LensImage()
        val replies = mutableListOf<JSONObject>()
        display.show({ display.dismiss(); LensPhoto(byteArrayOf(1), false) }, { null },
            { error("unexpected gesture") }, { replies += it }, { error("stale restore") })
        assertEquals("IMAGE_CANCELLED", replies.single().getString("error"))
        assertFalse(display.active)
    }

    @Test fun refusedOpenReturnsOnlyOneErrorAndRestoresPreviousDocument() = runBlocking {
        val display = LensImage()
        val replies = mutableListOf<JSONObject>()
        var restores = 0
        display.show({ LensPhoto(byteArrayOf(2), false) }, { null }, { throw ImageFailure("DISPLAY_UNAVAILABLE") },
            { replies += it }, { restores++ })
        assertEquals("DISPLAY_UNAVAILABLE", replies.single().getString("error"))
        assertFalse(replies.single().getBoolean("submitted"))
        assertEquals(1, restores)
        assertFalse(display.active)
    }
}
