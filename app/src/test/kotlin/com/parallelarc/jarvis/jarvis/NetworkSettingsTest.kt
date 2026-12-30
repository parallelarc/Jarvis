package com.parallelarc.jarvis.jarvis

import android.app.Application
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE)
class NetworkSettingsTest {
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("test-bridge", Context.MODE_PRIVATE)
    private val old = "http://100.64.0.9:18768"
    private val direct = "https://[2001:db8::7]:18770"

    @Test fun obsoleteRoutesAndCredentialsCannotReappearAfterUpgrade() {
        for (url in listOf(old, "100.64.0.9:18768/", "ws://100.64.0.9:18768/ws/bridge", "bad host", "")) {
            prefs.edit().putString("server_url", url).putString("token", "fixture-only")
                .putString("last_applied_seed_sig", "$old#1").putBoolean("prefer_ipv6", true)
                .putString("last_lan_url", "http://192.168.1.2:18768").putString("last_tailscale_url", old)
                .putString("last_voice_host", "host-a").putString("legacy_voice_host", "host-b")
                .putString("reasoning_effort", "high").apply()
            repeat(2) {
                val cfg = prefs.loadNetwork(old, "fixture-only")
                assertFalse(cfg.configured)
                assertFalse(cfg.preferIpv6)
                assertTrue(bridgeRoutes(cfg, old, null) { true }.isEmpty())
                for (key in listOf("server_url", "token", "last_applied_seed_sig", "last_lan_url", "last_tailscale_url")) {
                    assertFalse(key, prefs.contains(key))
                }
                assertEquals("host-a", prefs.getString("last_voice_host", null))
                assertEquals("host-b", prefs.getString("legacy_voice_host", null))
                assertEquals("high", prefs.getString("reasoning_effort", null))
            }
        }
    }

    @Test fun advancedSettingsSurviveAnOfflineUpgradeAndChangingTheTargetClearsTheSecret() {
        for (url in listOf(direct, "https://mac.example.org:18770", "http://192.168.1.2:18768",
            "http://127.0.0.1:18768", "http://100.64.0.9:18769", "https://mac.ts.net")) {
            val saved = JarvisConfig(serverUrl = url, token = "fixture-only", preferIpv6 = ipv6Endpoint(url))
            prefs.edit().saveNetwork(saved).apply()
            val restored = prefs.loadNetwork("", "")
            assertEquals(saved, restored)
            assertEquals(saved, restored.withAddress(" $url "))
            val cleared = restored.withAddress("")
            assertEquals("", cleared.token)
            assertFalse(cleared.preferIpv6)
            assertEquals("", restored.withAddress("https://other.example.org").token)
        }
    }

    @Test fun aNewSeedDoesNotBorrowCredentialsAndAClearedSeedStaysCleared() {
        val target = "http://100.64.0.9:18888"
        prefs.edit().saveNetwork(JarvisConfig(serverUrl = direct, token = "fixture-only", preferIpv6 = true)).apply()
        val cfg = prefs.loadNetwork(target, "")
        assertEquals(target, cfg.serverUrl)
        assertEquals("", cfg.token)
        assertFalse(cfg.preferIpv6)
        prefs.edit().saveNetwork(cfg.withAddress("")).apply()
        assertFalse(prefs.loadNetwork(target, "").configured)
    }
}
