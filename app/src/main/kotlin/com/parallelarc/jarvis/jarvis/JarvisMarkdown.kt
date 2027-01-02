package com.parallelarc.jarvis.jarvis

import androidx.compose.ui.res.stringResource
import com.parallelarc.jarvis.appString
import com.parallelarc.jarvis.R
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.ui.JarvisIcons
import com.parallelarc.jarvis.ui.copy
import com.parallelarc.jarvis.ui.rememberHaptics
import kotlinx.coroutines.delay

internal sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data class CodeBlock(val language: String, val code: String, val closed: Boolean) : MarkdownBlock
    data class Quote(val text: String) : MarkdownBlock
    data class ListGroup(val items: List<ListItem>) : MarkdownBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock
    data object Divider : MarkdownBlock

    data class ListItem(
        val ordered: Boolean,
        val marker: String,
        val indent: Int,
        val text: String,
    )
}

private val HEADING_RE = Regex("""^\s{0,3}(#{1,6})\s+(.+?)\s*#*\s*$""")
private val FENCE_RE = Regex("""^\s{0,3}(`{3,}|~{3,})\s*([A-Za-z0-9_+.-]*)\s*$""")
private val DIVIDER_RE = Regex("""^\s{0,3}(?:-\s*-\s*-[-\s]*|\*\s*\*\s*\*[\*\s]*|_\s*_\s*_[_\s]*)$""")
private val UL_RE = Regex("""^(\s*)[-*•+]\s+(.+)$""")
private val OL_RE = Regex("""^(\s*)(\d{1,3}[.)])\s+(.+)$""")
private val TABLE_SEP_RE = Regex("""^\s*\|?(?:\s*:?-{2,}:?\s*\|)+\s*(?::?-{2,}:?\s*\|?)?\s*$""")

/**
 * Parses streaming or finalized Markdown prose into structured UI blocks without external heavy dependencies.
 * Unclosed fenced code blocks during live token streaming render cleanly as live code cards.
 */
