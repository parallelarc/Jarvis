@file:OptIn(KitInternal::class)

package com.macedonga.visor.display

import com.macedonga.visor.R
import com.macedonga.visor.dat.DatLayout
import com.macedonga.visor.kit.KitException
import com.macedonga.visor.kit.protocol.ErrorCode
import com.macedonga.visor.kit.protocol.KitInternal
import java.util.zip.GZIPInputStream
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class DisplayPatternsTest {
    private fun payload(frame: DisplayFrame): String =
        GZIPInputStream(DatLayout.payload(frame.layout).inputStream()).bufferedReader().use { it.readText() }

    @Test fun readbackChangesEvenOnRandomCollision() {
        val first = nextDigits("", Random(100))
        assertNotEquals(first, nextDigits(first, Random(100)))
        var code = ""
        val random = Random(1)
        repeat(500) {
            val next = nextDigits(code, random)
            assertTrue(next.matches(Regex("[0-9]{4}")))
            assertNotEquals(next, code)
            code = next
        }
    }

    @Test fun firstPayloadContainsOnlyLocalReadback() {
        val text = payload(testFrame(Pattern.READ, "0023", SampleList()))
        assertTrue(text.contains("贾维斯"))
        assertTrue(text.contains("0023"))
        assertFalse(text.contains("http"))
        assertFalse(text.contains("语音测试"))
    }

    @Test fun nativeCardExercisesAllDatSizes() {
        val tree = payload(testFrame(Pattern.NATIVE, "4720", SampleList()))
        for (item in listOf("40sp", "28sp", "24sp", "22sp", "日目", "晴睛", "1l", "0O", "4720")) {
            assertTrue(item, tree.contains(item))
        }
    }

    @Test fun focusDoesNotSelectOrLeakLastPage() {
        val first = SampleList().move(1)
        assertEquals(0, first.selected)
        assertTrue(first.page.titleAt(1).startsWith("> "))
        assertTrue(first.page.titleAt(0).contains("✓"))
        val next = first.flip()
        val body = payload(listFrame(next.page, false))
        assertTrue(body.contains("Watch"))
        assertFalse(body.contains("阅读计划"))
        assertFalse(body.contains("✓"))
        assertEquals(1, next.page.focus)
        assertEquals(3, next.page.lines.size)
        assertEquals(first, next.flip())
        assertEquals(0, next.move(-10).focus)
        assertEquals(5, next.move(10).focus)
        val picked = next.copy(selected = next.focus)
        assertTrue(picked.page.titleAt(1).startsWith("> ✓"))
        assertFalse(picked.flip().page.lines.any { it.selected })
    }

    @Test fun nativeTextDoesNotNeedALayoutAndShowsTheRightPage() {
        val first = SampleList()
        assertEquals("贾维斯  0974", displayScript(Pattern.READ, "0974", first.page))
        val script = displayScript(Pattern.LIST, "", first.flip().page)
        assertTrue(script.contains("Watch"))
        assertTrue(script.contains("2 / 2"))
        assertFalse(script.contains("阅读计划"))
        assertTrue(displayScript(Pattern.LIST, "", first.page).contains("…"))
        assertThrows(IllegalStateException::class.java) { displayScript(Pattern.PNG, "", first.page) }
    }

    @Test fun readingTheFullTitlePreservesFocusAndSelection() {
        val list = SampleList().move(2)
        val detail = list.copy(titlePage = 0)
        assertEquals("修复 Android 构建与中文布局超长标题", detail.script().replace("\n", ""))
        assertEquals(list, detail.copy(titlePage = null))
        assertEquals(list.flip(), detail.flip())
        assertEquals(list.move(-1), detail.move(-1))
        val long = ("读音e\u0301🔬自动化测试" + "a".repeat(14)).repeat(4)
        val pages = titlePages(long)
        assertTrue(pages.size > 1)
        assertTrue(pages.all { it.lines().size <= 3 })
        assertTrue(pages.flatMap { it.lines() }.none { it.startsWith("\u0301") || it.last().isHighSurrogate() })
        assertEquals(long, pages.joinToString("").replace("\n", ""))
        assertEquals(listOf("同 名 行"), titlePages("同\n名\u2028行"))
    }

    @Test fun failuresHaveDifferentRecoveryPaths() {
        assertEquals(R.string.hd_config, displayProblem(KitException(ErrorCode.FAILED, "", reason = "meta_config")))
        assertEquals(R.string.hd_login, displayProblem(KitException(ErrorCode.FAILED, "", reason = "meta_login")))
        assertEquals(R.string.hd_setup, displayProblem(KitException(ErrorCode.REFUSED, "", reason = "setup_declined")))
        assertEquals(R.string.hd_unavailable, displayProblem(KitException(ErrorCode.UNSUPPORTED, "", reason = "no_toolkit_app")))
        assertEquals(R.string.hd_timeout, displayProblem(KitException(ErrorCode.TIMEOUT, "")))
        assertEquals(R.string.hd_offline, displayProblem(KitException(ErrorCode.NOT_CONNECTED, "")))
    }
}
