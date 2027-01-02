package com.parallelarc.jarvis.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JarvisMarkdownTest : LocalizedTest() {

    @Test
    fun parsesHeadingsListsQuotesTablesAndStreamingCodeBlocks() {
        val sample = """
            ## 核心诊断结论

            > 链路延迟正常，无需重启服务。

            - **眼镜电量**：84%
            - `jarvisd` 状态：在线
              - 子项缩进正常

            1. 第一步检查
            2. 第二步验证

            | 模块 | 状态 |
            | --- | --- |
            | 蓝牙 | 就绪 |

            ```kotlin
            val ok = true
        """.trimIndent()

        val blocks = parseMarkdownBlocks(sample)
        assertEquals(6, blocks.size)

        val h = blocks[0] as MarkdownBlock.Heading
        assertEquals(2, h.level)
        assertEquals("核心诊断结论", h.text)

        val q = blocks[1] as MarkdownBlock.Quote
        assertEquals("链路延迟正常，无需重启服务。", q.text)

        val ul = blocks[2] as MarkdownBlock.ListGroup
        assertEquals(3, ul.items.size)
        assertFalse(ul.items[0].ordered)
        assertEquals(1, ul.items[2].indent)

        val ol = blocks[3] as MarkdownBlock.ListGroup
        assertEquals(2, ol.items.size)
        assertTrue(ol.items[0].ordered)
        assertEquals("1.", ol.items[0].marker)

        val table = blocks[4] as MarkdownBlock.Table
        assertEquals(listOf("模块", "状态"), table.headers)
        assertEquals(listOf(listOf("蓝牙", "就绪")), table.rows)

        val code = blocks[5] as MarkdownBlock.CodeBlock
        assertEquals("kotlin", code.language)
        assertEquals("val ok = true", code.code)
        assertFalse(code.closed)
    }

    @Test
    fun eachGlassesActionHasADistinctChineseHistoryLabel() {
        val labels = listOf(
            "status", "listen_again", "ask", "end_conversation", "hud_show", "hud_page",
            "show_image", "take_photo", "get_photo", "list_captures", "record_video", "get_video",
        ).map { humanizeToolName("glasses_$it") }
        assertEquals(12, labels.distinct().size)
        assertTrue(labels.all { label -> label.any { it in '一'..'鿿' } })
        assertEquals("录制短视频关键帧", humanizeToolName("glasses_capture_video_clip"))
    }

    @Test
    fun humanizesMcpToolIdentifiersCleanly() {
        assertEquals("拍摄第一视角照片", humanizeToolName("glasses_take_photo"))
        assertEquals("查看电脑上的 Jarvis 会话", humanizeToolName("codex_list_sessions"))
        assertEquals("拍摄第一视角照片", summarizeToolsLabel(listOf("glasses_take_photo")))
        assertEquals(
            "拍摄第一视角照片  +1",
            summarizeToolsLabel(listOf("glasses_take_photo", "glasses_hud_show")),
        )
    }
}
