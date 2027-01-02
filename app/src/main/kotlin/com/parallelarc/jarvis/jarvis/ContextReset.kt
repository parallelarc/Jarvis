package com.parallelarc.jarvis.jarvis

import androidx.annotation.StringRes
import com.parallelarc.jarvis.R
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject

internal enum class ContextReset(@StringRes val notice: Int) {
    DONE(R.string.chat_reset_done),
    BUSY(R.string.chat_reset_busy),
    CHANGED(R.string.chat_reset_changed),
    OFFLINE(R.string.chat_reset_offline),
    UNSUPPORTED(R.string.chat_reset_unsupported),
    FAILED(R.string.chat_reset_failed),
    UNKNOWN(R.string.chat_reset_unknown),
}

/** A confirmation belongs to one host and one thread. Never retry on another route. */
internal fun BridgeRoute.resetContext(expected: String): ContextReset {
    if (expected.isBlank()) return ContextReset.CHANGED
    val body = JSONObject().put("expectedThreadId", expected).toString()
    val request = request("$base/api/v1/master-thread/reset")
        .post(body.toRequestBody("application/json".toMediaType())).build()
    val once = client.newBuilder().retryOnConnectionFailure(false)
        .followRedirects(false).followSslRedirects(false).callTimeout(35, TimeUnit.SECONDS).build()
    return try {
        once.newCall(request).execute().use { response ->
            if (response.code == 404) return ContextReset.UNSUPPORTED
            val result = JSONObject(response.body.string())
            val next = result.opt("threadId") as? String
            when {
                response.isSuccessful && result.optBoolean("ok") &&
                    !next.isNullOrBlank() && next != expected -> ContextReset.DONE
                result.optString("error") == "BUSY" -> ContextReset.BUSY
                result.optString("error") == "CONTEXT_CHANGED" -> ContextReset.CHANGED
                result.optString("error") == "CONTEXT_RESET_FAILED" -> ContextReset.FAILED
                else -> ContextReset.UNKNOWN
            }
        }
    } catch (_: IOException) {
        ContextReset.UNKNOWN
    } catch (_: JSONException) {
        ContextReset.UNKNOWN
    }
}
