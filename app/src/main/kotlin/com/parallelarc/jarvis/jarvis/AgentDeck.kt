package com.parallelarc.jarvis.jarvis

import com.parallelarc.jarvis.appString
import com.parallelarc.jarvis.R
import org.json.JSONArray
import org.json.JSONObject

/** The plain page is always sufficient for the teleprompter. Only the foreground lens needs this extra layer. */
internal data class LensSpan(val start: Int, val end: Int, val style: String)
internal data class LensVisual(
    val spans: List<LensSpan> = emptyList(),
    val panel: AgentBlock.Panel? = null,
    val seriesStart: Int = 0,
    val caption: String? = null,
    val image: JarvisChatImage? = null,
) {
    // Never serialize file names, prompts, URLs from Markdown, or the raw attachment key.
    fun json(preview: String? = null): JSONObject {
        val visual = JSONObject().put("version", AGENT_CONTENT_VERSION)
        if (caption != null) return visual.put("type", "figure").put("caption", caption).put("src", preview)
        if (panel != null) {
            val data = panel.series
            return visual.put("type", if (data == null) "card" else if (data.bars) "bar" else "line")
                .put("kind", panel.kind).put("title", panel.title)
                .put("rows", JSONArray(panel.rows.mapIndexed { i, field ->
                    JSONObject().put("label", field.label).put("value", field.value)
                        .put("fraction", data?.fraction(data.values[seriesStart + i]))
                })).apply { if (data?.bars == true) put("zero", data.fraction(0.0)) }
        }
        return visual.put("type", "text").put("spans", JSONArray(spans.map {
            JSONArray().put(it.start).put(it.end).put(it.style)
        }))
    }
}

internal data class LocalHudDeck(
    val pages: List<String> = emptyList(),
    val offsets: List<Int> = emptyList(),
    val visuals: List<LensVisual?> = emptyList(),
)

private data class ReadingLine(val text: String, val start: Int, val spans: List<LensSpan> = emptyList())

/** Keep character offsets into the original reply, including Markdown, to follow tts.clause playback. */
internal fun paginateLocalHudWithOffsets(
    rawText: String, maxCols: Int = 30, images: List<JarvisChatImage> = emptyList(), streaming: Boolean = false,
): LocalHudDeck {
    val pages = mutableListOf<String>()
    val offsets = mutableListOf<Int>()
    val visuals = mutableListOf<LensVisual?>()
    fun add(text: String, start: Int, visual: LensVisual?) {
        pages += text
        offsets += start
        visuals += visual
    }
    val blocks = agentContent(rawText, streaming)
    for (block in blocks) {
        val budget = if (blocks.size == 1) 7 else 6
        when (block) {
            is AgentBlock.Prose -> {
                val lines = readingLines(block, maxCols)
                for (chunk in lines.chunked(if (lines.size <= budget) budget else 6)) {
                    val spans = mutableListOf<LensSpan>()
                    var pos = 0
                    for (line in chunk) {
                        line.spans.forEach { spans += LensSpan(pos + it.start, pos + it.end, it.style) }
                        pos += line.text.length + 1
                    }
                    add(chunk.joinToString("\n") { it.text }, chunk.first().start,
                        if (spans.isEmpty()) null else LensVisual(spans))
                }
            }
            is AgentBlock.Figure -> {
                val image = block.attachment(images)
                val prefix = if (image?.exists == true) appString(R.string.chat_figure) else appString(R.string.chat_unavailable)
                val chunks = wrapHudLineRanges(block.caption, maxCols).chunked(3)
                chunks.forEachIndexed { i, ranges ->
                    val caption = ranges.joinToString("\n") { block.caption.substring(it.start, it.end) }
                    val lines = if (i == 0) "$prefix\n$caption" else caption
                    add(lines, if (i == 0) block.start else rawText.indexOf(block.caption, block.start) + ranges.first().start, if (i == 0) LensVisual(caption = caption, image = image) else null)
                }
            }
            is AgentBlock.Panel -> {
                val heading = (block.kindLabel?.let { appString(it) } ?: block.kind) + " · " + block.title
                val data = block.series
                val rows = block.rows
                val groups = if (data == null || data.bars) rows.chunked(3) else listOf(rows)
                groups.forEachIndexed { i, group ->
                    val start = if (i == 0) block.start else group.first().start
                    val summary = if (data == null || group.size <= 4) group else {
                        val min = data.values.indexOf(data.values.min())
                        val max = data.values.indexOf(data.values.max())
                        listOf(0, min, max, rows.lastIndex).distinct().sorted().map(rows::get)
                    }
                    val title = if (summary.size < group.size) appString(R.string.chat_excerpt, heading) else heading
                    val lines = (listOf(title) + summary.map { it.label + "  " + it.value })
                        .flatMap { line -> wrapHudLineRanges(line, maxCols).map { line.substring(it.start, it.end) } }
                    // If a field is long, keep every word, switching to regular reading pages as needed.
                    if (lines.size > 6) {
                        val end = rawText.indexOf('\n', group.last().start).let { if (it < 0) rawText.length else it }
                        val prose = AgentBlock.Prose(start, rawText.substring(start, end))
                        readingLines(prose, maxCols).chunked(6).forEach { part ->
                            add(part.joinToString("\n") { it.text }, part.first().start, null)
                        }
                    } else {
                        add(lines.joinToString("\n"), start, LensVisual(panel = block.copy(rows = group), seriesStart = i * 3))
                    }
                }
            }
        }
    }
    return LocalHudDeck(pages, offsets, visuals)
}

