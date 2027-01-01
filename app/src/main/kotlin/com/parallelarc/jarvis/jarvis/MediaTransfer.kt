package com.parallelarc.jarvis.jarvis

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

internal const val ASSET_CHUNK_BYTES = 512 * 1024

// Only send fixed codes. IOException messages can contain the endpoint or a local path.
internal class MediaFailure(val code: String) : IOException(code)

/** Acknowledgement is per block. Keep the same bytes and offset until the Mac confirms the write. */
internal suspend fun streamAsset(
    source: InputStream,
    receipt: JSONObject,
    blockSize: () -> Int = { ASSET_CHUNK_BYTES },
    send: suspend (Long, ByteArray) -> Unit,
): JSONObject {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(ASSET_CHUNK_BYTES)
    var offset = 0L
    while (true) {
        val n = source.read(buffer, 0, blockSize())
        if (n < 0) break
        if (n == 0) continue
        digest.update(buffer, 0, n)
        send(offset, if (n == buffer.size) buffer else buffer.copyOf(n))
        offset += n
    }
    require(offset > 0 || receipt.optLong("totalBytes", -1L) == 0L)
    return receipt.put("bytes", offset).put("sha256", digest.digest().joinToString("") { "%02x".format(it) })
}

/** The route comes from the authenticated command, never from a URL in a message or a later discovery. */
internal class MediaTransfer(
    private val route: BridgeRoute,
    private val requestId: String,
    private val ticket: String,
    private val lane: Mutex,
    private val voiceBusy: () -> Boolean,
    private val allowed: () -> Boolean,
) {
    private val client = route.connectionClient().newBuilder()
        .connectionPool(ConnectionPool())
        .dispatcher(Dispatcher())
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .writeTimeout(45, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()
    private var blockSize = 32 * 1024

    private suspend fun exchange(part: String, offset: Long, data: ByteArray? = null): ByteArray {
        val done = part == "done"
        val mime = if (done) "application/json" else "application/octet-stream"
        val request = route.request("${route.base}/api/v1/media")
            .header("X-Jarvis-Request", requestId)
            .header("X-Jarvis-Ticket", ticket)
            .header("X-Jarvis-Part", part)
            .header("X-Jarvis-Offset", offset.toString())
            .apply { if (data != null) post(data.toRequestBody(mime.toMediaType())) }
            .build()
        repeat(4) { attempt ->
            if (attempt > 0) delay(400L shl (attempt - 1))
            val (code, body) = lane.withLock {
                // Only one media block competes for uplink bandwidth. Let speech go first.
                while (!done && voiceBusy() && allowed()) delay(100)
                if (!allowed()) throw MediaFailure("BRIDGE_CHANGED")
                val start = System.nanoTime()
                val response = try {
                    // The OS can buffer the entire POST before the peer has received it.
                    val sender = if (!done && data != null && data.size > 128 * 1024) {
                        client.newBuilder().readTimeout(50, TimeUnit.SECONDS).build()
                    } else client
                    sender.newCall(request).executeBlock(download = data == null)
                } catch (_: javax.net.ssl.SSLPeerUnverifiedException) {
                    throw MediaFailure("MEDIA_TLS_FAILED")
                } catch (e: IOException) {
                    if (attempt == 3) throw MediaFailure(when (e) {
                        is java.io.InterruptedIOException -> "MEDIA_UPLOAD_TIMEOUT"
                        is javax.net.ssl.SSLException -> "MEDIA_TLS_FAILED"
                        else -> "MEDIA_NETWORK_ERROR"
                    })
                    0 to byteArrayOf()
                }
                val elapsed = (System.nanoTime() - start) / 1_000_000
                if (!done) {
                    blockSize = when {
                        response.first != 200 || elapsed > 2_000 -> maxOf(8 * 1024, blockSize / 2)
                        elapsed < 1_200 -> minOf(ASSET_CHUNK_BYTES, blockSize * 2)
                        else -> blockSize
                    }
                }
                response
            }
            if (code == 200) return body
            if (code in 400..499 && code != 408 && code != 429) {
                throw MediaFailure(when (code) {
                    401, 403 -> "MEDIA_AUTH_FAILED"
                    404 -> "MEDIA_SESSION_INVALID"
                    409 -> "MEDIA_RECEIPT_REJECTED"
                    413 -> "MEDIA_BLOCK_TOO_LARGE"
                    else -> "MEDIA_TRANSFER_REJECTED"
                })
            }
        }
        throw MediaFailure("MEDIA_TRANSFER_UNAVAILABLE")
    }

    suspend fun file(source: InputStream, receipt: JSONObject, index: Int = 0) {
        streamAsset(source, receipt, { blockSize }) { offset, bytes -> exchange(index.toString(), offset, bytes) }
    }

    suspend fun images(result: JSONObject) {
        val frames = result.optJSONArray("frames")
        repeat(frames?.length() ?: 1) { index ->
            val frame = frames?.getJSONObject(index) ?: result
            val bytes = frame.remove("jpegBytes") as ByteArray
            // A vision JPEG normally fits in one acknowledged request. Don't probe the
            // round-trip time with many small writes for an already bounded payload.
            if (bytes.size <= ASSET_CHUNK_BYTES) {
                streamAsset(bytes.inputStream(), frame) { offset, data -> exchange(index.toString(), offset, data) }
            } else {
                file(bytes.inputStream(), frame, index)
            }
        }
        finish(result)
    }

    suspend fun finish(receipt: JSONObject) {
        exchange("done", 0, receipt.toString().toByteArray())
    }

    suspend fun download(size: Int): ByteArray {
        require(size in 1..8 * 1024 * 1024)
        val image = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val block = exchange("image", offset.toLong())
            require(block.size in 1..size - offset)
            block.copyInto(image, offset)
            offset += block.size
        }
        return image
    }

    // Closing a timed-out RPC must also stop an in-flight HTTP write.
    private suspend fun Call.executeBlock(download: Boolean): Pair<Int, ByteArray> =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use {
                            val data = if (download && it.code == 200) {
                                if (it.body.contentLength() !in 1L..ASSET_CHUNK_BYTES.toLong()) {
                                    throw IOException("INVALID_MEDIA_LENGTH")
                                }
                                it.body.bytes()
                            } else byteArrayOf()
                            it.code to data
                        }
                        continuation.resume(result)
                    } catch (e: IOException) {
                        continuation.resumeWithException(e)
                    }
                }
            })
        }
}
