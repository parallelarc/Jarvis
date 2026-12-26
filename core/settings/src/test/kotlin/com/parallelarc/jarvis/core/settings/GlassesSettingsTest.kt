package com.parallelarc.jarvis.core.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassesSettingsTest {
    @Test
    fun wakeGateCanOnlyBeRearmedAndChimeRemainsIndependent() {
        assertTrue(canWriteSetting("wakeword_enabled", "true"))
        for (value in listOf("false", "0", "", "off", "FALSE")) {
            assertFalse(canWriteSetting("wakeword_enabled", value))
        }
        assertTrue(canWriteSetting("wakeword_sound_enabled", "false"))
        assertTrue(canWriteSetting("custom_wake_word_enabled", "false"))
        assertFalse(canWriteSetting("sg_disable_thermal_shutdown", "true"))
    }
}
