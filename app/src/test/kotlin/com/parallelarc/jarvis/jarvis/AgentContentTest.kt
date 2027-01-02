package com.parallelarc.jarvis.jarvis

import androidx.compose.ui.graphics.Color
import com.parallelarc.jarvis.connection.json
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentContentTest : LocalizedTest() {
    private val ref = "图1234567890af"
    private val jpg = JarvisChatImage("sample.jpg", ref = ref)
    private val markdown = """
        ## 出行建议
        - 注意**温差**与风向

        ### 天气 · 杭州
        - 现在：21°C
        - 降水概率：20%

        ![沿湖步道]($ref)

        ### 趋势 · 气温
        - 08:00：16°C
        - 12:00：21°C
        - 18:00：17°C

        **傍晚**加件外套。
    """.trimIndent()

    @Test fun sameDocumentKeepsTextStylesTimeOffsetsAndAttachmentIdentity() {
        val blocks = agentContent(markdown)
        assertEquals(5, blocks.size)
        val panel = blocks[1] as AgentBlock.Panel
        assertEquals("天气", panel.kind)
        assertEquals("20%", panel.rows.last().value)
        val fig = blocks[2] as AgentBlock.Figure
        assertEquals(jpg, fig.attachment(listOf(jpg)))
        assertNull(fig.attachment(listOf(jpg.copy(ref = ""))))
        assertNull(fig.attachment(listOf(jpg, jpg.copy(filename = "other.jpg"))))
        val deck = paginateLocalHudWithOffsets(markdown, images = listOf(jpg))
        assertEquals(5, deck.pages.size)
        assertEquals("出行建议\n- 注意温差与风向", deck.pages.first())
        assertEquals(listOf("heading", "marker", "strong"), deck.visuals.first()!!.spans.map { it.style })
        assertEquals(listOf("text", "card", "figure", "line", "text"), deck.visuals.map { it!!.json().getString("type") })
        assertEquals(jpg, deck.visuals[2]!!.image)
        assertTrue(deck.offsets.zipWithNext().all { it.first < it.second })
        assertEquals(2, hudPageIndexForCharPos(deck.offsets, markdown.indexOf("沿湖")))
        assertEquals(3, hudPageIndexForCharPos(deck.offsets, markdown.indexOf("12:00")))
        assertEquals("08:00", deck.visuals[3]!!.panel!!.rows.first().label)
        val msg = LensFrame("read", deck.pages[2], turn = "secret", visual = deck.visuals[2]).json("demo")
        assertEquals("demo", JSONObject(msg).getJSONObject("visual").getString("src"))
        assertFalse(msg.contains(ref) || msg.contains("sample.jpg") || msg.contains("secret"))
        assertFalse(cleanTextForPhoneTts(markdown).contains(ref))
        assertFalse(readableAnswer(markdown).contains(ref))
        assertTrue(readableAnswer(markdown).contains("附图 · 沿湖步道"))
    }

    @Test fun partialFieldsDoNotFlashInvalidPointsOrExposeUnfinishedKeys() {
        val series = "### 趋势 · 气温\n- 早：16°C\n- 午：23°C\n- 晚：1"
        val chart = agentContent(series, streaming = true).single() as AgentBlock.Panel
        assertEquals(listOf(16.0, 23.0), chart.series!!.values)
        assertTrue(agentContent(series).single() is AgentBlock.Prose)
        assertEquals(3, (agentContent(series + "7°C").single() as AgentBlock.Panel).rows.size)
        val deck = paginateLocalHudWithOffsets("![晚霞](图1234", streaming = true)
        assertEquals("晚霞", deck.pages.single())
        assertNull(deck.visuals.single())
    }

    @Test fun invalidDataIsReadableAndNeverStartsIO() {
        val fence = "\u0060".repeat(3)
        for (source in listOf(
            "### 趋势 · 天气\n- 上午：5°C\n- 下午：5%",
            "### 对比 · 流量\n- 一：32\n- 二：NaN",
            "### 趋势 · 数值\n- 一：25\n- 二：26\n- 三：",
            "### 其他 · 指标\n- 一：45%",
            "![图](https://example.org/a.jpg)", "![图](file:///private/x.png)",
            "$fence\n$markdown\n$fence", "~~~md\n$markdown\n~~~",
        )) {
            assertEquals(listOf(AgentBlock.Prose(0, source)), agentContent(source))
            assertTrue(paginateLocalHudWithOffsets(source).visuals.none { it?.image != null || it?.panel != null })
        }
        assertFalse(PHOTO_NAME.matches("../image.jpg"))
        assertFalse(PHOTO_NAME.matches("private.gif"))
        assertNull(paginateLocalHudWithOffsets(markdown).visuals[2]!!.image)
        assertTrue(paginateLocalHudWithOffsets(markdown).pages[2].contains("暂不可用"))
    }

    @Test fun barsKeepOneScaleAcrossPagesAndConstantSeriesNeverDivideByZero() {
        val deck = paginateLocalHudWithOffsets("### 对比 · 收支\n- 甲：-5元\n- 乙：0元\n- 丙：5元\n- 丁：10元")
        val first = deck.visuals[0]!!.json()
        val last = deck.visuals[1]!!.json()
        assertEquals(1.0 / 3, first.getDouble("zero"), .0001)
        assertEquals(first.getDouble("zero"), last.getDouble("zero"), .0001)
        assertEquals(0.0, first.getJSONArray("rows").getJSONObject(0).getDouble("fraction"), .0)
        assertEquals(1.0, last.getJSONArray("rows").getJSONObject(0).getDouble("fraction"), .0)
        assertEquals(.5f, Series(listOf(6.0, 6.0), false).fraction(6.0))
        assertEquals(0f, Series(listOf(0.0, 0.0), true).fraction(0.0))
        assertEquals(1, chartSelection(51f, 100f, 3, false))
        assertEquals(0, chartSelection(-1f, 100f, 3, true))
        assertEquals(2, chartSelection(101f, 100f, 3, true))
    }

    @Test fun longSchedulesWrapWithoutDroppingFieldsOrLeakingMarkdown() {
        val data = (1..10).joinToString("\n") { "- 第${it}场：会议$it 号" }
        val deck = paginateLocalHudWithOffsets("### 日程 · 周三\n$data")
        assertEquals(4, deck.pages.size)
        assertEquals(10, deck.visuals.sumOf { it!!.panel!!.rows.size })
        assertTrue(deck.pages.all { it.lines().size <= 6 })
        val longTitle = "会".repeat(150)
        val source = "### 日程 · 周三\n- 上午：$longTitle\n- 下午：结束"
        val long = paginateLocalHudWithOffsets(source)
        long.offsets.forEachIndexed { i, start ->
            assertTrue(source.substring(start).startsWith(long.pages[i].substringBefore('\n')))
        }
        assertTrue(long.pages.joinToString("").replace("\n","").contains(longTitle))
        assertTrue(long.pages.last().endsWith("结束"))
        assertEquals("价格", (agentContent("### 价格 · 票价\n- 成人：128元").single() as AgentBlock.Panel).kind)
        assertEquals("指标", (agentContent("### 指标 · 性能\n- 延时：2ms").single() as AgentBlock.Panel).kind)
    }

    @Test fun emphasisAndIdentifiersSurviveBothRenderers() {
        val s = "__目标__ **重点** _说明_ ~~旧值~~ x_y_z"
        val phone = buildInlineMarkdown(s, Color.Black, Color.White, Color.Cyan)
        assertEquals("目标 重点 说明 旧值 x_y_z", phone.text)
        assertEquals(phone.text, paginateLocalHudWithOffsets(s).pages.single())
        assertEquals(6, (parseMarkdownBlocks("###### 小标题").single() as MarkdownBlock.Heading).level)
    }
}
