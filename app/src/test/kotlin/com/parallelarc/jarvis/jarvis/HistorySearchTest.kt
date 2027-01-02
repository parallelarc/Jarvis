package com.parallelarc.jarvis.jarvis

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HistorySearchTest : LocalizedTest() {
    private val voice = JarvisChatTurn("q", "那张画的画名", "还需确认作者", audioName = "utt_q.wav",
        tools = listOf("glasses_get_photo"))
    private val photo = JarvisChatTurn("p", "这张画的作者", "已找到画名", images = listOf(JarvisChatImage("p.jpg")))
    private val video = JarvisChatTurn("v", "看一下", "", videos = listOf(JarvisChatVideo(0, 1000, true)))
    private val turns = listOf(voice, photo, video)

    @Test fun multiTermSearchKeepsEachQuestionPairedWithItsAnswer() {
        assertEquals(listOf(voice, photo), filterHistory(turns, " 画名   作者 "))
        assertEquals(listOf(voice), filterHistory(turns, "画名 读取眼镜照片"))
        assertEquals(listOf(video), filterHistory(turns, "眼镜视频"))
        assertTrue(filterHistory(turns, "作者 眼镜视频").isEmpty())
        assertEquals(listOf("Mac"), historyTerms("Mac  MAC mac"))
    }

    @Test fun filtersRequireMediaEvidenceAndCombineWithKeywords() {
        assertEquals(listOf(voice), filterHistory(turns, "作者", HistoryKind.VOICE))
        assertEquals(listOf(photo), filterHistory(turns, "画名", HistoryKind.IMAGE))
        assertEquals(listOf(video), filterHistory(turns, "", HistoryKind.VIDEO))
        assertEquals(listOf(voice), filterHistory(turns, "", HistoryKind.ACTION))
        assertTrue(filterHistory(turns, "读取眼镜照片", HistoryKind.IMAGE).isEmpty())
    }

    @Test fun longAnswerShowsTheMatchAndMarksAllOccurrencesWithoutChangingMarkdown() {
        val excerpt = historyExcerpt("很长的回答".repeat(500) + "Mac 连接", listOf("mac"))
        assertTrue(excerpt.startsWith("…"))
        assertTrue(excerpt.contains("Mac"))
        assertEquals("123…", historyExcerpt("123🎧ab", emptyList(), 4))
        val original = AnnotatedString("Mac MAC", SpanStyle(color = Color.White))
        val marked = original.markTerms(listOf("mac"), Color.Cyan)
        assertEquals(original.text, marked.text)
        assertEquals(3, marked.spanStyles.size)
        assertEquals(listOf(0, 4), marked.spanStyles.drop(1).map { it.start })
    }

    @Test fun datesUseLocalCalendarAndMissingTimesStayEmpty() {
        val today = LocalDate.of(2026, 1, 1)
        val zone = ZoneId.of("Asia/Shanghai")
        val now = today.atTime(0, 5).atZone(zone).toInstant().toEpochMilli()
        assertEquals("00:05", historyTime(now, today, zone))
        assertEquals("昨天 23:55", historyTime(now - 600000, today, zone))
        assertEquals("2025年12月30日 00:05", historyTime(now - 172800000, today, zone))
        assertEquals("", historyTime(null, today, zone))
    }

    @Test fun playbackProgressDoesNotSpillIntoAnotherRecordingOrPastTheEnd() {
        val resume = ReplayPosition()
        resume.save("first", 8320)
        assertEquals(8320, resume.start("first", 10000))
        assertEquals(0, resume.start("second", 10000))
        assertEquals(0, resume.start("first", 8000))
        resume.save("first", 0)
        assertEquals(0, resume.start("first", 10000))
        assertEquals("1:03", audioTime(63550))
    }
}
