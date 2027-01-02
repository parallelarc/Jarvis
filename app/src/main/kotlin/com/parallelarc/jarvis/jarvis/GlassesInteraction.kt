package com.parallelarc.jarvis.jarvis

import org.json.JSONObject

/** A lost link or an explicit off-head report ends the current presentation. */
internal fun glassesAvailable(ready: Boolean, mount: String?, hinge: String?): Boolean =
    ready && mount != "DOFF" && hinge != "CLOSED"

/** A turn keeps its identity across streaming, manual navigation and reconnection. */
internal class GlassesPresentation {
    private val stopped = linkedSetOf<String>()

    @Synchronized
    fun stop(turnId: String): Boolean {
        if (turnId.isBlank() || !stopped.add(turnId)) return false
        if (stopped.size > 128) stopped.remove(stopped.first())
        return true
    }

    @Synchronized
    fun allows(turnId: String): Boolean = turnId.isNotBlank() && turnId !in stopped

    fun canEndConversation(eventTurn: String, activeTurn: String, phase: JarvisPhase): Boolean =
        targetsCurrent(eventTurn, activeTurn) && allows(eventTurn) &&
            (phase == JarvisPhase.THINKING || phase == JarvisPhase.SPEAKING)

    fun targetsCurrent(eventTurn: String, activeTurn: String): Boolean =
        eventTurn.isNotBlank() && eventTurn == activeTurn
}

internal fun acceptRemoteHud(available: Boolean, manual: Boolean, localPages: Int): Boolean =
    available && !manual && localPages == 0

/** A button event can stop only the interaction that produced the visible frame. */
internal fun LensFrame.matchesVoice(turnId: String, phase: JarvisPhase): Boolean =
    turnId.isNotBlank() && voiceTurn == turnId && when (mode) {
        "start" -> phase == JarvisPhase.STARTING || phase == JarvisPhase.RECORDING
        "listen", "ask", "follow", "choice" -> phase == JarvisPhase.RECORDING
        "think", "stream" -> phase == JarvisPhase.THINKING || phase == JarvisPhase.SPEAKING
        "speak" -> phase == JarvisPhase.SPEAKING
        else -> false
    }

/** The bridge counts Unicode code points. Kotlin's String offsets count UTF-16 units, including skipped Markdown. */
internal class SpeechOffsets {
    private var extraUnits = 0

    fun convert(raw: String, start: Int, end: Int): Pair<Int, Int> {
        val from = start + extraUnits
        extraUnits += raw.length - raw.codePointCount(0, raw.length)
        return from to (end + extraUnits)
    }
}

internal const val THINKING_HUD = "◐ Jarvis 思考中…"

/** A silent Codex turn can finish with an empty summary or just an idle snapshot. */
internal class ThinkingHud {
    enum class Finish { LEAVE, CLOSE, RESTORE }

    private var owner = ""
    private var previousDeck = ""

    @Synchronized fun begin(turn: String, followUpDeck: String) {
        owner = turn
        previousDeck = followUpDeck
    }

    @Synchronized fun finish(
        event: String, current: String, shown: String?, canUpdate: Boolean, deck: String,
    ): Finish {
        if (event.isBlank() || event != owner || event != current) return Finish.LEAVE
        owner = ""
        if (!canUpdate || shown != THINKING_HUD) return Finish.LEAVE
        return if (previousDeck.isNotBlank() && previousDeck == deck) Finish.RESTORE else Finish.CLOSE
    }
}

/** Keep the original numbering. Even one malformed option invalidates the whole picker. */
internal fun lensQuestion(summary: JSONObject): LensQuestion? {
    if (!summary.optBoolean("listenAfter") || summary.optString("replyTurnId").isBlank()) return null
    val title = summary.opt("questionTitle") as? String ?: return null
    val choices = summary.optJSONArray("options") ?: return null
    if (title.isBlank() || choices.length() == 0) return null
    return LensQuestion(title, List(choices.length()) { index ->
        (choices.opt(index) as? String)?.takeIf { it.isNotBlank() } ?: return null
    })
}

/** A structured question names exactly one reply. Never reuse it for a later wake. */
internal data class VoiceFollowUp(val afterTurn: String, val replyTurnId: String, val question: LensQuestion? = null) {
    fun recordingId(newId: () -> String): String? = when {
        replyTurnId.isEmpty() -> newId()
        replyTurnId != afterTurn && QUESTION_REPLY.matches(replyTurnId) -> replyTurnId
        else -> null
    }

    private companion object {
        val QUESTION_REPLY = Regex("qa_[0-9a-f]{32}")
    }
}

/** Codex can request thinking time independently of the normal hands-free window. */
internal fun followUpTimeout(extended: Boolean): Double =
    if (extended) FOLLOW_UP_NO_SPEECH_TIMEOUT_SEC * 2 else FOLLOW_UP_NO_SPEECH_TIMEOUT_SEC

/** A reply is bound to one conversation key from the notification list. */
internal fun <T> exactReplyTarget(target: String, candidates: List<T>, key: (T) -> String): T? =
    if (target.isBlank()) null else candidates.singleOrNull { key(it) == target }

/** Display can report the same wake with two interaction IDs. Keep dismissing both native
 * overlays, but let just the first one start a local turn. Called under the lens lock. */
internal class HardwareWakeGate {
    private var lastAt: Long? = null
    private var pending: String? = null

    fun detect(id: String, now: Long): Boolean {
        if (lastAt?.let { now - it in 0L until 800L } == true) return false
        lastAt = now
        pending = id
        return true
    }

    fun takeDismissal(id: String): Boolean {
        if (pending != id) return false
        pending = null
        return true
    }
}