internal fun parseMarkdownBlocks(raw: String): List<MarkdownBlock> {
    if (raw.isBlank()) return emptyList()
    val lines = raw.replace("\r\n", "\n").split('\n')
    val blocks = ArrayList<MarkdownBlock>()
    var i = 0

    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()

        if (trimmed.isEmpty()) {
            i++
            continue
        }

        // 1. Fenced code block (supports unclosed streaming fences)
        val fenceMatch = FENCE_RE.matchEntire(line)
        if (fenceMatch != null) {
            val fenceToken = fenceMatch.groupValues[1]
            val fenceChar = fenceToken[0]
            val lang = fenceMatch.groupValues[2].trim()
            val codeLines = ArrayList<String>()
            i++
            var closed = false
            while (i < lines.size) {
                val candidate = lines[i]
                val closeTrim = candidate.trim()
                if (closeTrim.length >= fenceToken.length && closeTrim.all { it == fenceChar }) {
                    closed = true
                    i++
                    break
                }
                codeLines.add(candidate)
                i++
            }
            blocks.add(MarkdownBlock.CodeBlock(lang, codeLines.joinToString("\n"), closed))
            continue
        }

        // 2. Horizontal divider
        if (DIVIDER_RE.matches(line)) {
            blocks.add(MarkdownBlock.Divider)
            i++
            continue
        }

        // 3. Heading (# .. ######)
        val headingMatch = HEADING_RE.matchEntire(line)
        if (headingMatch != null) {
            val lvl = headingMatch.groupValues[1].length.coerceIn(1, 6)
            blocks.add(MarkdownBlock.Heading(lvl, headingMatch.groupValues[2]))
            i++
            continue
        }

        // 4. Pipe table
        if ('|' in line && i + 1 < lines.size && TABLE_SEP_RE.matches(lines[i + 1])) {
            val headers = splitTableCells(line)
            if (headers.isNotEmpty()) {
                i += 2
                val rows = ArrayList<List<String>>()
                while (i < lines.size && '|' in lines[i] && lines[i].trim().isNotEmpty()) {
                    val cells = splitTableCells(lines[i])
                    if (cells.isNotEmpty()) rows.add(cells)
                    i++
                }
                blocks.add(MarkdownBlock.Table(headers, rows))
                continue
            }
        }

        // 5. Blockquote
        if (trimmed.startsWith(">")) {
            val quoteLines = ArrayList<String>()
            while (i < lines.size) {
                val ql = lines[i].trim()
                if (!ql.startsWith(">")) break
                quoteLines.add(ql.removePrefix(">").trimStart())
                i++
            }
            blocks.add(MarkdownBlock.Quote(quoteLines.joinToString("\n").trim()))
            continue
        }

        // 6. Ordered / Unordered list group
        val ul = UL_RE.matchEntire(line)
        val ol = if (ul == null) OL_RE.matchEntire(line) else null
        if (ul != null || ol != null) {
            val items = ArrayList<MarkdownBlock.ListItem>()
            while (i < lines.size) {
                val cur = lines[i]
                if (cur.trim().isEmpty()) {
                    // Single blank line between items of the SAME list kind stays in the same list.
                    val nextNonEmpty = lines.getOrNull(i + 1)
                    val lastOrdered = items.lastOrNull()?.ordered
                    val sameListContinues = nextNonEmpty != null && when (lastOrdered) {
                        true -> OL_RE.matches(nextNonEmpty)
                        false -> UL_RE.matches(nextNonEmpty)
                        null -> false
                    }
                    if (sameListContinues) {
                        i++
                        continue
                    }
                    break
                }
                val mUl = UL_RE.matchEntire(cur)
                val mOl = if (mUl == null) OL_RE.matchEntire(cur) else null
                if (mUl != null) {
                    val indent = (mUl.groupValues[1].length / 2).coerceIn(0, 3)
                    items.add(MarkdownBlock.ListItem(ordered = false, marker = "•", indent = indent, text = mUl.groupValues[2].trim()))
                    i++
                } else if (mOl != null) {
                    val indent = (mOl.groupValues[1].length / 2).coerceIn(0, 3)
                    items.add(MarkdownBlock.ListItem(ordered = true, marker = mOl.groupValues[2], indent = indent, text = mOl.groupValues[3].trim()))
                    i++
                } else if (items.isNotEmpty() && (cur.startsWith("  ") || cur.startsWith("\t"))) {
                    val last = items.removeAt(items.lastIndex)
                    items.add(last.copy(text = "${last.text}\n${cur.trim()}"))
                    i++
                } else {
                    break
                }
            }
            blocks.add(MarkdownBlock.ListGroup(items))
            continue
        }

        // 7. Standard prose paragraph (merge consecutive soft-wrapped lines)
        val paraLines = ArrayList<String>()
        while (i < lines.size) {
            val cur = lines[i]
            val curTrim = cur.trim()
            if (curTrim.isEmpty() ||
                FENCE_RE.matches(cur) ||
                HEADING_RE.matches(cur) ||
                DIVIDER_RE.matches(cur) ||
                curTrim.startsWith(">") ||
                UL_RE.matches(cur) ||
                OL_RE.matches(cur) ||
                ('|' in cur && i + 1 < lines.size && TABLE_SEP_RE.matches(lines[i + 1]))
            ) {
                break
            }
            paraLines.add(curTrim)
            i++
        }
        if (paraLines.isNotEmpty()) {
            blocks.add(MarkdownBlock.Paragraph(paraLines.joinToString("\n")))
        } else {
            i++
        }
    }

    return blocks
}

private fun splitTableCells(line: String): List<String> {
    val stripped = line.trim().removePrefix("|").removeSuffix("|")
    return stripped.split('|').map { it.trim() }
}

