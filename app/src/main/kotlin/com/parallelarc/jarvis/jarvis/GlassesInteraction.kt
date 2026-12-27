package com.parallelarc.jarvis.jarvis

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

/** A structured question names exactly one recording. Never reuse it for a later wake. */
internal data class VoiceFollowUp(val afterTurn: String, val replyTurnId: String) {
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
