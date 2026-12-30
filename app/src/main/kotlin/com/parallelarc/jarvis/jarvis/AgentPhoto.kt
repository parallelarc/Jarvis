package com.parallelarc.jarvis.jarvis

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal val PHOTO_NAME = Regex("""[a-zA-Z0-9_.-]{1,240}\.(?:png|jpe?g)""", RegexOption.IGNORE_CASE)
private const val PHOTO_LIMIT = 24L * 1024 * 1024

internal suspend fun photoBytes(client: OkHttpClient, request: Request): ByteArray? =
    suspendCancellableCoroutine { result ->
        val call = client.newCall(request)
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = result.resume(null)
            override fun onResponse(call: Call, response: Response) {
                result.resume(runCatching {
                    response.use {
                        val body = it.body
                        if (!it.isSuccessful || body.contentLength() > PHOTO_LIMIT || body.source().request(PHOTO_LIMIT + 1)) null
                        else body.bytes()
                    }
                }.getOrNull())
            }
        })
    }

internal fun decodeAttachment(bytes: ByteArray): ImageBitmap {
    val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
    return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        require(!info.isAnimated && info.mimeType in setOf("image/jpeg", "image/png"))
        val w = info.size.width
        val h = info.size.height
        val scale = minOf(1.0, 2048.0 / maxOf(w, h))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetSize(maxOf(1, (scale * w).roundToInt()), maxOf(1, (scale * h).roundToInt()))
    }.asImageBitmap()
}

internal fun lensPreview(image: ImageBitmap): String? {
    val scale = minOf(1.0, 528.0 / image.width, 312.0 / image.height)
    val bitmap = Bitmap.createScaledBitmap(image.asAndroidBitmap(), maxOf(1, (image.width * scale).roundToInt()),
        maxOf(1, (image.height * scale).roundToInt()), true)
    val stream = ByteArrayOutputStream()
    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 84, stream)) return null
    return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(stream.toByteArray())
}
