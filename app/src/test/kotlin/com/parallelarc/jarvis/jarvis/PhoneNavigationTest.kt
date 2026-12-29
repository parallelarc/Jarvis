package com.parallelarc.jarvis.jarvis

import com.parallelarc.jarvis.settings.matchesAssistantSettings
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
