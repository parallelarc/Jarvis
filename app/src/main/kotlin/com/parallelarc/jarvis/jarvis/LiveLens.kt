package com.parallelarc.jarvis.jarvis

import androidx.annotation.StringRes
import com.parallelarc.jarvis.appString
import com.parallelarc.jarvis.R
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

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
    // A local choice never sends a question.select event to the host.
    val localSelection: CompletableDeferred<Int?>? = null,
    // Only phone-generated notices can be localized. Text from the user or host remains verbatim.
    @StringRes val messageId: Int? = null,
) {
    val hasLocalizedLabels: Boolean get() = messageId != null || localSelection != null
    val displayText: String get() = when {
        messageId != null -> appString(messageId)
        localSelection != null -> appString(R.string.lens_verify)
        else -> text
    }
    val displayOptions: List<String> get() =
        if (localSelection != null) listOf(appString(R.string.lens_send)) else options

    val pageable get() = count > 1 && mode in setOf("read", "speak", "follow", "stream")
    val voiceTurn get() = when (mode) {
        "follow" -> followUpTurn
        "start", "listen", "ask", "choice", "think", "stream", "speak" -> turn
        else -> ""
    }
}

internal fun systemFrame(mode: String, @StringRes message: Int, turn: String = "") =
    LensFrame(mode, text = appString(message), turn = turn, messageId = message)

@Singleton
class LiveLens @Inject constructor() {
    internal var now: () -> Long = { System.nanoTime() / 1_000_000L }
    internal var preview: suspend (String, JarvisChatImage) -> String? = { _, _ -> null }
    internal var onHidden: () -> Unit = {}
    internal var onWakeAudio: (String) -> Unit = {}
    private var wakeRevision: Long? = null
    private var wakeDeadline = 0L
    internal var onPaint: (LensFrame) -> Unit = {}
    internal var onPage: (LensFrame, String) -> Boolean = { _, _ -> false }
    internal var onInterrupt: (LensFrame) -> Boolean = { false }
    internal var onChoice: (LensFrame) -> Boolean = { false }
    private val current = MutableStateFlow(LensFrame())
    internal val frames = current.asStateFlow()
    // Independent of the content stream. A connection hint must never redraw the page.
    internal val hostNotice = MutableStateFlow(LinkNotice.CLEAR)
    internal val pageInterrupted = MutableStateFlow(false)
    private val paintedVersion = MutableStateFlow(0)
    internal val contentVersion = paintedVersion.asStateFlow()
    private var client: Any? = null
    private var pageId: String? = null
    private var hiddenPage: Pair<String, Long>? = null
    private var shutter: CameraCover? = null
    internal class CameraCover(val turn: String, val page: String, val deadline: Long)
    private val lease = MutableStateFlow(0L)
    internal val leaseUntil = lease.asStateFlow()
    private var drawn: LensFrame? = null
    private var lastInput: Long? = null
    private var imageAck: CompletableDeferred<Boolean>? = null
    private var base = LensFrame()
    private var sequence = 0L
    @Volatile internal var enabled = false
        private set

    @Synchronized internal fun enable(value: Boolean) {
        enabled = value
        if (!value) {
            pageInterrupted.value = false
            client = null
            paintedVersion.value = 0
            lease.value = 0L
            clear()
        }
    }

    @Synchronized internal fun active() = enabled && client != null && now() < lease.value
    @Synchronized internal fun isOwner(owner: Any) = enabled && client === owner

    // Ready is sent only by a visible page. Older sockets cannot renew, turn or dismiss its replacement.
    @Synchronized internal fun attach(owner: Any, page: String? = null) {
        if (!enabled) return
        cancelVoicePrompt()
        wakeRevision = null
        client = owner
        // A reconnect can drop again before the first paint. Keep its original outage timer.
        if (page == null) pageInterrupted.value = false
        pageId = page
        shutter = null
        hiddenPage = null
        paintedVersion.value = 0
        drawn = null
        lease.value = now() + LEASE_MS
    }

