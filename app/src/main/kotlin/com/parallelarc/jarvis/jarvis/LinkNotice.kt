package com.parallelarc.jarvis.jarvis

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

/** A presentation hint, never a delivery receipt or a reason to resend a command. */
internal enum class LinkNotice(val wire: String) {
    CLEAR("clear"), RETRYING("retry"), STALLED("stalled")
}

// Match the local page socket in live.js. One full reconnect attempt can take nine seconds.
internal const val RECONNECT_HINT_MS = 1_800L
internal const val CHECK_PHONE_MS = 12_000L

internal suspend fun Flow<Boolean>.reportInterruption(
    notice: MutableStateFlow<LinkNotice>,
    wait: suspend (Long) -> Unit = { delay(it) },
) {
    try {
        distinctUntilChanged().collectLatest { interrupted ->
            if (!interrupted) {
                notice.value = LinkNotice.CLEAR
                return@collectLatest
            }
            wait(RECONNECT_HINT_MS)
            notice.value = LinkNotice.RETRYING
            wait(CHECK_PHONE_MS - RECONNECT_HINT_MS)
            notice.value = LinkNotice.STALLED
        }
    } finally {
        notice.value = LinkNotice.CLEAR
    }
}
