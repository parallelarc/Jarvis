package com.macedonga.visor.language

import com.macedonga.visor.core.settings.SettingsState
import com.macedonga.visor.core.settings.asBool

internal const val VOICE_ASSISTANT = "assistant_enabled"
internal const val VOICE_WAKE = "wakeword_enabled"
internal const val CHINESE_VOICE = "3p_zh_CN.0"

internal enum class VoiceWake { WAITING, ASSISTANT_OFF, WAKE_OFF, ENABLED }

/** The headset master switch and wake word are independent of the phone's assistant. */
internal fun SettingsState.voiceWake(pairId: String?, default: (String) -> String?): VoiceWake = when {
    pairId == null || pair != pairId || readAt == null || unserved -> VoiceWake.WAITING
    VOICE_ASSISTANT in pending || VOICE_WAKE in pending || VOICE_KEY in pending -> VoiceWake.WAITING
    !asBool(stored[VOICE_ASSISTANT] ?: default(VOICE_ASSISTANT)) -> VoiceWake.ASSISTANT_OFF
    !asBool(stored[VOICE_WAKE] ?: default(VOICE_WAKE)) -> VoiceWake.WAKE_OFF
    else -> VoiceWake.ENABLED
}

/** A reconnect may resume the local responder. It may never write a voice, enable a switch or start a recording. */
internal fun SettingsState.canResumeChinese(
    serial: String,
    wake: VoiceWake,
    optedIn: Boolean,
    modelEnabled: Boolean,
    idle: Boolean,
): Boolean = optedIn && idle && modelEnabled && wake == VoiceWake.ENABLED &&
    pair == serial && fullReadOnLink && stored[VOICE_KEY] == CHINESE_VOICE
