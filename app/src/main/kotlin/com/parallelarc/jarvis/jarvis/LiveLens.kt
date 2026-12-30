package com.parallelarc.jarvis.jarvis

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class LensQuestion(val title: String, val options: List<String>) {
    fun frame(turn: String) = LensFrame("choice", title, count = options.size, turn = turn, options = options)
}

/** The browser sends only a painted revision. The phone keeps ownership of the corresponding turn. */
internal data class LensFrame(
    val mode: String = "home",
    val text: String = "",
    val index: Int = 0,
    val count: Int = 0,
    val turn: String = "",
    val revision: Long = 0,
    val picture: String? = null,
    val visual: LensVisual? = null,
    // A follow-up can show the previous answer while a different turn owns the microphone.
    val followUpTurn: String = "",
    val options: List<String> = emptyList(),
    // A local gesture exercise has no microphone or conversation turn. Never forward its input.
    val localSelection: CompletableDeferred<Int?>? = null,
) {
    val pageable get() = count > 1 && mode in setOf("read", "speak", "follow", "stream")
    val voiceTurn get() = when (mode) {
        "follow" -> followUpTurn
        "start", "listen", "ask", "choice", "think", "stream", "speak" -> turn
        else -> ""
    }
}

@Singleton
class LiveLens @Inject constructor() {
    internal var now: () -> Long = { System.nanoTime() / 1_000_000L }
    internal var preview: suspend (String, JarvisChatImage) -> String? = { _, _ -> null }
    internal var onPaint: (LensFrame) -> Unit = {}
    internal var onPage: (LensFrame, String) -> Boolean = { _, _ -> false }
    internal var onInterrupt: (LensFrame) -> Boolean = { false }
    internal var onChoice: (LensFrame) -> Boolean = { false }
    private val current = MutableStateFlow(LensFrame())
    internal val frames = current.asStateFlow()
    private val paintedVersion = MutableStateFlow(0)
    internal val contentVersion = paintedVersion.asStateFlow()
    private var client: Any? = null
    private var leaseUntil = 0L
    private var drawn: LensFrame? = null
    private var lastPaint = -1L
    private var lastInput: Long? = null
    private var imageAck: CompletableDeferred<Boolean>? = null
    private var base = LensFrame()
    private var sequence = 0L
    @Volatile internal var enabled = false
        private set

    @Synchronized internal fun enable(value: Boolean) {
        enabled = value
        if (!value) {
            client = null
            paintedVersion.value = 0
            leaseUntil = 0L
            clear()
        }
    }

    @Synchronized internal fun active() = enabled && client != null && now() < leaseUntil
    @Synchronized internal fun isOwner(owner: Any) = enabled && client === owner

    // Ready is sent only by a visible page. Older sockets cannot renew, turn or dismiss its replacement.
    @Synchronized internal fun attach(owner: Any) {
        if (!enabled) return
        client = owner
        paintedVersion.value = 0
        drawn = null
        leaseUntil = now() + LEASE_MS
    }

    @Synchronized internal fun detach(owner: Any, hidden: Boolean = false) {
        if (client !== owner) return
        client = null
        paintedVersion.value = 0
        drawn = null
        if (hidden) leaseUntil = 0L
    }

    // A tunnel can reset while the browser is still visible. Keep only the last unpainted update
    // for the remainder of the existing lease. An explicit page hide relinquishes it immediately.
    @Synchronized internal fun remainingLease() = if (enabled) {
        (leaseUntil - now()).coerceIn(0L, LEASE_MS)
    } else 0L

    @Synchronized internal fun pending(revision: Long) =
        current.value.revision == revision && (!enabled || lastPaint != revision)


    @Synchronized internal fun heartbeat(owner: Any): Boolean {
        if (!enabled || client !== owner) return false
        leaseUntil = now() + LEASE_MS
        return true
    }

    @Synchronized internal fun confirmContent(owner: Any, revision: Long?, version: Int?) {
        if (isOwner(owner) && revision != null && drawn?.revision == revision && version == AGENT_CONTENT_VERSION) {
            paintedVersion.value = version
        }
    }

    @Synchronized internal fun acknowledge(owner: Any, revision: Long): Boolean {
        if (!heartbeat(owner) || revision != current.value.revision) return false
        drawn = current.value
        lastPaint = revision
        onPaint(current.value)
        imageAck?.complete(true)
        return true
    }

    @Synchronized internal fun step(owner: Any, revision: Long, action: String): Boolean {
        val painted = drawn ?: return false
        val f = current.value
        if (client !== owner || !active() || painted.revision != revision) return false
        val time = now()
        if (action == "interrupt") {
            if (f.localSelection != null) {
                return f.revision == revision && f.localSelection.complete(null)
            }
            // A tick or text delta may already be in flight. Only the same turn and phase can still be stopped.
            if (f.voiceTurn.isBlank() || painted.voiceTurn != f.voiceTurn || painted.mode != f.mode) return false
            if (!onInterrupt(f)) return false
        } else if (f.mode == "choice") {
            if (f.revision != revision || f.index !in f.options.indices || f.count != f.options.size) return false
            if (f.localSelection?.isCompleted == true) return false
            if (action == "select") {
                if (!(f.localSelection?.complete(f.index) ?: onChoice(f))) return false
            } else {
                val offset = when (action) {
                    "next" -> 1
                    "prev" -> -1
                    else -> return false
                }
                if (f.index + offset !in f.options.indices) return false
                present(f.copy(index = f.index + offset, revision = 0))
            }
        } else {
            if (f.revision != revision || !f.pageable || action !in setOf("next", "prev")) return false
            if (action == "next" && f.index >= f.count - 1 || action == "prev" && f.index == 0) return false
            if (lastInput?.let { time - it < 200L } == true) return false
            if (!onPage(f, action)) return false
        }
        lastInput = time
        drawn = null
        return true
    }

    /** True means the foreground web page owns this update. Otherwise keep using the native HUD. */
    @Synchronized internal fun present(frame: LensFrame): Boolean {
        if (!enabled) return false
        base = frame
        if (imageAck == null && current.value.copy(revision = 0) != frame) {
            current.value = frame.copy(revision = ++sequence)
        }
        return active()
    }

    /** A tool may show a chart while the rest of the same answer is still arriving. */
    @Synchronized internal fun rememberUnderPicture(frame: LensFrame) {
        if (imageAck != null && frame.turn.isNotBlank() && frame.turn == base.turn) base = frame
    }

    @Synchronized internal fun picture(data: String): CompletableDeferred<Boolean>? {
        if (!active()) return null
        imageAck?.complete(false)
        val ack = CompletableDeferred<Boolean>()
        imageAck = ack
        current.value = LensFrame(mode = "image", picture = data, revision = ++sequence)
        return ack
    }

    @Synchronized internal fun restorePicture(ack: CompletableDeferred<Boolean>) {
        if (imageAck !== ack) return
        imageAck = null
        ack.complete(false)
        current.value = base.copy(revision = ++sequence)
    }

    @Synchronized internal fun clear() {
        drawn = null
        base = LensFrame()
        imageAck?.complete(false)
        imageAck = null
        current.value = base.copy(revision = ++sequence)
    }

    private companion object {
        const val LEASE_MS = 3500L
    }
}
