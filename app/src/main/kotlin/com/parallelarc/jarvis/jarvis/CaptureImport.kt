package com.parallelarc.jarvis.jarvis

import android.content.Context
import com.parallelarc.jarvis.core.media.Capture
import com.parallelarc.jarvis.core.media.ImportProblem
import com.parallelarc.jarvis.core.media.Kept
import com.parallelarc.jarvis.core.media.MediaImport
import com.parallelarc.jarvis.core.media.wifiDirectAllowed
import com.parallelarc.jarvis.core.media.wifiIsOn
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface CaptureImport {
    data class Ready(val kept: Kept) : CaptureImport
    data class Failed(val code: String) : CaptureImport
}

internal fun captureWifiProblem(context: Context): String? = when {
    !wifiIsOn(context) -> "WIFI_OFF"
    !wifiDirectAllowed(context) -> "WIFI_DIRECT_PERMISSION_REQUIRED"
    else -> null
}

internal suspend fun MediaImport.obtainCapture(context: Context, capture: Capture, timeoutMs: Long): CaptureImport =
    awaitCapture(capture.handle, index.entries, inFlight, problem, timeoutMs, { captureWifiProblem(context) }) {
        import(listOf(capture))
    }

// The camera status notification may be lost. Never substitute an old or ambiguous album entry.
internal suspend fun awaitShutterPhotos(
    before: Set<String>,
    started: Long,
    timeoutMs: Long,
    refresh: () -> Unit,
    captures: () -> List<Capture>,
): List<Capture> = withTimeoutOrNull(timeoutMs) {
    var found: List<Capture>
    do {
        refresh()
        delay(300)
        val now = System.currentTimeMillis()
        found = captures().filter {
            it.handle !in before && it.isMedia && !it.isVideo &&
                it.takenAtMillis?.let { time -> time in (started - 2_000)..(now + 2_000) } == true
        }
    } while (found.isEmpty())
    found
}.orEmpty()

// Let the previous recording drain without cancelling or taking over a user's microphone.
internal suspend fun awaitCameraMic(busy: () -> Boolean): Boolean = withTimeoutOrNull(2_500L) {
    while (busy()) delay(100)
    true
} ?: false

// A failed attempt stays in problem until the next job starts. Never let it abort a queued retry.
internal suspend fun awaitCapture(
    handle: String,
    entries: StateFlow<Map<String, Kept>>,
    pending: StateFlow<Set<String>>,
    problems: StateFlow<ImportProblem?>,
    timeoutMs: Long,
    checkWifi: () -> String?,
    start: () -> Unit,
): CaptureImport {
    entries.value[handle]?.let { return CaptureImport.Ready(it) }
    if (handle !in pending.value) {
        checkWifi()?.let { return CaptureImport.Failed(it) }
        start()
    }
    return withTimeoutOrNull(timeoutMs) {
        combine(entries, pending, problems) { saved, active, problem ->
            val kept = saved[handle]
            when {
                kept != null -> CaptureImport.Ready(kept)
                handle in active || problem == null || handle !in problem.handles -> null
                else -> CaptureImport.Failed(when (problem.kind) {
                    ImportProblem.Kind.WIFI_OFF -> "WIFI_OFF"
                    ImportProblem.Kind.NOT_ALLOWED -> "WIFI_DIRECT_PERMISSION_REQUIRED"
                    else -> "IMPORT_${problem.kind.name}"
                })
            }
        }.filterNotNull().first()
    } ?: CaptureImport.Failed("HD_IMPORT_TIMEOUT")
}
