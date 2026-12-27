@file:OptIn(KitInternal::class)

package com.parallelarc.jarvis.jarvis

import android.graphics.BitmapFactory
import com.macedonga.visor.kit.KitException
import com.macedonga.visor.kit.protocol.KitInternal
import com.macedonga.visor.kit.protocol.Layout
import com.parallelarc.jarvis.BuildConfig
import com.parallelarc.jarvis.dat.ToolkitProgress
import com.parallelarc.jarvis.dat.ToolkitSession
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

// Includes first-use approval (120s), store installation and DAT session startup.
internal const val IMAGE_OPEN_MS = 360_000L

private class ImageOpenTimeout : Exception()

internal fun imageError(error: Exception) = when (error) {
    is ImageOpenTimeout -> "DISPLAY_OPEN_TIMEOUT"
    is CancellationException -> "IMAGE_CANCELLED"
    is IllegalArgumentException -> "INVALID_IMAGE"
    is KitException -> when (error.reason) {
        "setup_login" -> "DISPLAY_LOGIN_REQUIRED"
        "setup_network" -> "DISPLAY_SETUP_NETWORK"
        "setup_unavailable" -> "DISPLAY_COMPONENT_UNAVAILABLE"
        "setup_declined" -> "DISPLAY_SETUP_DECLINED"
        "setup_timeout" -> "DISPLAY_CONFIRMATION_TIMEOUT"
        "setup_failed" -> "DISPLAY_SETUP_FAILED"
        "session_failed" -> "DISPLAY_SESSION_FAILED"
        "toolkit_app" -> "DISPLAY_COMPONENT_NOT_READY"
        else -> "DISPLAY_REQUEST_FAILED"
    }
    else -> "DISPLAY_REQUEST_FAILED"
}

/** A dismissal after the card was accepted must never send a second RPC result. */
internal suspend fun imageRequest(reply: (JSONObject) -> Unit, show: suspend (submitted: () -> Unit) -> Unit) {
    var sent = false
    try {
        show {
            sent = true
            reply(JSONObject().put("ok", true).put("submitted", true).put("displayed", JSONObject.NULL))
        }
    } catch (e: Exception) {
        if (!sent) reply(JSONObject().put("ok", false).put("error", imageError(e))
            .put("submitted", false).put("displayed", JSONObject.NULL))
    }
}

/** One in-memory response image. DAT fits data URIs to the display and preserves aspect ratio. */
class LensImage @Inject constructor(private val toolkit: Provider<ToolkitSession>) {
    private val owner = AtomicReference<Job?>(null)
    val active: Boolean get() = owner.get() != null

    fun setupStatus(): String = when (val status = toolkit.get().setupProgress) {
        is ToolkitProgress.Asking -> "awaiting_confirmation"
        is ToolkitProgress.Running -> status.step.name.lowercase()
        is ToolkitProgress.Failed -> status.code
        ToolkitProgress.Ready -> "ready"
        ToolkitProgress.Idle -> "unknown"
    }

    fun dismiss() {
        owner.get()?.cancel()
    }

    suspend fun show(data: String, onSetup: (Boolean) -> Unit, submitted: () -> Unit, restore: () -> Unit) = coroutineScope {
        require(data.length in 1..12_000_000)
        val bytes = Base64.getDecoder().decode(data)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outMimeType in setOf("image/png", "image/jpeg"))
        val card = Layout {
            image("data:${bounds.outMimeType};base64,$data") { height = 440 }
            buttons { button("return", "返回文字") }
        }
        val session = toolkit.get()
        val app = BuildConfig.APPLICATION_ID
        val job = coroutineContext[Job]!!
        check(owner.compareAndSet(null, job))
        var restoreText = false
        try {
            val close = async(start = CoroutineStart.UNDISPATCHED) {
                merge(session.clicks(app).filter { it.id == "return" }.map { },
                    session.state(app).drop(1).filter { !it.showing }.map { }).first()
            }
            try {
                val accepted = withTimeoutOrNull(IMAGE_OPEN_MS) {
                    session.show(app, card) { asking ->
                        restoreText = true
                        onSetup(asking)
                    }
                    true
                }
                if (accepted == null) throw ImageOpenTimeout()
                submitted()
                withTimeoutOrNull(60_000L) { close.await() }
                restoreText = true
            } finally {
                close.cancel()
            }
        } finally {
            withContext(NonCancellable) { runCatching { session.close(app) } }
            owner.compareAndSet(job, null)
            if (restoreText && job.isActive) restore()
        }
    }
}