/** Localize known MCP actions at display time. Unknown identifiers keep their original wording. */
internal fun humanizeToolName(raw: String): String {
    val key = raw.trim()
    return when (key) {
        "glasses_status" -> appString(R.string.tool_glasses_status)
        "glasses_listen_again" -> appString(R.string.tool_glasses_listen)
        "glasses_ask" -> appString(R.string.tool_glasses_ask)
        "glasses_end_conversation" -> appString(R.string.tool_glasses_end)
        "glasses_hud_show" -> appString(R.string.tool_glasses_show)
        "glasses_hud_page" -> appString(R.string.tool_glasses_page)
        "glasses_show_image" -> appString(R.string.tool_glasses_image)
        "glasses_take_photo" -> appString(R.string.tool_glasses_shoot)
        "glasses_get_photo" -> appString(R.string.tool_glasses_photo)
        "phone_list_files" -> appString(R.string.tool_phone_files)
        "phone_read_file" -> appString(R.string.tool_phone_file)
        "phone_list_photos" -> appString(R.string.tool_phone_photos)
        "phone_get_photo" -> appString(R.string.tool_phone_photo)
        "glasses_list_captures" -> appString(R.string.tool_glasses_album)
        "glasses_record_video" -> appString(R.string.tool_glasses_record)
        "glasses_get_video" -> appString(R.string.tool_glasses_video)
        // Older history keeps its original tool names even after the service is retired.
        "glasses_capture_video_clip" -> appString(R.string.tool_glasses_clip)
        "glasses_get_latest_photo" -> appString(R.string.tool_glasses_latest)
        "glasses_get_hd_photo" -> appString(R.string.tool_glasses_hd)
        "glasses_start_video" -> appString(R.string.tool_glasses_start)
        "glasses_stop_video" -> appString(R.string.tool_glasses_stop)
        "glasses_hud_close" -> appString(R.string.tool_glasses_close)
        "glasses_speak" -> appString(R.string.tool_glasses_speak)
        "glasses_get_volume", "glasses_set_volume" -> appString(R.string.tool_glasses_volume)
        "glasses_get_brightness", "glasses_set_brightness" -> appString(R.string.tool_glasses_brightness)
        "glasses_set_dnd" -> appString(R.string.tool_glasses_dnd)
        "glasses_timer_list", "glasses_timer_set", "glasses_timer_cancel" -> appString(R.string.tool_glasses_timer)
        "glasses_captions_start", "glasses_captions_stop", "glasses_captions_read" -> appString(R.string.tool_glasses_captions)
        "glasses_navigate", "glasses_stop_navigation" -> appString(R.string.tool_glasses_navigation)
        "glasses_open_url" -> appString(R.string.tool_glasses_url)
        "glasses_band_status", "glasses_band_gesture", "glasses_band_open_camera", "glasses_band_take_photo" -> appString(R.string.tool_glasses_band)
        "phone_status" -> appString(R.string.tool_phone_status)
        "phone_location" -> appString(R.string.tool_phone_location)
        "phone_weather" -> appString(R.string.tool_phone_weather)
        "phone_calendar" -> appString(R.string.tool_phone_calendar)
        "phone_now_playing", "phone_media_control", "phone_media_play" -> appString(R.string.tool_phone_media)
        "phone_notifications_list" -> appString(R.string.tool_phone_notifications)
        "phone_notification_reply" -> appString(R.string.tool_phone_reply)
        "phone_recent_calls", "phone_place_call" -> appString(R.string.tool_phone_call)
        "phone_send_sms" -> appString(R.string.tool_phone_text)
        "phone_directions" -> appString(R.string.tool_phone_directions)
        "phone_find_ring" -> appString(R.string.tool_phone_find)
        "codex_list_sessions" -> appString(R.string.tool_codex_list)
        "codex_inspect_session" -> appString(R.string.tool_codex_inspect)
        "codex_send_to_session" -> appString(R.string.tool_codex_send)
        "codex_create_session" -> appString(R.string.tool_codex_create)
        "codex_interrupt_session" -> appString(R.string.tool_codex_interrupt)
        "网页检索" -> appString(R.string.chat_tool_web)
        "终端命令" -> appString(R.string.tool_terminal)
        "文件修改" -> appString(R.string.tool_edit)
        else -> key
            .removePrefix("glasses_")
            .removePrefix("phone_")
            .removePrefix("codex_")
            .replace('_', ' ')
            .trim()
            .ifEmpty { appString(R.string.tool_other) }
    }
}

