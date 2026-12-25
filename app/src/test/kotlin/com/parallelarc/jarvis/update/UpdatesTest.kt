package com.parallelarc.jarvis.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatesTest {
    @Test
    fun comparesYyMmddHhmmAndSameMinuteSequence() {
        assertTrue(newerThan("26.1225.1430", "26.1225.0905"))
        assertFalse(newerThan("26.1225.0905", "26.1225.1430"))
        assertTrue(newerThan("26.1225.1430.1", "26.1225.1430"))
        assertTrue(newerThan("26.1225.1430.2", "26.1225.1430.1"))
        assertTrue(newerThan("27.0101.0005", "26.1231.2359"))
        assertFalse(newerThan("v26.1225.1430", "26.1225.1430"))
    }

    @Test
    fun treatsGitDescribeCommitsAheadAsNewerNotPrerelease() {
        assertFalse(newerThan("26.1225.1430", "26.1225.1430-2-g7d26c4d"))
        assertTrue(newerThan("26.1225.1431", "26.1225.1430-2-g7d26c4d"))
        assertTrue(newerThan("26.1225.1430", "26.1225.1430-rc1"))
    }
}
