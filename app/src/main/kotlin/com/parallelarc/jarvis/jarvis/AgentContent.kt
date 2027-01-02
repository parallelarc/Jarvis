package com.parallelarc.jarvis.jarvis

import com.parallelarc.jarvis.appString
import com.parallelarc.jarvis.R

/** Jarvis content v1. The wire representation is readable Markdown, including when sent to an older client. */
internal const val AGENT_CONTENT_VERSION = 1

internal sealed interface AgentBlock {
    val start: Int
    data class Prose(override val start: Int, val markdown: String) : AgentBlock
    data class Figure(override val start: Int, val caption: String, val ref: String) : AgentBlock
    data class Panel(
        override val start: Int, val kind: String, val title: String, val rows: List<Field>,
        val series: Series? = null,
    ) : AgentBlock
}

internal data class Field(val label: String, val value: String, val start: Int)
internal data class Series(val values: List<Double>, val bars: Boolean) {
    val low = if (bars) minOf(0.0, values.min()) else values.min()
    val high = if (bars) maxOf(0.0, values.max()) else values.max()
    fun fraction(value: Double): Float =
        if (low == high) (if (bars) 0f else .5f) else ((value - low) / (high - low)).toFloat()
}

// Kind strings are protocol identifiers. Keep them intact in raw Markdown, wire data and search.
internal val AgentBlock.Panel.kindLabel: Int? get() = when (kind) {
    "天气" -> R.string.chat_panel_weather
    "日程" -> R.string.chat_panel_schedule
    "价格" -> R.string.chat_panel_price
    "指标" -> R.string.chat_panel_metrics
    "趋势" -> R.string.chat_panel_trend
    "对比" -> R.string.chat_panel_comparison
    else -> null
}

private val panelStart = Regex("""#{1,4}\s+(天气|日程|价格|指标|趋势|对比)\s*[·｜|]\s*(.{1,60})""")
private val fieldLine = Regex("""[-*•+]\s+(.{1,32}?)\s*(?:：|:\s+)\s*(.{1,160})""")
private val quantity = Regex("""([+\-−]?\d{1,12}(?:\.\d{1,8})?)\s*([\p{L}%％°℃℉¥￥$€²³/]{0,10})""")
private val figureLine = Regex("""!\[([^\]\n]{1,100})]\((图[0-9a-f]{12})\)""")
internal val fenceStart = Regex("^(\u0060{3,}|~{3,}).*")

private fun series(kind: String, rows: List<Field>): Series? {
    if (rows.size !in 2..24) return null
    val numbers = rows.map { quantity.matchEntire(it.value) ?: return null }
    if (numbers.any { it.groupValues[2] != numbers.first().groupValues[2] }) return null
    return Series(numbers.map { it.groupValues[1].replace('−', '-').toDouble() }, kind == "对比")
}

/**
 * Only upgrade complete, explicitly typed runs. Leave malformed data, unsupported units and code examples intact.
 * Offsets refer to the unmodified reply so that page tracking keeps working with streaming speech.
 */
internal fun agentContent(raw: String, streaming: Boolean = false): List<AgentBlock> {
    if (raw.isBlank()) return emptyList()
    val out = mutableListOf<AgentBlock>()
    val lines = raw.split('\n')
    val starts = IntArray(lines.size + 1)
    for (i in lines.indices) starts[i + 1] = starts[i] + lines[i].length + 1
    var pending = 0
    fun flush(end: Int) {
        if (pending >= end) return
        val md = raw.substring(pending, end)
        if (md.isNotBlank()) out += AgentBlock.Prose(pending, md)
    }
    var fence = ""
    var i = 0
    while (i < lines.size) {
        val start = starts[i]
        val line = lines[i++].trim()
        if (fence.isNotEmpty()) {
            if (line.length >= fence.length && line.all { it == fence.first() }) fence = ""
            continue
        }
        fence = fenceStart.matchEntire(line)?.groupValues?.get(1).orEmpty()
        if (fence.isNotEmpty()) continue
        // Keep an incomplete image key out of the UI while its final tokens are in flight.
        if (streaming && i == lines.size && line.startsWith("![") && "](" in line && !line.endsWith(')')) {
            flush(start)
            val caption = line.substringAfter("![").substringBefore("](")
            if (caption.isNotBlank()) out += AgentBlock.Prose(raw.indexOf("![", start) + 2, caption)
            return out
        }
        val figure = figureLine.matchEntire(line)
        if (figure != null && figure.groupValues[1].isNotBlank()) {
            flush(start)
            out += AgentBlock.Figure(start, figure.groupValues[1].trim(), figure.groupValues[2])
            pending = starts[i]
            continue
        }
        val match = panelStart.matchEntire(line) ?: continue
        val (kind, title) = match.destructured
        val chart = kind == "趋势" || kind == "对比"
        var j = i
        while (j < lines.size && lines[j].isBlank()) j++
        val rows = mutableListOf<Field>()
        // A partially typed number or unit must not change the plotted scale or flash a list between points.
        var pendingRow = false
        while (j < lines.size && rows.size <= 24) {
            if (streaming && j == lines.lastIndex && rows.size >= (if (chart) 2 else 1) &&
                lines[j].trimStart().firstOrNull() in listOf('-', '*', '•', '+')
            ) {
                pendingRow = true
                break
            }
            val (label, value) = fieldLine.matchEntire(lines[j].trim())?.destructured ?: break
            if (label.isBlank() || value.isBlank()) break
            rows += Field(label.trim(), value.trim(), starts[j])
            j++
        }
        if (rows.isEmpty() || rows.size > 24 || title.isBlank() ||
            !pendingRow && lines.getOrNull(j)?.trim()?.let { it.length > 1 && it[0] in "-*•+" && it[1].isWhitespace() } == true
        ) continue
        val data = if (chart) series(kind, rows) ?: continue else null
        flush(start)
        out += AgentBlock.Panel(start, kind, title.trim(), rows, data)
        if (pendingRow) return out
        pending = starts[j]
        i = j
    }
    flush(raw.length)
    return out
}

internal fun readableAnswer(raw: String): String =
    if ("![" !in raw) raw else raw.lineSequence().joinToString("\n") { line ->
        figureLine.matchEntire(line.trim())?.groupValues?.get(1)?.let { appString(R.string.chat_figure_caption, it) } ?: line
    }

internal fun AgentBlock.Figure.attachment(images: List<JarvisChatImage>): JarvisChatImage? =
    images.singleOrNull { it.ref == ref }

internal fun chartSelection(x: Float, width: Float, count: Int, bars: Boolean): Int {
    if (width <= 0 || count <= 1) return 0
    val ratio = (x / width).coerceIn(0f, 1f)
    return (if (bars) (ratio * count).toInt() else (ratio * (count - 1) + .5f).toInt()).coerceIn(0, count - 1)
}
