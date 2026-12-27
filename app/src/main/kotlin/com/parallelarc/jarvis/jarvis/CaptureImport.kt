package com.parallelarc.jarvis.jarvis

import android.content.Context
import com.parallelarc.jarvis.core.media.Capture
import com.parallelarc.jarvis.core.media.ImportProblem
import com.parallelarc.jarvis.core.media.Kept
import com.parallelarc.jarvis.core.media.MediaImport
import com.parallelarc.jarvis.core.media.wifiDirectAllowed
import com.parallelarc.jarvis.core.media.wifiIsOn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface CaptureImport {
    data class Ready(val kept: Kept) : CaptureImport
    data class Failed(val code: String) : CaptureImport
}

internal suspend fun MediaImport.obtainCapture(context: Context, capture: Capture, timeoutMs: Long): CaptureImport =
    awaitCapture(capture.handle, index.entries, inFlight, problem, timeoutMs, checkWifi = {
        when {
            !wifiIsOn(context) -> "WIFI_OFF"
            !wifiDirectAllowed(context) -> "WIFI_DIRECT_PERMISSION_REQUIRED"
            else -> null
        }
    }) { import(listOf(capture)) }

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
