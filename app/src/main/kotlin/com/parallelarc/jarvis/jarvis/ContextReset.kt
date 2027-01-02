package com.parallelarc.jarvis.jarvis

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject

internal enum class ContextReset(val notice: String) {
    DONE("已清空上下文，下一问将从新对话开始"),
    BUSY("Jarvis 正在处理任务，请空闲后再试"),
    CHANGED("当前对话已变化，请重新确认"),
    OFFLINE("请先连接 Jarvis 主机"),
    UNSUPPORTED("请先更新 Jarvis 主机"),
    FAILED("清空失败，已保留当前对话"),
    UNKNOWN("未收到清空结果，请检查连接"),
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
