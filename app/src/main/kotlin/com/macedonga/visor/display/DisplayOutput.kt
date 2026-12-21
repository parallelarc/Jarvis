@file:OptIn(KitInternal::class)

package com.macedonga.visor.display

import com.macedonga.visor.R
import com.macedonga.visor.core.connection.PrompterLook
import com.macedonga.visor.core.connection.PrompterPhase
import com.macedonga.visor.core.connection.Teleprompter
import com.macedonga.visor.dat.BriefingCards
import com.macedonga.visor.dat.DatLayout
import com.macedonga.visor.dat.ToolkitSession
import com.macedonga.visor.kit.KitException
import com.macedonga.visor.kit.protocol.ErrorCode
import com.macedonga.visor.kit.protocol.KitInternal
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class DisplayPath(val label: Int, val hint: Int) {
    TEXT(R.string.hd_text_path, R.string.hd_text_hint),
    TOOLKIT(R.string.toolkit_name_short, R.string.hd_permission_note),
    BRIEFING(R.string.hd_card_path, R.string.hd_card_hint),
}

internal fun displayScript(type: Pattern, digits: String, page: DisplayPage): String = when (type) {
    Pattern.READ -> "贾维斯  $digits"
    Pattern.NATIVE -> "贾维斯  $digits\n日目  未末  晴睛\n0O   1l   Codex"
    Pattern.LIST -> page.heading + "\n" + page.lines.mapIndexed { index, line ->
        val title = page.titleAt(index)
        val short = if (title.codePointCount(0, title.length) <= 12) title else
            title.substring(0, title.offsetByCodePoints(0, 11)) + "…"
        "$short  ${line.detail.substringBefore(" · ")}"
    }.joinToString("\n")
    else -> error("An image needs a layout-capable display")
}

internal data class Delivery(val status: Int, val bytes: Int, val image: String? = null)

/** Screen-scoped. Only close the script or ephemeral card created by this screen. */
internal class DisplayOutput @Inject constructor(
    private val prompter: Teleprompter,
    private val briefing: BriefingCards,
    val toolkit: ToolkitSession,
) {
    @Volatile private var script: String? = null
    @Volatile var preview: BriefingCards.Card? = null
        private set
    val delivered get() = briefing.delivered
    val promptState get() = prompter.state
    val ownsPrompt get() = script != null && prompter.state.value.shown == script

    suspend fun text(value: String, size: Int): Delivery {
        val current = prompter.state.value
        if (current.phase != PrompterPhase.IDLE && current.shown != script) {
            throw KitException(ErrorCode.FAILED, "Teleprompter busy", reason = "script_busy")
        }
        script = value
        prompter.show(value, PrompterLook(sizeSp = size.toDouble(), paged = true, followVoice = false))
        val result = withTimeoutOrNull(8_000) { prompter.state.first { it.phase != PrompterPhase.STARTING } }
        if (result?.phase != PrompterPhase.SHOWING || result.shown != value) {
            throw KitException(ErrorCode.FAILED, "Teleprompter did not open", reason = "script_failed")
        }
        return Delivery(if (result.acknowledged) R.string.hd_prompt_ok else R.string.hd_prompt_timeout, value.encodeToByteArray().size)
    }

    suspend fun render(path: DisplayPath, type: Pattern, digits: String, list: SampleList, size: Int): Delivery {
        if (path == DisplayPath.TEXT) {
            val script = if (type == Pattern.LIST) list.script() else displayScript(type, digits, list.page)
            return text(script, size)
        }
        val frame = withContext(Dispatchers.Default) { testFrame(type, digits, list) }
        if (path == DisplayPath.TOOLKIT) return withContext(Dispatchers.Default) {
            Delivery(R.string.hd_granted, toolkit.showMeasured(OWNER, frame.layout), frame.image)
        }
        // Publish a finished card on the caller thread only if this screen still owns the request.
        val payload = withContext(Dispatchers.Default) { DatLayout.briefing(frame.layout) }
        val card = BriefingCards.Card(OWNER, "preview", "Jarvis", "eye", payload, null)
        briefing.delivered.value = null
        preview = card
        briefing.preview = card
        return Delivery(R.string.hd_card_wait, payload.encodeToByteArray().size, frame.image)
    }

    fun close() {
        val previous = script
        script = null
        if (previous != null && prompter.state.value.shown == previous) prompter.close()
        preview?.let { card ->
            if (briefing.preview === card) briefing.preview = null
            briefing.delivered.compareAndSet(card, null)
        }
        preview = null
        toolkit.closeOnExit(OWNER)
    }

    companion object { const val OWNER = "Jarvis · 高清显示" }
}
