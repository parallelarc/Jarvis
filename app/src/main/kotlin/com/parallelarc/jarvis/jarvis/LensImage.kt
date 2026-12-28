@file:OptIn(KitInternal::class)

package com.parallelarc.jarvis.jarvis

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import com.macedonga.visor.kit.protocol.KitInternal
import com.macedonga.visor.kit.protocol.Layout
import com.parallelarc.jarvis.band.VirtualGesture
import com.parallelarc.jarvis.dat.BriefingCards
import com.parallelarc.jarvis.dat.DatLayout
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

private const val IMAGE_OPEN_MS = 14_000L
private const val IMAGE_HOLD_MS = 22_000L
internal const val LENS_BASE = "https://jarvis-lens.invalid/"

internal class ImageFailure(val code: String) : Exception(code)

internal fun imageBlock(
    available: Boolean, manualReading: Boolean, phase: JarvisPhase, bandReady: Boolean,
    webSpeechGap: Boolean = false,
): String? = when {
    !available -> "DISPLAY_UNAVAILABLE"
    manualReading -> "MANUAL_READING"
    phase != JarvisPhase.IDLE && phase != JarvisPhase.THINKING &&
        !(phase == JarvisPhase.SPEAKING && webSpeechGap) -> "VOICE_BUSY"
    !bandReady -> "DISPLAY_CONTROL_UNAVAILABLE"
    else -> null
}

/**
 * Closing the prompter restores the previous tab, which can be Quick Controls.
 * Back once before going up. From home, Back can put the display to sleep.
 * Never repeat Back or send a selection, even when a photo was prefetched.
 */
internal suspend fun enterBriefing(
    prepare: suspend () -> Unit,
    asleep: () -> Boolean,
    send: suspend (VirtualGesture) -> Unit,
    settle: suspend () -> Unit = { delay(650L) },
) {
    prepare()
    if (asleep()) throw ImageFailure("DISPLAY_CONTROL_UNAVAILABLE")
    send(VirtualGesture.BACK)
    settle()
    if (asleep()) prepare()
    if (asleep()) throw ImageFailure("DISPLAY_CONTROL_UNAVAILABLE")
    send(VirtualGesture.SCROLL_UP)
}

internal fun imageSize(width: Int, height: Int, fullScreen: Boolean = false): Pair<Int, Int> {
    require(width > 0 && height > 0)
    val scale = if (fullScreen) minOf(600.0 / width, 600.0 / height, 1.0) else minOf(504.0 / width, 320.0 / height, 1.0)
    return maxOf(1, (width * scale).roundToInt()) to maxOf(1, (height * scale).roundToInt())
}

/** Decode at lens size, including EXIF orientation. Never send the original file or its metadata to the panel. */
internal class LensPhoto(val bytes: ByteArray, val png: Boolean) {
    val type = if (png) "image/png" else "image/jpeg"
    // Both the card's content hash and the fetch URL change, even for A → B → A.
    val url = LENS_BASE + UUID.randomUUID() + if (png) ".png" else ".jpg"
    val card = BriefingCards.Card(
        "jarvis", "picture", "Jarvis", "bell",
        DatLayout.briefing(Layout {
            gap = 6
            text("Jarvis")
            image(url) { height = 248 }
        }), null,
    )
    val cardRequests = AtomicInteger()
    val matchingHashes = AtomicInteger()
    val submitted = CompletableDeferred<Unit>()
    val transferred = CompletableDeferred<Unit>()

    companion object {
        fun decode(data: String, fullScreen: Boolean = false): LensPhoto {
            require(data.length in 1..11_184_812)
            val raw = Base64.getDecoder().decode(data)
            require(raw.size in 1..8 * 1024 * 1024)
            val source = ImageDecoder.createSource(ByteBuffer.wrap(raw))
            val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                require(info.mimeType in setOf("image/png", "image/jpeg") && !info.isAnimated)
                val (w, h) = imageSize(info.size.width, info.size.height, fullScreen)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSize(w, h)
            }
            return try {
                val stream = ByteArrayOutputStream()
                val png = bitmap.hasAlpha()
                val format = if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                require(bitmap.compress(format, 90, stream))
                LensPhoto(stream.toByteArray(), png)
            } finally {
                bitmap.recycle()
            }
        }
    }
}

