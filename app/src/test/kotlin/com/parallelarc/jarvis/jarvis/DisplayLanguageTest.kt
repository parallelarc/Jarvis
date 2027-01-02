package com.parallelarc.jarvis.jarvis

import com.parallelarc.jarvis.AppLanguage
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.appString
import com.parallelarc.jarvis.band.BandNotice
import com.parallelarc.jarvis.band.VirtualGesture
import com.parallelarc.jarvis.home.momentDay
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.RuntimeEnvironment

class DisplayLanguageTest : LocalizedTest() {
    private val application = RuntimeEnvironment.getApplication()

    @Test fun cachedHistoryRelabelsOnlyKnownVoiceAndMediaPlaceholders() {
        val raw = JarvisChatTurn(
            turnId = "existing",
            question = "语音指令 (1.5s)",
            answer = "正在执行命令",
            audioName = "utt_x.wav",
            videos = listOf(JarvisChatVideo(1_765_000_000_000, 1_500, false)),
            tools = listOf("glasses_get_photo"),
        )
        assertEquals("语音指令 (1.5s)", raw.displayQuestion)
        assertEquals(listOf(raw), filterHistory(listOf(raw), "读取眼镜照片 眼镜视频"))
        AppLanguage.select(application, AppLanguage.ENGLISH)
        assertEquals("Voice message (1.5 s)", raw.displayQuestion)
        assertEquals("Voice message", raw.copy(question = "语音指令").displayQuestion)
        assertEquals("语音指令 (1.5s)", raw.copy(audioName = "").displayQuestion)
        assertEquals("语音指令 (1.5s)", raw.question)
        assertEquals("语音指令是什么", raw.copy(question = "语音指令是什么").displayQuestion)
        assertEquals("正在执行命令", raw.answer)
        assertEquals("utt_x.wav", raw.audioName)
        assertEquals("glasses_get_photo", raw.tools.single())
        assertEquals(listOf(raw), filterHistory(listOf(raw), "glasses unavailable voice message"))
        assertTrue(raw.videoLabels.single().startsWith("Glasses video"))
        assertEquals("Read a photo from the glasses", humanizeToolName(raw.tools.single()))
        assertEquals("Running a command", appString(activityLabel(raw.answer)!!))
        assertNull(activityLabel("正在执行命令，稍等"))
        AppLanguage.select(application, AppLanguage.CHINESE)
        assertEquals("语音指令 (1.5s)", raw.displayQuestion)
        assertTrue(raw.videoLabels.single().startsWith("眼镜视频"))
    }

    @Test fun relabelsLocalFramesWithoutChangingThePaintedRevisionOrAnswer() {
        val upload = systemFrame("think", R.string.lens_uploading, "t").copy(revision = 24)
        val answer = LensFrame("read", "正在上传照片", turn = "t", revision = 25)
        val userChoice = LensQuestion("声纹不确定，是你刚才说的吗？", listOf("发送这句话（返回取消）")).frame("t")
        val prompt = userChoice.copy(localSelection = CompletableDeferred(), revision = 26)
        assertTrue(upload.hasLocalizedLabels)
        assertFalse(userChoice.hasLocalizedLabels)
        assertTrue(prompt.hasLocalizedLabels)
        assertFalse(answer.hasLocalizedLabels)
        assertEquals("正在上传照片", upload.displayText)
        assertEquals("声纹不确定，是你刚才说的吗？", prompt.displayText)
        AppLanguage.select(application, AppLanguage.ENGLISH)
        assertEquals("Uploading photo", upload.displayText)
        assertEquals("正在上传照片", answer.displayText)
        assertEquals("Was that you?", prompt.displayText)
        assertEquals("Send message (Back to cancel)", prompt.displayOptions.single())
        assertEquals(userChoice.options, userChoice.displayOptions)
        assertEquals(userChoice.text, userChoice.displayText)
        assertEquals(26L, prompt.revision)
        assertFalse(prompt.localSelection!!.isCompleted)
        prompt.localSelection.cancel()
    }

    @Test fun ongoingNoticesAndDatesFollowTheNewLanguage() {
        val hint = ConnectionHint(R.string.link_waiting, directFailed = true)
        val gesture = BandNotice(R.string.band_sent, VirtualGesture.BACK, times = 2)
        val zone = ZoneId.systemDefault()
        val day = LocalDate.of(2026, 1, 1)
        val today = day.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val yesterday = day.minusDays(1).atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        assertTrue(gesture.text().contains("返回"))
        assertTrue(momentDay(application, yesterday, today).startsWith("昨天"))
        assertTrue(appString(R.string.voice_thinking).contains("正在"))
        AppLanguage.select(application, AppLanguage.ENGLISH)
        assertEquals("IPv6 failed. Waiting for device addresses from Tailscale", hint.text())
        assertEquals("Sent Back ×2", gesture.text())
        assertEquals("Jarvis · Thinking", appString(R.string.voice_thinking))
        assertTrue(momentDay(application, yesterday, today).startsWith("Yesterday"))
        assertEquals("Yesterday 10:00", historyTime(yesterday, day, zone))
    }
}
