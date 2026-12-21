package com.macedonga.visor.language

import com.macedonga.visor.core.settings.SettingsState
import org.junit.Assert.*
import org.junit.Test

class VoiceWakeTest {
    private val selectedSerial = "unit-test"
    private val enabled = SettingsState(
        pair = selectedSerial, readAt = 1, fullReadOnLink = true,
        stored = mapOf(VOICE_ASSISTANT to "true", VOICE_WAKE to "1", VOICE_KEY to CHINESE_VOICE),
    )
    private fun SettingsState.checkWake() = voiceWake(selectedSerial) { key ->
        when (key) {
            VOICE_ASSISTANT -> "false"
            VOICE_WAKE -> "true"
            else -> null
        }
    }

    @Test fun masterOffWithWakeWordOnDoesNotPromiseAWorkingMicrophone() {
        assertEquals(VoiceWake.ASSISTANT_OFF, enabled.copy(stored = mapOf(VOICE_WAKE to "true")).checkWake())
        assertEquals(VoiceWake.WAKE_OFF, enabled.copy(stored = enabled.stored + (VOICE_WAKE to "false")).checkWake())
        assertEquals(VoiceWake.ENABLED, enabled.copy(stored = enabled.stored - VOICE_WAKE).checkWake())
    }

    @Test fun waitForAllSwitchesIncludingALateLanguageAcknowledgement() {
        for (key in listOf(VOICE_ASSISTANT, VOICE_WAKE, VOICE_KEY)) {
            assertEquals(VoiceWake.WAITING, enabled.copy(pending = mapOf(key to "true")).checkWake())
        }
        assertEquals(VoiceWake.WAITING, enabled.copy(pair = "different").checkWake())
        assertEquals(VoiceWake.WAITING, enabled.copy(readAt = null).checkWake())
        assertEquals(VoiceWake.WAITING, enabled.copy(unserved = true).checkWake())
        assertEquals(VoiceWake.ENABLED, enabled.copy(pending = mapOf("unrelated" to "true")).checkWake())
    }

    @Test fun noAutomaticLanguageChangeNoOtherPairNoCachedStatus() {
        fun resume(state: SettingsState) = state.canResumeChinese(selectedSerial, state.checkWake(), true, true, true)
        assertTrue(resume(enabled))
        assertFalse(resume(enabled.copy(fullReadOnLink = false)))
        assertFalse(resume(enabled.copy(pair = "other")))
        assertFalse(resume(enabled.copy(stored = enabled.stored + (VOICE_KEY to "en_US.mai_01"))))
        assertFalse(resume(enabled.copy(stored = enabled.stored + (VOICE_ASSISTANT to "false"))))
        assertFalse(resume(enabled.copy(stored = enabled.stored + (VOICE_WAKE to "false"))))
    }

    @Test fun noActivationWithoutConsentOrWhenAnotherInputHasTheMic() {
        for (optIn in listOf(false, true)) for (model in listOf(false, true)) for (idle in listOf(false, true)) {
            assertEquals(optIn && model && idle, enabled.canResumeChinese(selectedSerial, enabled.checkWake(), optIn, model, idle))
        }
    }
}
