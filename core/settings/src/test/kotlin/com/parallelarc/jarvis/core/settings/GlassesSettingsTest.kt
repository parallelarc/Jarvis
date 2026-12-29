package com.parallelarc.jarvis.core.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassesSettingsTest {
    private val catalogue = loadCatalogue()
    private val display = SettingsState(pair = "pair", product = 259, readAt = 1)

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

    @Test fun optionalFeaturesCannotBeRearmedByTypedWritesRawObjectsOrBackups() {
        for (key in META_BACKGROUND_OFF) {
            val info = catalogue.getValue(key)
            assertEquals(key, Kind.BOOL, info.kind)
            assertTrue(key, info.writable)
            assertFalse(key, info.backupEligible)
            assertFalse(key, canPushRawSetting(key))
            assertTrue(key, canWriteSetting(key, "false"))
            for (v in listOf("true", "1", "TRUE", " on ", "")) assertFalse(key, canWriteSetting(key, v))
        }
        assertFalse(canPushRawSetting("wakeword_enabled"))
        assertFalse(canPushRawSetting("sg_disable_thermal_shutdown"))
        assertTrue(canPushRawSetting("contacts"))
    }

    @Test fun displayDefaultsAreAppliedOnlyAfterACompleteReadOfTheConnectedPair() {
        val expected = setOf("assistant_follow_up_enabled", "assistant_llm_enabled",
            "passive_visual_capture_enabled", "assistant_store_voice_recordings",
            "assistant_store_voice_transcripts", "autocapture_timed_interval_enabled", "smart_reply_enabled")
        fun due(s: SettingsState, full: Boolean = true) =
            s.metaSettingsToDisable(catalogue, "pair", emptySet(), full).toSet()
        assertEquals(expected, due(display))
        assertTrue(due(display, full = false).isEmpty())
        assertTrue(due(display.copy(readAt = null)).isEmpty())
        assertTrue(due(display.copy(unserved = true)).isEmpty())
        assertTrue(due(display.copy(pair = "other")).isEmpty())
        assertTrue(due(display.copy(product = null)).isEmpty())
        assertTrue(due(display.copy(product = 266)).isEmpty())
        assertTrue(due(display.copy(stored = expected.associateWith { "false" })).isEmpty())
    }

    @Test fun museAndBackgroundCaptureAreCorrectedOnSyncWithoutLoopingOrDisarmingWake() {
        val muse = "hatch_enabled"
        val passive = "passive_audio_capture_enabled"
        val shared = setOf("assistant_enabled", "wakeword_enabled", "custom_wake_word_enabled", "camera_use_enabled",
            "cloud_ai_understanding_enabled", "continuous_ai_camera_notification_led_on_pause_enable",
            "sg_display_thermal_mitigation_enabled", "wear_detection_enabled", "cloud_ota_enabled")
        val state = display.copy(stored = shared.associateWith { "true" } + mapOf(muse to "1", passive to "TRUE"))
        fun due(s: SettingsState) = s.metaSettingsToDisable(catalogue, "pair", s.stored.keys, false).toSet()
        assertEquals(setOf(muse, passive), due(state))
        assertEquals(setOf(passive), due(state.copy(pending = mapOf(muse to "false"))))
        assertEquals(setOf(muse), due(state.copy(kept = setOf(passive))))
        assertTrue(due(state.copy(stored = mapOf(muse to "false", passive to "0"))).isEmpty())
        assertTrue(state.metaSettingsToDisable(catalogue, "pair", shared, false).isEmpty())
        assertTrue(shared.all { canWriteSetting(it, "true") })
    }
}
