package com.parallelarc.jarvis.jarvis

import android.content.Context
import android.net.Uri
import com.parallelarc.jarvis.core.connection.Shutter
import com.parallelarc.jarvis.core.connection.VideoKind
import com.parallelarc.jarvis.core.media.Assembly
import com.parallelarc.jarvis.core.media.CaptureType
import com.parallelarc.jarvis.core.media.Kept
import com.parallelarc.jarvis.core.media.MediaImport
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.WebSocket
import org.json.JSONObject

internal const val ASSET_CHUNK_BYTES = 192 * 1024

/** Keep large assets out of the websocket send queue. Only the matching RPC may consume chunks. */
internal suspend fun streamAsset(
    source: InputStream,
    receipt: JSONObject,
    send: suspend (Long, String) -> Unit,
): JSONObject {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(ASSET_CHUNK_BYTES)
    var offset = 0L
    while (true) {
        val n = source.read(buffer)
        if (n < 0) break
        if (n == 0) continue
        digest.update(buffer, 0, n)
        send(offset, Base64.getEncoder().encodeToString(if (n == buffer.size) buffer else buffer.copyOf(n)))
        offset += n
    }
    require(offset > 0)
    return receipt.put("bytes", offset).put("sha256", digest.digest().joinToString("") { "%02x".format(it) })
}

/** Only the gallery copy of a Display recording contains the composited HUD. */
internal fun openCaptureSource(
    originals: File,
    video: Boolean,
    openGallery: () -> InputStream?,
): Pair<InputStream, String>? {
    val original = File(originals, if (video) Assembly.VIDEO else Assembly.STILL)
    if (video && (File(originals, Assembly.DISPLAY).isFile || !original.isFile)) {
        try {
            openGallery()?.let { return it to "gallery" }
        } catch (_: java.io.FileNotFoundException) {
            // The gallery entry may have been removed since import.
        } catch (_: SecurityException) {
            // The app may no longer have access to the gallery copy.
        }
    }
    return if (original.isFile) original.inputStream() to "original" else null
}

internal class AssetTransfer(
    private val context: Context,
    private val media: MediaImport,
    private val shutter: Shutter,
    private val ready: (WebSocket) -> Boolean,
) {
    private data class Recording(val before: Set<String>, val startedMs: Long, val voiceTurn: String) {
        @Volatile var endedMs: Long? = null
    }
    private val lock = Mutex()
    @Volatile private var recording: Recording? = null
    val busy: Boolean get() = lock.isLocked || recording?.let { it.endedMs == null } == true

    fun recordingEnded() {
        recording?.let { if (it.endedMs == null) it.endedMs = System.currentTimeMillis() }
    }

    fun disconnected() {
        recording = null
    }

    suspend fun request(ws: WebSocket, msg: JSONObject) {
        val id = msg.getString("requestId")
        val result = JSONObject().put("type", "camera.result").put("requestId", id)
        fun fail(code: String) { result.put("ok", false).put("error", code) }
        if (!lock.tryLock()) {
            fail("CAMERA_BUSY")
            ws.send(result.toString())
            return
        }
        try {
            val action = msg.getString("action")
            val video = action != "photo"
            val handle = when (action) {
                "start", "timed", "stop" -> {
                    val duration = msg.optInt("durationSec")
                    if (action == "timed" && duration !in 1..120) return fail("INVALID_DURATION")
                    if (action != "stop") {
                        if (shutter.recording.first()) return fail("ALREADY_RECORDING")
                        media.refresh()
                        delay(400)
                        if (!ready(ws) || shutter.recording.first()) return fail("CAMERA_BUSY")
                        val candidate = Recording(media.captures.value.map { it.handle }.toSet(),
                            System.currentTimeMillis(), msg.optString("voiceTurn"))
                        if (!shutter.video(VideoKind.VIDEO)) return fail("START_UNCONFIRMED")
                        recording = candidate
                        result.put("recording", "started").put("recordingTurn", candidate.voiceTurn)
                        if (action == "start") {
                            result.put("ok", true)
                            return
                        }
                        withTimeoutOrNull(duration * 1000L) { shutter.recording.first { !it } }
                    }
                    val active = recording ?: return fail("NO_OWNED_RECORDING")
                    result.put("recordingTurn", active.voiceTurn)
                    if (shutter.recording.first()) {
                        // A new recording after the wearer stopped ours belongs to the wearer.
                        if (active.endedMs != null || recording !== active) return fail("RECORDING_CHANGED")
                        if (!shutter.stop()) return fail("STOP_UNCONFIRMED")
                    }
                    recording = null
                    result.put("recording", "stopped")
                    awaitNewVideo(active) ?: return fail("VIDEO_NOT_IDENTIFIED")
                }
                "video", "photo" -> msg.getString("captureId")
                else -> return fail("UNKNOWN_ACTION")
            }
            result.put("captureId", handle)
            if (!ready(ws)) return fail("BRIDGE_CHANGED")
            val kept = when (val outcome = imported(handle, video)) {
                is CaptureImport.Failed -> return fail(outcome.code)
                is CaptureImport.Ready -> outcome.kept
            }
            val (stream, sourceKind) = openCaptureSource(media.index.originals(kept.handle), video) {
                context.contentResolver.openInputStream(Uri.parse(kept.uri))
            } ?: return fail("SOURCE_UNAVAILABLE")
            result.put("source", sourceKind)
                .put("takenAt", kept.takenAt)
            stream.use { input ->
                withTimeoutOrNull(165_000L) {
                    streamAsset(input, result) { offset, payload ->
                        while (ws.queueSize() > 1024 * 1024 && ready(ws)) delay(25)
                        check(ready(ws))
                        check(ws.send(JSONObject().put("type", "camera.chunk").put("requestId", id)
                            .put("captureId", handle).put("offset", offset).put("data", payload).toString()))
                    }
                } ?: return fail("TRANSFER_TIMEOUT")
            }
            result.put("ok", true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            fail("ASSET_TRANSFER_FAILED")
        } finally {
            lock.unlock()
            ws.send(result.toString())
        }
    }

    private suspend fun awaitNewVideo(active: Recording): String? {
        val end = active.endedMs ?: System.currentTimeMillis()
        repeat(16) {
            media.refresh()
            delay(550)
            val matches = media.captures.value.filter {
                it.isVideo && it.handle !in active.before &&
                    it.takenAtMillis?.let { t -> t in (active.startedMs - 2_000)..(end + 2_000) } == true
            }
            if (matches.isNotEmpty()) return matches.singleOrNull()?.handle
        }
        return null
    }

    private suspend fun imported(handle: String, video: Boolean): CaptureImport {
        val missing = CaptureImport.Failed("ASSET_UNAVAILABLE")
        fun match(kept: Kept) = if ((kept.type == CaptureType.VIDEO) == video) CaptureImport.Ready(kept) else missing
        media.index.entries.value[handle]?.let { return match(it) }
        media.refresh()
        delay(500)
        val capture = media.captures.value.firstOrNull {
            it.handle == handle && it.isMedia && it.isVideo == video
        } ?: return missing
        val old = media.keepOnGlasses
        try {
            media.keepOnGlasses = { true }
            return when (val outcome = media.obtainCapture(context, capture, 120_000L)) {
                is CaptureImport.Ready -> match(outcome.kept)
                is CaptureImport.Failed -> outcome
            }
        } finally {
            media.keepOnGlasses = old
        }
    }
}
