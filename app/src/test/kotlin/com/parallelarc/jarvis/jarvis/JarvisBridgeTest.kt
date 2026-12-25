package com.parallelarc.jarvis.jarvis

import org.junit.Assert.assertEquals
import org.junit.Test

class JarvisBridgeTest {
    @Test
    fun normalizesHttpLanAndTailscaleUrls() {
        assertEquals("ws://192.168.1.16:18768/ws/bridge", normalizeBridgeWsUrl("http://192.168.1.16:18768"))
        assertEquals("ws://127.0.0.1:18768/ws/bridge", normalizeBridgeWsUrl("127.0.0.1:18768/"))
        assertEquals("ws://100.88.12.34:18768/ws/bridge", normalizeBridgeWsUrl("http://100.88.12.34:18768/ws/bridge"))
        assertEquals("wss://mac.tailnet.ts.net/ws/bridge", normalizeBridgeWsUrl("https://mac.tailnet.ts.net/"))
        assertEquals("http://192.168.1.16:18768", normalizeHttpBaseUrl("ws://192.168.1.16:18768/ws/bridge"))
        assertEquals("https://mac.tailnet.ts.net", normalizeHttpBaseUrl("wss://mac.tailnet.ts.net/ws/bridge"))
    }
}
