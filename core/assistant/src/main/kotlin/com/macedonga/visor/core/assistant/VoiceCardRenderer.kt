package com.macedonga.visor.core.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

/** Replace pending pages when voice moves on. Do not reopen a script the wearer or another app dismissed. */
suspend fun renderVoiceCards(
    cards: Flow<VoiceCard?>,
    show: suspend (String) -> Boolean,
    release: () -> Unit,
    unavailable: (Boolean) -> Unit,
    spacingMs: Long = 450,
    pageMs: Long = 1_500,
    holdMs: Long = 6_000,
) {
    var turn: String? = null
    var blocked = false
    var nextAt = 0L
    fun clear() {
        runCatching(release)
        turn = null
    }
    try {
        cards.distinctUntilChanged().collectLatest { card ->
            if (card == null) {
                clear()
                unavailable(false)
                return@collectLatest
            }
            // Never resurrect a previous answer when enabling captions, relaunching, or reconnecting.
            if (turn != card.turn) {
                if (card.terminal) {
                    clear()
                    return@collectLatest
                }
                turn = card.turn
                blocked = false
                unavailable(false)
            }
            if (blocked) return@collectLatest
            try {
                for ((i, page) in card.pages.withIndex()) {
                    if (i > 0) delay(pageMs)
                    delay((nextAt - System.nanoTime() / 1_000_000L).coerceAtLeast(0))
                    nextAt = System.nanoTime() / 1_000_000L + spacingMs
                    if (!show(page)) {
                        blocked = true
                        unavailable(true)
                        release()
                        return@collectLatest
                    }
                }
                if (card.terminal) {
                    delay(holdMs)
                    clear()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                blocked = true
                unavailable(true)
                runCatching(release)
            }
        }
    } finally {
        clear()
    }
}
