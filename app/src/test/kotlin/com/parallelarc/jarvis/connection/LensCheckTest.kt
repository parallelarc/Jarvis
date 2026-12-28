package com.parallelarc.jarvis.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LensCheckTest {
    private var time = 0L
    private var locked = true
    private val check = LensCheck({ time }, { locked })

    @Test fun lockedPeriodMustBelongToOneConnectionAndHasNoHalfHourDeadline() {
        assertEquals(0, check.start())
        check.reset(true)
        val id = check.start()
        repeat(1902) {
            time += 1000
            assertEquals(it + 1, check.ping(id, it))
        }
        assertTrue(check.status().contains("lockedMs=1900000"))
        check.stop(id)
        val newId = check.start()
        assertEquals(0, check.ping(id, 1902))
        check.ping(newId, 0)
        time += 1000
        check.ping(newId, 1)
        check.stop(id)
        assertTrue(check.status().contains("current=[id=$newId ms=1000 echoes=1"))
        assertTrue(check.status().contains("best=[id=$id "))
        check.reset(false)
        assertEquals("measure=off", check.status())
    }

    @Test fun noCreditForDuplicatesLongGapsOrTimeUnlocked() {
        check.reset(true)
        val id = check.start()
        for (i in listOf(0, 1, 1, 3, 4, 5, 6, 7, 8, 9)) {
            time += if (i == 7) 9000 else 1000
            locked = i != 4
            check.ping(id, i)
        }
        val result = check.status()
        assertTrue(result.contains("echoes=8 sent=10 maxGapMs=9000 lockedEchoes=7 lockedMs=2000"))
    }
}
