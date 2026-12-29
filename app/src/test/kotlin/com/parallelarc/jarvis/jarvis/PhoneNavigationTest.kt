package com.parallelarc.jarvis.jarvis

import com.parallelarc.jarvis.AccountsKey
import com.parallelarc.jarvis.AdvancedKey
import com.parallelarc.jarvis.AppsKey
import com.parallelarc.jarvis.AssistantSettingsKey
import com.parallelarc.jarvis.DeviceKey
import com.parallelarc.jarvis.EventLogKey
import com.parallelarc.jarvis.FlagsKey
import com.parallelarc.jarvis.GlassesKey
import com.parallelarc.jarvis.LanguageKey
import com.parallelarc.jarvis.LoginKey
import com.parallelarc.jarvis.MetaAiKey
import com.parallelarc.jarvis.LiveSettingsKey
import com.parallelarc.jarvis.NotifyAppsKey
import com.parallelarc.jarvis.PhoneAccessKey
import com.parallelarc.jarvis.PrompterKey
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.RequestLogKey
import com.parallelarc.jarvis.TopicKey
import com.parallelarc.jarvis.outside.phoneDeveloperModeEnabled
import com.parallelarc.jarvis.settings.Need
import com.parallelarc.jarvis.settings.Topic
import com.parallelarc.jarvis.settings.displayPages
import com.parallelarc.jarvis.settings.matchesAssistantSettings
import com.parallelarc.jarvis.settings.pageHits
import com.parallelarc.jarvis.settings.phoneNeeds
import com.parallelarc.jarvis.settings.shownOn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneNavigationTest {
    @Test fun connectionAndVoiceSettingsCanBeFoundByTask() {
        listOf(" IP ", "Mac 地址", "TailScale", "自动跟随", "备用地址", "唤醒", "小爱", "播报", "录入唤醒词").forEach {
            assertTrue(it, matchesAssistantSettings(it))
        }
        assertFalse(matchesAssistantSettings("  "))
        assertFalse(matchesAssistantSettings("照片导入"))
    }

    @Test fun nativeLanguagePageIsAbsentFromSettingsAndSearch() {
        assertTrue(Topic.CARDS.flatten().none { it.title == R.string.topic_language })
        assertEquals(null, Topic.of("tts_speak_speed"))
        for (product in listOf(259, 266, null)) {
            val pages = pageHits(product)
            assertTrue(pages.none { it.first == R.string.topic_language || it.third == LanguageKey })
            assertEquals(1, pages.count { it.third == AssistantSettingsKey })
        }
    }

    @Test fun glassesSettingsDoNotExposeSignInOrTheStandaloneAssistant() {
        for (product in listOf(259, 266, null)) {
            val pages = pageHits(product)
            assertEquals(R.string.glasses_title, pages.single { it.third == GlassesKey }.first)
            assertTrue(pages.none { it.third in setOf(LoginKey, AccountsKey, MetaAiKey) })
            assertEquals(1, pages.count { it.third == AssistantSettingsKey })
        }
    }

    @Test fun settingsSearchKeepsDiagnosticsAndOmitsLegacyTools() {
        val retired = setOf(FlagsKey, RequestLogKey, LiveSettingsKey, AccountsKey, TopicKey(Topic.BAND.name))
        for (product in listOf(259, 266, null)) {
            val pages = pageHits(product).map { it.third }
            assertTrue(pages.none { it in retired })
            assertTrue(pages.containsAll(listOf(PhoneAccessKey, AdvancedKey, DeviceKey, EventLogKey)))
            assertFalse(Topic.BAND.shownOn(product))
            assertFalse(Topic.META_AI.shownOn(product))
            assertTrue(Topic.PHOTOS.shownOn(product))
        }
    }

    @Test fun onlyCuratedKeysCanAppearAsSettingsOrPinnedControls() {
        val keys = Topic.deviceTopics.flatMap { it.keys }
        assertEquals(keys.distinct(), keys)
        for (key in listOf("live_ai_enabled", "assistant_enabled", "wakeword_enabled", "spotify_tap_enabled",
            "enable_calendar_event_alert", "action_button_assistant_custom_prompt", "unknown_firmware_key")) {
            assertEquals(key, null, Topic.of(key))
        }
        assertEquals(Topic.WEAR, Topic.of("battery_saver_mode_enabled"))
        assertEquals(Topic.NOTIFICATIONS, Topic.of("sg_do_not_disturb"))
        assertEquals(Topic.PRIVACY, Topic.of("assistant_store_voice_recordings"))
    }

    @Test fun permissionChecklistFollowsNotificationForwarding() {
        val base = listOf(Need.NEARBY, Need.MIC, Need.NOTIFY, Need.WIFI)
        assertEquals(base, phoneNeeds(false))
        assertEquals(base + Need.LISTENER, phoneNeeds(true))
    }

    @Test fun retiredAppsDoNotAppearInSearchOrReplaceNotificationFiltering() {
        for (product in listOf(259, 266, null)) {
            val pages = pageHits(product)
            assertTrue(pages.none { it.third == AppsKey || it.first == R.string.apps_title || it.first == R.string.webapps_row })
            assertTrue(pages.any { it.third == NotifyAppsKey })
            assertEquals(product == 259, pages.any { it.first == R.string.wifi_networks })
        }
    }

    @Test fun releaseIgnoresAnEnabledPhoneDeveloperSettingFromAnUpgradeOrBackup() {
        for (requested in listOf(true, false)) {
            assertFalse(phoneDeveloperModeEnabled(requested, debugBuild = false))
            assertEquals(requested, phoneDeveloperModeEnabled(requested, debugBuild = true))
        }
        assertEquals(null, Topic.of("developer_mode"))
    }

    @Test fun prompterRemainsSearchableForDisplayGlassesOnly() {
        val entry = displayPages(259).single { it.third == PrompterKey }
        assertEquals(R.string.prompter_title, entry.first)
        assertEquals(R.string.prompter_script, entry.second)
        assertTrue(displayPages(266).none { it.third == PrompterKey })
        assertTrue(displayPages(null).none { it.third == PrompterKey })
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