internal fun summarizeToolsLabel(tools: List<String>): String {
    val mapped = tools.map(::humanizeToolName).distinct()
    return when {
        mapped.isEmpty() -> ""
        mapped.size == 1 -> mapped[0]
        else -> "${mapped[0]}  +${mapped.lastIndex}"
    }
}

@Composable
fun JarvisMarkdownText(
    markdown: String,
    streaming: Boolean,
    modifier: Modifier = Modifier,
    highlights: List<String> = emptyList(),
) {
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }
    val colors = Jarvis.colors
    val proseStyle = Jarvis.type.body.copy(
        fontSize = 16.sp,
        lineHeight = 25.sp,
        letterSpacing = (-0.004).em,
        color = colors.textPrimary,
    )

    SelectionContainer(modifier = modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
            blocks.forEachIndexed { idx, block ->
                val isLast = idx == blocks.lastIndex
                when (block) {
                    is MarkdownBlock.Heading -> {
                        val hStyle = when (block.level) {
                            1 -> Jarvis.type.heading.copy(fontSize = 20.sp, lineHeight = 27.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                            2 -> Jarvis.type.heading.copy(fontSize = 18.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                            else -> proseStyle.copy(fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                        }
                        Text(
                            text = buildInlineMarkdown(
                                text = block.text,
                                codeBg = colors.raised,
                                codeColor = colors.accent,
                                accentColor = colors.accent,
                                appendCursor = streaming && isLast,
                            ).markTerms(highlights, colors.accent),
                            style = hStyle,
                            modifier = Modifier.padding(top = if (idx > 0) 4.dp else 0.dp),
                        )
                    }

                    is MarkdownBlock.Paragraph -> {
                        Text(
                            text = buildInlineMarkdown(
                                text = block.text,
                                codeBg = colors.raised,
                                codeColor = Color(0xFF9EE8FF),
                                accentColor = colors.accent,
                                appendCursor = streaming && isLast,
                            ).markTerms(highlights, colors.accent),
                            style = proseStyle,
                        )
                    }

                    is MarkdownBlock.Quote -> {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(IntrinsicSize.Min)
                                .clip(RoundedCornerShape(topEnd = 10.dp, bottomEnd = 10.dp))
                                .background(colors.surface.copy(alpha = 0.6f)),
                        ) {
                            Box(
                                Modifier
                                    .width(3.dp)
                                    .fillMaxHeight()
                                    .background(colors.accent.copy(alpha = 0.7f)),
                            )
                            Text(
                                text = buildInlineMarkdown(
                                    text = block.text,
                                    codeBg = colors.raised,
                                    codeColor = Color(0xFF9EE8FF),
                                    accentColor = colors.accent,
                                    appendCursor = streaming && isLast,
                                ).markTerms(highlights, colors.accent),
                                style = proseStyle.copy(color = colors.textSecondary),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                        }
                    }

                    is MarkdownBlock.ListGroup -> {
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            block.items.forEachIndexed { itemIdx, item ->
                                val showCursor = streaming && isLast && itemIdx == block.items.lastIndex
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(start = (item.indent * 16).dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Text(
                                        text = item.marker,
                                        style = proseStyle.copy(
                                            color = if (item.ordered) colors.textSecondary else colors.accent,
                                            fontWeight = if (item.ordered) FontWeight.Medium else FontWeight.SemiBold,
                                        ),
                                        modifier = Modifier
                                            .widthIn(min = if (item.ordered) 22.dp else 16.dp)
                                            .padding(end = 6.dp),
                                    )
                                    Text(
                                        text = buildInlineMarkdown(
                                            text = item.text,
                                            codeBg = colors.raised,
                                            codeColor = Color(0xFF9EE8FF),
                                            accentColor = colors.accent,
                                            appendCursor = showCursor,
                                        ).markTerms(highlights, colors.accent),
                                        style = proseStyle,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }

                    is MarkdownBlock.CodeBlock -> {
                        MarkdownCodeCard(
                            language = block.language,
                            highlights = highlights,
                            code = block.code,
                            streamingCursor = streaming && isLast && !block.closed,
                        )
                    }

                    is MarkdownBlock.Table -> {
                        MarkdownTableCard(block, highlights)
                    }

                    MarkdownBlock.Divider -> {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .height(0.5.dp)
                                .background(colors.hairline),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MarkdownCodeCard(
    language: String,
    highlights: List<String>,
    code: String,
    streamingCursor: Boolean,
) {
    val colors = Jarvis.colors
    val context = LocalContext.current
    val haptics = rememberHaptics()
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_600)
            copied = false
        }
    }

    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, shape),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(colors.raised.copy(alpha = 0.72f))
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = language.ifBlank { "code" }.lowercase(),
                style = Jarvis.type.label.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                color = colors.textSecondary,
                modifier = Modifier.weight(1f),
            )
            Row(
                Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button) {
                        haptics.tick(0.45f, touch = true)
                        copy(context, code, "Code")
                        copied = true
                    }
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = if (copied) JarvisIcons.Check else JarvisIcons.Copy,
                    contentDescription = stringResource(R.string.chat_code_copy),
                    modifier = Modifier.size(13.dp),
                    tint = if (copied) colors.accent else colors.textSecondary,
                )
                Text(
                    text = if (copied) stringResource(R.string.mcp_copied) else stringResource(R.string.meta_ai_copy),
                    style = Jarvis.type.label.copy(fontSize = 12.sp),
                    color = if (copied) colors.accent else colors.textSecondary,
                )
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Text(
                text = AnnotatedString(if (streamingCursor) "$code ▍" else code).markTerms(highlights, colors.accent),
                style = Jarvis.type.body.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                    color = Color(0xFFE5EFFA),
                ),
            )
        }
    }
}

@Composable
private fun MarkdownTableCard(table: MarkdownBlock.Table, highlights: List<String>) {
    val colors = Jarvis.colors
    val shape = RoundedCornerShape(12.dp)
    val colCount = maxOf(table.headers.size, table.rows.maxOfOrNull { it.size } ?: 0)
    if (colCount == 0) return
    // Give a column the same width on every row, even when some cells wrap.
    val widths = remember(table) {
        List(colCount) { col ->
            val chars = (sequenceOf(table.headers) + table.rows.asSequence()).maxOf { row ->
                row.getOrNull(col).orEmpty().fold(0) { n, c -> n + if (c.code < 128) 8 else 15 }
            }
            (chars + 6).coerceIn(76, 220).dp
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .clip(shape)
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, shape),
    ) {
        Row(
            Modifier
                .background(colors.raised)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            for (c in 0 until colCount) {
                Text(
                    text = buildInlineMarkdown(
                        text = table.headers.getOrNull(c).orEmpty(),
                        codeBg = colors.control,
                        codeColor = Color(0xFF9EE8FF),
                        accentColor = colors.accent,
                        appendCursor = false,
                    ).markTerms(highlights, colors.accent),
                    style = Jarvis.type.label.copy(fontWeight = FontWeight.SemiBold, color = colors.textPrimary),
                    modifier = Modifier.width(widths[c]),
                )
            }
        }
        table.rows.forEach { row ->
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(colors.hairline))
            Row(
                Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                for (c in 0 until colCount) {
                    Text(
                        text = buildInlineMarkdown(
                            text = row.getOrNull(c).orEmpty(),
                            codeBg = colors.raised,
                            codeColor = Color(0xFF9EE8FF),
                            accentColor = colors.accent,
                            appendCursor = false,
                        ).markTerms(highlights, colors.accent),
                        style = Jarvis.type.label.copy(fontSize = 13.5.sp, lineHeight = 19.sp, color = colors.textPrimary),
                        modifier = Modifier.width(widths[c]),
                    )
                }
            }
        }
    }
}