/** Paginate text locally for Meta Ray-Ban Display 600x600 @ 28sp (30 half-width visual columns, max 7 lines/page). */
internal fun paginateLocalHud(rawText: String, maxCols: Int = 30): List<String> {
    val clean = rawText.trim()
    if (clean.isEmpty()) return emptyList()
    val wrapped = ArrayList<String>()
    for (rawLine in clean.split('\n')) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue
        for (range in wrapHudLineRanges(line, maxCols)) wrapped.add(line.substring(range.start, range.end))
    }
    if (wrapped.isEmpty()) return emptyList()
    if (wrapped.size <= 7) return listOf(wrapped.joinToString("\n"))
    return wrapped.chunked(6).map { it.joinToString("\n") }
}

private const val KINSOKU_CLOSERS = "。，、；：？！）》」』】”’.,!?;:)"

private class HudLineRange(val start: Int, val end: Int)

/** Split one already-trimmed line into visual-column-bounded segments, keeping each segment's start / end index. */
private fun wrapHudLineRanges(line: String, maxCols: Int): List<HudLineRange> {
    require(maxCols >= 2)
    val out = ArrayList<HudLineRange>()
    var start = 0
    while (start < line.length) {
        if (line[start] == ' ') {
            start++
            continue
        }
        var cut = start
        var cols = 0
        var space = -1
        while (cut < line.length) {
            val cp = line.codePointAt(cut)
            val width = if (cp < 128) 1 else 2
            if (cols + width > maxCols) break
            if (cp == ' '.code) space = cut
            cols += width
            cut += Character.charCount(cp)
        }
        if (cut < line.length) {
            if (space > start && isHudWordChar(line[cut]) && isHudWordChar(line[cut - 1])) cut = space
            // Move the preceding character with a closing mark instead of overflowing the lens.
            var next = cut
            while (next < line.length && line[next] == ' ') next++
            if (next < line.length && line[next] in KINSOKU_CLOSERS) {
                var back = cut
                do {
                    back = line.offsetByCodePoints(back, -1)
                } while (back > start && (line[back] in KINSOKU_CLOSERS || line[back] == ' '))
                if (back > start) cut = back
            }
        }
        var end = cut
        while (end > start && line[end - 1] == ' ') end--
        out.add(HudLineRange(start, end))
        start = cut
    }
    return out
}

private fun isHudWordChar(ch: Char): Boolean =
    ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'

/** A line plus, for every kept character, its index in the line the transformations started from. */
private class OriginText(val text: String, val origin: IntArray)

private fun originReplace(src: OriginText, regex: Regex, keepGroup: Int?): OriginText {
    val sb = StringBuilder(src.text.length)
    val origins = IntArray(src.text.length)
    var n = 0
    var last = 0
    for (match in regex.findAll(src.text)) {
        val from = match.range.first
        val to = match.range.last + 1
        if (to <= last) continue
        for (i in last until from) {
            sb.append(src.text[i])
            origins[n++] = src.origin[i]
        }
        val kept = if (keepGroup != null) match.groups[keepGroup]?.range else null
        if (kept != null) {
            for (i in kept.first..kept.last) {
                sb.append(src.text[i])
                origins[n++] = src.origin[i]
            }
        }
        last = to
    }
    for (i in last until src.text.length) {
        sb.append(src.text[i])
        origins[n++] = src.origin[i]
    }
    return OriginText(sb.toString(), origins.copyOf(n))
}

