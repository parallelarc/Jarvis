package com.parallelarc.jarvis.connection

import com.parallelarc.jarvis.jarvis.JarvisPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InteractionLeaseTest {
    private var now = 1_000L
    private val holds = mutableListOf<Long>()
    private val lease = InteractionLease({ now }, holds::add)

    @Test fun standbyIsFreeAndStaleSocketsCannotReviveAnOffHeadSession() {
        lease.traffic("ignored")
        lease.voice(true, JarvisPhase.IDLE)
        assertTrue(holds.isEmpty())
        lease.traffic("page")
        lease.voice(false, JarvisPhase.SPEAKING)
        lease.traffic("page")
        lease.voice(true, JarvisPhase.IDLE)
        assertFalse(lease.active())
        assertEquals(listOf(30_000L, 0L), holds)
    }

    @Test fun trafficRenewsSparinglyAndTimesOutWithoutABrowserClose() {
        lease.voice(true, JarvisPhase.IDLE)
        lease.traffic("first")
        now += 5_000
        lease.traffic("first")
        assertEquals(1, holds.size)
        now += 11_000
        lease.traffic("first")
        assertEquals(2, holds.size)
        now += 30_001
        assertFalse(lease.active())
        lease.traffic("second")
        lease.closed("first")
        assertTrue(lease.active())
        lease.closed("second")
        assertFalse(lease.active())
    }

    @Test fun closingThePageCannotCancelVoiceAndViceVersa() {
        lease.voice(true, JarvisPhase.RECORDING)
        lease.traffic("page")
        lease.closed("page")
        assertEquals(listOf(150_000L), holds)
        lease.traffic("page")
        now += 4_000
        lease.voice(true, JarvisPhase.IDLE)
        assertEquals(26_000L, holds.last())
        lease.closed("page")
        assertEquals(0L, holds.last())
        lease.voice(true, JarvisPhase.THINKING)
        now += 31_000
        assertFalse(lease.active())
    }

    @Test fun missingPermissionDoesNotTakeDownTheService() {
        val none = InteractionLease({ now }) { throw SecurityException() }
        none.voice(true, JarvisPhase.STARTING)
        assertFalse(none.active())
        none.voice(false, JarvisPhase.IDLE)
    }

    @Test fun aLateCloseFromTheOldPageCannotDropTheReplacement() {
        lease.voice(true, JarvisPhase.IDLE)
        lease.traffic("old")
        now += 9_000
        lease.traffic("new")
        lease.closed("old")
        now += 21_000
        assertTrue(lease.active())
        lease.closed("new")
        assertEquals(listOf(30_000L, 30_000L, 0L), holds)
    }

    @Test fun removingGlassesReleasesBothConsumersWithoutWaitingForAReply() {
        lease.voice(true, JarvisPhase.SPEAKING)
        lease.traffic("web")
        lease.voice(false, JarvisPhase.SPEAKING)
        lease.closed("web")
        assertFalse(lease.active())
        assertEquals(listOf(150_000L, 0L), holds)
    }
}