internal fun buildInlineMarkdown(
    text: String,
    codeBg: Color,
    codeColor: Color,
    accentColor: Color,
    appendCursor: Boolean = false,
): AnnotatedString = buildAnnotatedString {
    var i = 0
    val n = text.length
    while (i < n) {
        // 1. Inline code `...`
        if (text[i] == '`') {
            val end = text.indexOf('`', i + 1)
            if (end > i + 1) {
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 14.sp,
                        color = codeColor,
                        background = codeBg,
                    ),
                ) {
                    append('\u00A0')
                    append(text.substring(i + 1, end))
                    append('\u00A0')
                }
                i = end + 1
                continue
            }
        }

        // Strong emphasis. Avoid interpreting the middle of an identifier as emphasis.
        if (text.startsWith("**", i) || (text.startsWith("__", i) && text.getOrNull(i - 1)?.isLetterOrDigit() != true)) {
            val end = text.indexOf(text.substring(i, i + 2), i + 2)
            if (end > i + 2) {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = Color.White)) {
                    append(
                        buildInlineMarkdown(
                            text = text.substring(i + 2, end),
                            codeBg = codeBg,
                            codeColor = codeColor,
                            accentColor = accentColor,
                            appendCursor = false,
                        ),
                    )
                }
                i = end + 2
                continue
            }
        }

        // 3. Strikethrough ~~...~~
        if (i + 1 < n && text[i] == '~' && text[i + 1] == '~') {
            val end = text.indexOf("~~", i + 2)
            if (end > i + 2) {
                withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                    append(text.substring(i + 2, end))
                }
                i = end + 2
                continue
            }
        }

        // Italic
        if ((text[i] == '*' || (text[i] == '_' && text.getOrNull(i - 1)?.isLetterOrDigit() != true)) &&
            i + 1 < n && text[i + 1] != text[i] && text[i + 1] != ' '
        ) {
            val end = text.indexOf(text[i], i + 1)
            if (end > i + 1 && text[end - 1] != ' ') {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(text.substring(i + 1, end))
                }
                i = end + 1
                continue
            }
        }

        // 5. Markdown link [label](url)
        if (text[i] == '[') {
            val closeBracket = text.indexOf(']', i + 1)
            if (closeBracket > i + 1 && closeBracket + 1 < n && text[closeBracket + 1] == '(') {
                val closeParen = text.indexOf(')', closeBracket + 2)
                if (closeParen > closeBracket + 2) {
                    val label = text.substring(i + 1, closeBracket)
                    val url = text.substring(closeBracket + 2, closeParen).trim()
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        withLink(
                            LinkAnnotation.Url(
                                url = url,
                                styles = TextLinkStyles(
                                    style = SpanStyle(
                                        color = accentColor,
                                        textDecoration = TextDecoration.Underline,
                                    ),
                                ),
                            ),
                        ) {
                            append(label)
                        }
                    } else {
                        withStyle(SpanStyle(color = accentColor)) {
                            append(label)
                        }
                    }
                    i = closeParen + 1
                    continue
                }
            }
        }

        append(text[i])
        i++
    }

    if (appendCursor) {
        withStyle(SpanStyle(color = accentColor, fontWeight = FontWeight.Bold)) {
            append(" ▍")
        }
    }
}
