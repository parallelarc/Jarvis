package com.parallelarc.jarvis.jarvis

import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ContextResetTest {
    private fun route(code: Int, body: String): BridgeRoute {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals("POST", req.method)
            assertEquals("https://[::1]:18770/api/v1/master-thread/reset", req.url.toString())
            assertEquals("Bearer test", req.header("Authorization"))
            val json = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
            assertEquals(1, json.length())
            assertEquals("current", json.getString("expectedThreadId"))
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code)
                .message("response").body(body.toResponseBody()).build()
        }.build()
        return BridgeRoute("https://[::1]:18770", client, "test", ipv6 = true)
    }

    @Test fun onlyNewConfirmedBindingCountsAsSuccess() {
        for (id in listOf("", "current", "fresh")) {
            val result = route(200, JSONObject().put("ok", true).put("threadId", id).toString())
            assertEquals(if (id == "fresh") ContextReset.DONE else ContextReset.UNKNOWN, result.resetContext("current"))
        }
        assertEquals(ContextReset.UNKNOWN, route(200, "invalid").resetContext("current"))
        assertEquals(ContextReset.UNSUPPORTED, route(404, "").resetContext("current"))
        assertEquals(ContextReset.BUSY, route(409, """{"error":"BUSY"}""").resetContext("current"))
        assertEquals(ContextReset.CHANGED, route(409, """{"error":"CONTEXT_CHANGED"}""").resetContext("current"))
        assertEquals(ContextReset.FAILED, route(502, """{"error":"CONTEXT_RESET_FAILED"}""").resetContext("current"))
    }

    @Test fun missingBindingOrNetworkErrorDoesNotRetry() {
        var requests = 0
        val client = OkHttpClient.Builder().addInterceptor { requests++; throw IOException() }.build()
        val route = BridgeRoute("https://[::1]:18770", client)
        assertEquals(ContextReset.CHANGED, route.resetContext(" "))
        assertEquals(0, requests)
        assertEquals(ContextReset.UNKNOWN, route.resetContext("current"))
        assertEquals(1, requests)
    }
}