internal fun imageReceipt(photo: LensPhoto?, error: String? = null): JSONObject = JSONObject()
    .put("ok", error == null).put("error", error)
    .put("submitted", photo?.submitted?.isCompleted == true)
    .put("imageTransferred", photo?.transferred?.isCompleted == true)
    .put("displayed", JSONObject.NULL).put("route", "briefing")

/** One ephemeral picture, shared by the panel and both on-device fetch transports. */
@Singleton
class LensImage @Inject constructor() {
    private class Owner(val job: Job, val photo: LensPhoto) {
        @Volatile var opened = false
    }
    @Volatile private var owner: Owner? = null
    @Volatile private var generation = 0L
    internal val current: LensPhoto? get() = owner?.photo
    val active: Boolean get() = owner != null
    internal fun lookup(url: String) = current?.takeIf { it.url == url }

    @Synchronized
    fun dismiss() {
        generation++
        val old = owner
        owner = null
        old?.job?.cancel()
    }

    @Synchronized
    private fun replace(next: Owner, expected: Long): Boolean {
        if (expected != generation) throw ImageFailure("IMAGE_CANCELLED")
        val old = owner
        if (old != null && !old.opened) throw ImageFailure("IMAGE_BUSY")
        generation++
        owner = next
        old?.job?.cancel()
        return old != null
    }

    @Synchronized
    private fun finish(request: Owner, restore: () -> Unit) {
        if (owner !== request) return
        owner = null
        if (request.job.isActive) restore()
    }

    internal suspend fun show(
        decode: () -> LensPhoto,
        guard: () -> String?,
        openPanel: suspend (LensPhoto) -> Unit,
        reply: (JSONObject) -> Unit,
        restore: () -> Unit,
        asleep: () -> Boolean = { false },
    ) {
        var photo: LensPhoto? = null
        var replied = false
        fun guardDisplay() {
            guard()?.let { throw ImageFailure(it) }
        }
        try {
            val expected = generation
            guardDisplay()
            val image = decode()
            photo = image
            coroutineScope {
                guardDisplay()
                val request = Owner(coroutineContext[Job]!!, image)
                val replacing = replace(request, expected)
                try {
                    val sent = withTimeoutOrNull(IMAGE_OPEN_MS) {
                        // An awake panel can refresh in place. A sleeping display can still prefetch.
                        val refresh = replacing && !asleep()
                        if (refresh) withTimeoutOrNull(6_000L) { image.submitted.await() }
                        if (!refresh || !image.submitted.isCompleted || asleep()) {
                            guardDisplay()
                            openPanel(image)
                        }
                        image.submitted.await()
                        image.transferred.await()
                        true
                    }
                    if (sent != true) throw ImageFailure(
                        if (image.submitted.isCompleted) "IMAGE_FETCH_TIMEOUT" else "DISPLAY_OPEN_TIMEOUT",
                    )
                    coroutineContext.ensureActive()
                    request.opened = true
                    replied = true
                    reply(imageReceipt(image))
                    delay(IMAGE_HOLD_MS)
                } finally {
                    finish(request, restore)
                }
            }
        } catch (e: Exception) {
            val code = when (e) {
                is ImageFailure -> e.code
                is CancellationException -> "IMAGE_CANCELLED"
                is IllegalArgumentException, is IOException -> "INVALID_IMAGE"
                else -> "DISPLAY_REQUEST_FAILED"
            }
            if (!replied) reply(imageReceipt(photo, code))
            if (e is CancellationException) throw e
        }
    }
}
