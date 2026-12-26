package com.parallelarc.jarvis.jarvis

import android.speech.tts.TextToSpeech
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XiaoAiTtsTest {
    @Test
    fun refusesAnyServiceChoiceThatCanSwitchEngines() {
        assertTrue(xiaoAiOnly(listOf("com.xiaomi.mibrain.speech")))
        assertFalse(xiaoAiOnly(emptyList()))
        assertFalse(xiaoAiOnly(listOf("other")))
        assertFalse(xiaoAiOnly(listOf(XIAOAI_PACKAGE, "other")))
    }

    @Test
    fun requiresInstalledChineseVoiceWithoutNetworkDependency() {
        assertTrue(isOfflineChinese(Locale.CHINA, false, emptySet()))
        assertFalse(isOfflineChinese(Locale.CHINA, true, emptySet()))
        assertFalse(isOfflineChinese(Locale.US, false, emptySet()))
        assertFalse(isOfflineChinese(Locale.CHINA, false, setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)))
    }

    @Test
    fun speaksConsecutiveCountsWithoutPausesAndLeavesOtherListsAlone() {
        assertEquals("一二三四五。现在是第二句，播报结束。", xiaoAiSpeechText("一、二、三、四、五。现在是第二句，播报结束。"))
        assertEquals("请数：三四五！", xiaoAiSpeechText("请数：三，四，五！"))
        for (text in listOf("一、二、四。", "一、二、三十。", "二、三、四元", "周一、二、三。", "一、二、三、十。")) {
            assertEquals(text, xiaoAiSpeechText(text))
        }
    }

    @Test
    fun preservesEverySampleIncludingLastWordAndQuietTail() {
        val pcm = ByteArray(24_000) { if (it in 21_000..23_100) 23 else 0 }
        val wave = encodePcm16LeToWavBytes(pcm)
        ByteBuffer.wrap(wave).order(ByteOrder.LITTLE_ENDIAN).putInt(24, 24_000).putInt(28, 48_000)
        assertArrayEquals(pcm, decodeWavTo24kMonoPcm(wave))
    }

    @Test
    fun refusesTruncatedOrInvalidAudioInsteadOfPlayingThePrefix() {
        val wav = encodePcm16LeToWavBytes(ByteArray(512))
        assertNull(decodeWavTo24kMonoPcm(wav.copyOf(wav.size - 2)))
        fun modified(offset: Int, value: Int) = wav.copyOf().also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value)
        }
        assertNull(decodeWavTo24kMonoPcm(modified(40, 514)))
        assertNull(decodeWavTo24kMonoPcm(modified(40, 511)))
        assertNull(decodeWavTo24kMonoPcm(modified(24, 0)))
        assertNull(decodeWavTo24kMonoPcm(modified(20, 0x10003)))
    }
}
