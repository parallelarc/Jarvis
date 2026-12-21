package com.macedonga.visor.core.media

import com.macedonga.visor.core.protocol.Wire
import com.macedonga.visor.core.session.DataXError
import com.macedonga.visor.core.session.ServiceData
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorStreamTest {
    private val data = MutableSharedFlow<ServiceData>()
    private val errors = MutableSharedFlow<DataXError>()
    private val lost = MutableStateFlow(false)
    private val steps = mutableListOf<MirrorStep>()
    private val live = CompletableDeferred<Unit>()
    private var stopped = 0
    private var pictures = 0

    private suspend fun manager(accepted: Boolean, reason: Long = 0) {
        val payload = Wire.fieldVarint(1, if (accepted) 1 else 0) + Wire.fieldVarint(2, reason)
        data.emit(ServiceData(SVC_HN_SCREENCAST_MANAGER, 1, payload))
    }

    private suspend fun picture(flags: Int) {
        val header = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).putInt(8, flags).putInt(24, 1).array()
        data.emit(ServiceData(SVC_HN_SCREENCAST, 1, header))
        data.emit(ServiceData(SVC_HN_SCREENCAST, 1, byteArrayOf(1, 2, 3)))
    }

    private fun stream(reply: suspend (MirrorStep) -> Unit) = MirrorStream(
        data, errors, lost,
        send = { service, type, bytes ->
            if (service == SVC_HN_SCREENCAST_MANAGER && type == 129 && bytes.contentEquals(byteArrayOf(3))) stopped++
            else reply(steps.last())
        },
        step = { steps.add(it) }, frame = { pictures++ }, live = { live.complete(Unit) },
        openMs = 100, answerMs = 100, frameMs = 150, drainMs = 0,
    )

    @Test fun statusBeforeSendReturnsIsObserved() = runBlocking {
        val fault = stream { errors.emit(DataXError(SVC_HN_SCREENCAST_MANAGER, 8, 0xc001)) }.run()
        assertEquals(ScreencastFault.NEEDS_RESTART, fault)
        assertEquals(listOf(MirrorStep.OPEN), steps)
        assertEquals(0, data.subscriptionCount.value)
        assertEquals(0, errors.subscriptionCount.value)
    }

    @Test fun openTimeoutTriesSettingsAndKeepsTheLastStep() = runBlocking {
        val fault = stream {
            errors.emit(DataXError(77, 1, 0xc001))
            errors.emit(DataXError(SVC_HN_SCREENCAST_MANAGER, 2, 0))
        }.run()
        assertEquals(ScreencastFault.NO_ANSWER, fault)
        assertEquals(listOf(MirrorStep.OPEN, MirrorStep.CONFIGURE), steps)
        assertFalse(live.isCompleted)
        assertEquals(0, stopped)
    }

    @Test fun explicitRefusalStopsBeforeConfiguration() = runBlocking {
        val fault = stream { manager(false, 2) }.run()
        assertEquals(ScreencastFault.ASLEEP, fault)
        assertEquals(listOf(MirrorStep.OPEN), steps)
    }

    @Test fun codecHeadersAloneAreNotALivePicture() = runBlocking {
        val fault = stream {
            if (it == MirrorStep.FRAME) picture(ScreencastFrame.FLAG_CONFIG) else manager(true)
        }.run()
        assertEquals(ScreencastFault.NO_FRAME, fault)
        assertFalse(live.isCompleted)
        assertEquals(1, stopped)
    }

    @Test fun disconnectDuringStartupSkipsTheNextCommand() = runBlocking {
        val fault = stream { lost.value = true }.run()
        assertEquals(ScreencastFault.NO_ANSWER, fault)
        assertEquals(listOf(MirrorStep.OPEN), steps)
        assertFalse(live.isCompleted)
    }

    @Test fun onePictureGoesLiveAndCancellationSendsStopOnlyOnce() = runBlocking {
        val job = launch {
            stream {
                if (it == MirrorStep.FRAME) picture(ScreencastFrame.FLAG_KEY) else manager(true)
            }.run()
        }
        withTimeout(2_000L) { live.await() }
        assertTrue(live.isCompleted)
        assertEquals(1, pictures)
        job.cancelAndJoin()
        assertEquals(1, stopped)
        assertEquals(0, data.subscriptionCount.value)
    }
}