private val HUD_HEADING_PREFIX = Regex("""^\s{0,3}#{1,6}\s+""")
private val HUD_QUOTE_PREFIX = Regex("""^\s*>\s?""")
private val HUD_LINK = Regex("""\[([^\]]+)]\([^)]+\)""")
private val HUD_BOLD = Regex("""\*\*([^*]+)\*\*""")

private val HUD_UNDER_BOLD = Regex("""(?<!\w)__([^_]+)__""")
private val HUD_STRIKE = Regex("""~~([^~]+)~~""")
private val HUD_ITALIC = Regex("""(?<!\*)\*([^* ](?:[^*]*[^* ])?)\*(?!\*)""")
private val HUD_UNDER_ITALIC = Regex("""(?<!\w)_([^_]+)_""")

/** Remove single-line Markdown markers (headings, quotes, links, bold, backticks) while tracking character origins. */
private fun stripInlineMarkdownWithOrigin(line: String): OriginText {
    var out = OriginText(line, IntArray(line.length) { it })
    out = originReplace(out, HUD_HEADING_PREFIX, null)
    out = originReplace(out, HUD_QUOTE_PREFIX, null)
    out = originReplace(out, HUD_LINK, 1)
    out = originReplace(out, HUD_BOLD, 1)
    out = originReplace(out, HUD_UNDER_BOLD, 1)
    out = originReplace(out, HUD_STRIKE, 1)
    out = originReplace(out, HUD_ITALIC, 1)
    out = originReplace(out, HUD_UNDER_ITALIC, 1)
    out = originReplace(out, Regex("`"), null)
    return out
}

private val listMark = Regex("""^(?:[-*+•]|\d{1,3}[.)])\s+""")
private val proseStyles = mapOf(
    "strong" to Regex("""\*\*[^*]+\*\*|(?<!\w)__[^_]+__"""),
    "italic" to Regex("""(?<!\*)\*[^* ](?:[^*]*[^* ])?\*(?!\*)|(?<!\w)_[^_]+_"""),
    "strike" to Regex("""~~[^~]+~~"""),
    "code" to Regex("\u0060[^\u0060]+\u0060"),
    "link" to HUD_LINK,
)

private fun readingLines(block: AgentBlock.Prose, maxCols: Int): List<ReadingLine> = buildList {
    var lineStart = block.start
    var fence = ""
    for (raw in block.markdown.split('\n')) {
        val text = raw.trim()
        val base = lineStart + raw.length - raw.trimStart().length
        lineStart += raw.length + 1
        if (text.isEmpty()) continue
        if (fence.isNotBlank()) {
            if (text.length >= fence.length && text.all { it == fence.first() }) fence = ""
            continue
        }
        fence = fenceStart.matchEntire(text)?.groupValues?.get(1).orEmpty()
        if (fence.isNotEmpty()) {
            add(ReadingLine(appString(R.string.chat_code_see_host), base))
            continue
        }
        val heading = HUD_HEADING_PREFIX.containsMatchIn(text)
        val quote = HUD_QUOTE_PREFIX.containsMatchIn(text)
        val marker = listMark.find(text)?.value
        val styles = arrayOfNulls<String>(text.length)
        if (heading) styles.fill("heading")
        if (quote) styles.fill("quote")
        if (marker != null) styles.fill("marker", 0, marker.trimEnd().length)
        for ((style, pattern) in proseStyles) {
            for (match in pattern.findAll(text)) styles.fill(style, match.range.first, match.range.last + 1)
        }
        val cleaned = stripInlineMarkdownWithOrigin(text)
        val body = cleaned.text
        if (body.isBlank()) continue
        for (range in wrapHudLineRanges(body, maxCols)) {
            var from = range.start
            val spans = mutableListOf<LensSpan>()
            while (from < range.end) {
                val style = styles[cleaned.origin[from]]
                var end = from + 1
                while (end < range.end && styles[cleaned.origin[end]] == style) end++
                if (style != null) spans += LensSpan(from - range.start, end - range.start, style)
                from = end
            }
            add(ReadingLine(body.substring(range.start, range.end), base + cleaned.origin[range.start], spans))
        }
    }
}
