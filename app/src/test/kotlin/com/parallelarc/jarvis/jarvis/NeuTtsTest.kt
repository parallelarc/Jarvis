package com.parallelarc.jarvis.jarvis

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NeuTtsTest {
    @Test fun selectedVoiceSurvivesRestartWithoutSubstitution() {
        assertEquals(listOf("mei", "xiaoai"), SpeechVoice.entries.map { it.id })
        assertEquals("neutts", SpeechVoice.MEI.backend)
        assertEquals("xiaomi", SpeechVoice.XIAO_AI.backend)
        assertEquals(SpeechVoice.MEI, SpeechVoice.saved(null, bundled = true))
        assertEquals(SpeechVoice.XIAO_AI, SpeechVoice.saved(null, bundled = false))
        for (voice in SpeechVoice.entries) {
            assertEquals(voice, SpeechVoice.saved(voice.id, bundled = true))
            assertEquals(voice, SpeechVoice.saved(voice.id, bundled = false))
        }
    }

    @Test fun retiredLocalVoicesStayLocalOnUpgrade() {
        for (id in listOf("wei", "hao")) {
            assertEquals(SpeechVoice.MEI, SpeechVoice.saved(id, bundled = true))
            assertEquals(SpeechVoice.MEI, SpeechVoice.saved(id, bundled = false))
        }
    }

    @Test fun onlyTheSelectedRendererReceivesTheSentence() = runBlocking {
        for (selected in SpeechVoice.entries) {
            val calls = mutableListOf<String>()
            val render = selected.renderer(
                xiaoAi = { text, _ -> calls += "xiaoai:$text" },
                neu = { text, _ -> calls += "mei:$text" },
            )
            render("你好") {}
            assertEquals(listOf("${selected.id}:你好"), calls)
        }
    }

    @Test fun noReplayOnFailureOrCancellationAfterFirstChunk() = runBlocking {
        for (error in listOf(IllegalStateException(), CancellationException())) {
            var chunks = 0
            var xiaoAiCalls = 0
            val speak = SpeechVoice.MEI.renderer(
                xiaoAi = { _, _ -> xiaoAiCalls++ },
                neu = { _, emit -> emit(byteArrayOf(0, 1)); throw error },
            )
            val result = runCatching { speak("继续") { chunks++ } }
            assertEquals(error, result.exceptionOrNull())
            assertEquals(1, chunks)
            assertEquals(0, xiaoAiCalls)
        }
    }

    @Test fun clocksUseExplicitMinutesAndNaturalChineseUnits() {
        assertEquals("下午三点四十五分，十五点四十五分。", neuSegments("下午3点45分，15:45。").single())
        assertEquals("早上九点零五分，十点整，两点半。", neuSegments("早上09:05，10：00，2:30。").single())
        assertEquals("提醒：十一点十五分，二十三点五十九分。", neuSegments("提醒：11:15，23时59分。").single())
        assertEquals("还剩两分钟，12分钟、1.2小时。", neuSegments("还剩2分钟，12分钟、1.2小时。").single())
        val unchanged = "15:45:30、127.0.0.1:80、24:10、12:65、1.5小时、85%、3点45分钟。"
        assertEquals(unchanged, neuSegments(unchanged).single())
    }

    @Test fun spokenAliasesRespectWordBoundaries() {
        assertEquals("贾维斯应用通过无线网络连接麦克迷你。", neuSegments("贾维斯App通过Wi-Fi网络连接Mac mini。").single())
        assertEquals("应用、应用、无线网络、无线网络。", neuSegments("APP、app、WiFi、Wi‑Fi。").single())
        val identifiers = "Apple、WhatsApp、my_app、WiFiManager、MacMini2、JarvisAPI。"
        assertEquals(identifiers, neuSegments(identifiers).single())
        val spoken = neuSegments("三点四十五分。".repeat(12))
        assertEquals(spoken, neuSegments("3:45。".repeat(12)))
    }

    @Test fun longChineseTextStaysInOrderAndSplitsAtNaturalBoundaries() {
        val sentence = "刚才你说到十三点半有一场会议，现在要帮你再读一遍吗？"
        val text = sentence.repeat(6)
        val segments = neuSegments(text)
        assertTrue(segments.size > 1)
        assertTrue(segments.all { it.length <= 64 && it.endsWith("？") })
        assertEquals(text, segments.joinToString(""))
        assertEquals(listOf("你好，贾维斯。"), neuSegments("你好，Jarvis。"))
        assertTrue(neuSegments("……！").isEmpty())
        val emoji = "字".repeat(63) + "🙂还有一句。"
        assertEquals(emoji, neuSegments(emoji).joinToString(""))
    }
}
