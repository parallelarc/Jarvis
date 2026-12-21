package com.macedonga.visor.display

import com.macedonga.visor.core.assistant.Assistant
import com.macedonga.visor.core.assistant.LabMode
import com.macedonga.visor.core.assistant.renderVoiceCards
import com.macedonga.visor.core.assistant.voiceCard
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.connection.PrompterLook
import com.macedonga.visor.core.connection.PrompterPhase
import com.macedonga.visor.core.connection.Teleprompter
import com.macedonga.visor.core.connection.isDisplayBuild
import com.macedonga.visor.core.session.LinkState
import javax.inject.Inject
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull

/** A slow or declined display must never block the mic, the native response or the follow-up window. */
class VoiceLens @Inject constructor(
    private val assistant: Assistant,
    private val connection: GlassesConnection,
    private val prompter: Teleprompter,
) {
    suspend fun run() {
        val lab = assistant.labVoice
        val available = connection.state.map {
            it.link == LinkState.READY && isDisplayBuild(it.info?.build)
        }.distinctUntilChanged()
        val cards = combine(available, lab.mode, lab.feedback, lab.report, assistant.buttonState) {
            display, mode, feedback, voice, button ->
            when {
                !display || mode == LabMode.MOCK -> null
                mode == LabMode.PARTNER || mode == LabMode.CODEX -> voiceCard(voice, feedback)
                else -> voiceCard(button, feedback)
            }
        }
        val owner = Any()
        val look = PrompterLook(sizeSp = 28.0, paged = true, followVoice = false)
        suspend fun settled() = withTimeoutOrNull(8_000) {
            prompter.state.first { it.phase != PrompterPhase.STARTING && it.phase != PrompterPhase.CLOSING }
        }
        var owns = false
        renderVoiceCards(cards, show = { page ->
            val current = settled()
            if (current == null || (owns && (current.owner !== owner || !current.acknowledged))) false
            else {
                owns = prompter.showOwned(owner, page, look, starting = !owns)
                owns && settled()?.let { it.owner === owner && it.acknowledged } == true
            }
        }, release = {
            if (owns) prompter.closeOwned(owner)
            owns = false
        }, unavailable = lab::feedbackUnavailable)
    }
}
