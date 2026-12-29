package com.parallelarc.jarvis.jarvis

import com.parallelarc.jarvis.AboutKey
import com.parallelarc.jarvis.AccountsKey
import com.parallelarc.jarvis.AdvancedKey
import com.parallelarc.jarvis.AppsKey
import com.parallelarc.jarvis.AssistantSettingsKey
import com.parallelarc.jarvis.BackupKey
import com.parallelarc.jarvis.FlagsKey
import com.parallelarc.jarvis.GlassesKey
import com.parallelarc.jarvis.LanguageKey
import com.parallelarc.jarvis.LiveKey
import com.parallelarc.jarvis.LiveSettingsKey
import com.parallelarc.jarvis.LoginKey
import com.parallelarc.jarvis.MetaAiKey
import com.parallelarc.jarvis.NotifyAppsKey
import com.parallelarc.jarvis.PhoneAccessKey
import com.parallelarc.jarvis.PrompterKey
import com.parallelarc.jarvis.RequestLogKey
import com.parallelarc.jarvis.TopicKey
import com.parallelarc.jarvis.WakeWordKey
import com.parallelarc.jarvis.WifiNetworksKey
import com.parallelarc.jarvis.outside.phoneDeveloperModeEnabled
import com.parallelarc.jarvis.settings.Need
import com.parallelarc.jarvis.settings.Topic
import com.parallelarc.jarvis.settings.phoneNeeds
import com.parallelarc.jarvis.settings.profilePages
import com.parallelarc.jarvis.settings.shownOn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneNavigationTest {
    @Test fun profileShowsOnlyEssentialCompanionDestinations() {
        val base = listOf(
            AssistantSettingsKey,
            WakeWordKey,
            GlassesKey,
            PhoneAccessKey,
            BackupKey(),
            AdvancedKey,
            AboutKey,
        )
        assertEquals(
            listOf(
                AssistantSettingsKey,
                WakeWordKey,
                GlassesKey,
                WifiNetworksKey,
                PhoneAccessKey,
                BackupKey(),
                AdvancedKey,
                AboutKey,
            ),
            profilePages(259),
        )
        assertEquals(base, profilePages(266))
        assertEquals(base, profilePages(null))
    }

    @Test fun retiredPagesAndLegacyDeviceTopicsAreAbsentFromProfile() {
        val retired = setOf(
            PrompterKey,
            LiveKey,
            LiveSettingsKey,
            NotifyAppsKey,
            AppsKey,
            LanguageKey,
            LoginKey,
            AccountsKey,
            MetaAiKey,
            FlagsKey,
            RequestLogKey,
            TopicKey(Topic.BAND.name),
            TopicKey(Topic.NOTIFICATIONS.name),
            TopicKey(Topic.CONTROLS.name),
            TopicKey(Topic.SOUND.name),
            TopicKey(Topic.HEARING.name),
            TopicKey(Topic.WEAR.name),
            TopicKey(Topic.CAMERA.name),
            TopicKey(Topic.PHOTOS.name),
            TopicKey(Topic.PRIVACY.name),
        )
        assertTrue(Topic.CARDS.isEmpty())
        assertTrue(Topic.deviceTopics.isEmpty())
        for (product in listOf(259, 266, null)) {
            val pages = profilePages(product)
            assertTrue(pages.none { it in retired })
            for (topic in Topic.entries) {
                assertFalse(topic.shownOn(product))
            }
        }
        for (key in listOf(
            "sg_do_not_disturb",
            "battery_saver_mode_enabled",
            "wear_detection_enabled",
            "assistant_store_voice_recordings",
            "resolution_and_framerate",
            "developer_mode",
            "tts_speak_speed",
            "unknown_firmware_key",
        )) {
            assertEquals(key, null, Topic.of(key))
        }
    }

    @Test fun optimalJarvisDefaultsCannotBeTurnedOffWhileBackupAddressAndReasoningStayEditable() {
        val mutated = JarvisConfig(
            enabled = false,
            serverUrl = "http://192.168.1.8:18768",
            autoDiscover = false,
            token = "backup-token-1234",
            reasoningEffort = "HIGH",
            hudEnabled = false,
            handsFreeWake = false,
            disableNativeHeyMeta = false,
            fullDuplexBargeIn = true,
            continuousFollowUp = false,
        ).enforced()
        assertTrue(mutated.enabled)
        assertTrue(mutated.autoDiscover)
        assertTrue(mutated.hudEnabled)
        assertTrue(mutated.handsFreeWake)
        assertTrue(mutated.disableNativeHeyMeta)
        assertFalse(mutated.fullDuplexBargeIn)
        assertTrue(mutated.continuousFollowUp)
        assertEquals("http://192.168.1.8:18768", mutated.serverUrl)
        assertEquals("backup-token-1234", mutated.token)
        assertEquals("high", mutated.reasoningEffort)
    }

    @Test fun codexReasoningEffortNormalizesAndChangesWithoutReconnecting() {
        assertEquals(CodexReasoningEffort.LOW, CodexReasoningEffort.fromWire("low"))
        assertEquals(CodexReasoningEffort.MEDIUM, CodexReasoningEffort.fromWire("medium"))
        assertEquals(CodexReasoningEffort.HIGH, CodexReasoningEffort.fromWire("HIGH"))
        assertEquals(CodexReasoningEffort.XHIGH, CodexReasoningEffort.fromWire(" xhigh "))
        assertEquals(CodexReasoningEffort.MEDIUM, CodexReasoningEffort.fromWire("unknown"))
        assertEquals(CodexReasoningEffort.MEDIUM, CodexReasoningEffort.fromWire(null))

        val base = JarvisConfig(reasoningEffort = "medium").enforced()
        val updated = base.copy(reasoningEffort = "xhigh").enforced()
        assertEquals("xhigh", updated.reasoningEffort)
        assertFalse(base.requiresReconnect(updated, autoConnected = true))
        assertFalse(base.requiresReconnect(updated, autoConnected = false))
        assertEquals("medium", base.copy(reasoningEffort = "invalid").enforced().reasoningEffort)
    }

    @Test fun onlyExplicitMacChangesCanReplaceTheOfflinePhoneChoice() {
        val state = org.json.JSONObject().put("reasoningEffort", "high")
        val msg = org.json.JSONObject().put("type", "bridge.welcome").put("state", state)
        assertEquals(null, reasoningPreferenceUpdate(msg))
        msg.put("type", "state.sync")
        assertEquals(null, reasoningPreferenceUpdate(msg))
        msg.put("reasoningChanged", true)
        assertEquals("high", reasoningPreferenceUpdate(msg))
        state.put("reasoningEffort", "unsupported")
        assertEquals(null, reasoningPreferenceUpdate(msg))
    }

    @Test fun permissionChecklistExcludesNotificationListenerByDefault() {
        val base = listOf(Need.NEARBY, Need.MIC, Need.NOTIFY, Need.WIFI)
        assertEquals(base, phoneNeeds())
        assertEquals(base, phoneNeeds(false))
        assertFalse(Need.LISTENER in phoneNeeds())
    }

    @Test fun releaseIgnoresAnEnabledPhoneDeveloperSettingFromAnUpgradeOrBackup() {
        for (requested in listOf(true, false)) {
            assertFalse(phoneDeveloperModeEnabled(requested, debugBuild = false))
            assertEquals(requested, phoneDeveloperModeEnabled(requested, debugBuild = true))
        }
        assertEquals(null, Topic.of("developer_mode"))
    }

    @Test fun historySearchIncludesQuestionsAndAnswersAndKeepsChronology() {
        val question = JarvisChatTurn("a", "Mac 怎么连接", "已连接")
        val answer = JarvisChatTurn("b", "查看地址", "打开 Mac 设置")
        val photo = JarvisChatTurn("c", "", "", hasVisualContext = true)
        val turns = listOf(question, answer, photo)
        assertEquals(listOf(question, answer), filterHistory(turns, " mac "))
        assertEquals(listOf(answer), filterHistory(turns, "地址"))
        assertTrue(filterHistory(turns, "无结果").isEmpty())
        assertEquals(turns, filterHistory(turns, " "))
    }
}