    @Synchronized internal fun detach(owner: Any, hidden: Boolean = false) {
        if (client !== owner) return
        pageInterrupted.value = !hidden && pageId != null && shutter == null && (drawn != null || pageInterrupted.value)
        hiddenPage = if (hidden && active() && drawn != null) pageId?.let { it to now() } else null
        cancelVoicePrompt()
        pageId = null
        client = null
        paintedVersion.value = 0
        drawn = null
        lease.value = 0L
        if (hidden) onHidden()
        shutter = null
    }

    // Only the first hide immediately following our shutter can be a camera overlay.
    @Synchronized internal fun expectCamera(turn: String) {
        shutter = pageId?.takeIf { active() && turn.isNotBlank() }?.let { CameraCover(turn, it, now() + 3_000L) }
    }

    @Synchronized internal fun cameraCover(turn: String): CameraCover? {
        val shot = shutter ?: return null
        if (shot.turn != turn || shot.page != hiddenPage?.first || now() > shot.deadline) return null
        return CameraCover(turn, shot.page, now() + 12_000L)
    }

    @Synchronized internal fun canResumeCamera(cover: CameraCover, turn: String) =
        cover.turn == turn && now() <= cover.deadline && resumed(cover.page)

    // Screen state and visibility travel on different channels. A prior exit or a dead socket
    // cannot arm a later sleep. A different document must never inherit the wake.
    @Synchronized internal fun sleepingPage(sleptAt: Long?): String? {
        val (page, hiddenAt) = hiddenPage ?: return null
        return page.takeIf { enabled && sleptAt != null && hiddenAt - sleptAt in -500L..1_500L }
    }

    @Synchronized internal fun resumed(page: String) = active() && pageId == page && drawn != null

    @Synchronized internal fun heartbeat(owner: Any): Boolean {
        if (!enabled || client !== owner) return false
        lease.value = now() + LEASE_MS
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
        pageInterrupted.value = false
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

    // Only a tap on this exact, painted page can confirm a borderline turn. No host RPC.
    internal suspend fun confirmVoice(turn: String, timeoutMs: Long = 8_000, eligible: () -> Boolean): Boolean {
        val choice = CompletableDeferred<Int?>()
        val page = synchronized(this) {
            if (turn.isBlank() || !active() || imageAck != null || !eligible()) return false
            val prompt = LensQuestion(appString(R.string.lens_verify), listOf(appString(R.string.lens_send)))
            present(prompt.frame(turn).copy(localSelection = choice))
            client
        }
        return try {
            val selected = withTimeoutOrNull(timeoutMs) { choice.await() }
            synchronized(this) {
                selected == 0 && active() && client === page && current.value.localSelection === choice && eligible()
            }
        } finally {
            synchronized(this) {
                choice.complete(null)
                if (current.value.localSelection === choice) clear()
            }
        }
    }

    private fun cancelVoicePrompt() {
        val f = current.value
        if (f.localSelection != null && f.turn.isNotBlank()) clear()
    }

    // The chime belongs to a live wake, never to the snapshot used on reconnect or redraw.
    @Synchronized internal fun presentWake(turn: String) {
        if (!active()) return
        val start = LensFrame("start", turn = turn)
        present(start)
        if (current.value.copy(revision = 0) == start) {
            wakeRevision = current.value.revision
            wakeDeadline = now() + 600L
        }
    }

    @Synchronized internal fun takeWakeCue(owner: Any, revision: Long): Boolean {
        if (client !== owner || wakeRevision != revision) return false
        wakeRevision = null
        return active() && current.value.revision == revision && now() < wakeDeadline
    }

    /** Keep one current frame for reconnect. Only a visible connected app can draw it. */
    @Synchronized internal fun present(frame: LensFrame): Boolean {
        if (!enabled) return false
        if (frame.localSelection !== current.value.localSelection) cancelVoicePrompt()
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
        cancelVoicePrompt()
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
        current.value.localSelection?.complete(null)
        shutter = null
        hiddenPage = null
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
