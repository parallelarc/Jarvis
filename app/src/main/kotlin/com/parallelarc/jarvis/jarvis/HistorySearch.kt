package com.parallelarc.jarvis.jarvis

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class HistoryKind(val title: String) {
    ALL("全部"), VOICE("原声"), IMAGE("图片"), VIDEO("视频"), ACTION("操作");

    fun accepts(turn: JarvisChatTurn): Boolean = when (this) {
        ALL -> true
        VOICE -> turn.audioName.isNotBlank()
        IMAGE -> turn.images.isNotEmpty()
        VIDEO -> turn.videoLabels.isNotEmpty()
        ACTION -> turn.tools.isNotEmpty()
    }
}

private val whitespace = Regex("\\s+")
internal fun historyTerms(query: String): List<String> =
    query.trim().split(whitespace).filter { it.isNotEmpty() }.distinctBy { it.lowercase() }

internal fun filterHistory(
    turns: List<JarvisChatTurn>,
    search: String,
    kind: HistoryKind = HistoryKind.ALL,
): List<JarvisChatTurn> {
    val terms = historyTerms(search)
    if (terms.isEmpty() && kind == HistoryKind.ALL) return turns
    return turns.filter { turn ->
        kind.accepts(turn) && terms.all { term ->
            turn.question.contains(term, ignoreCase = true) || turn.answer.contains(term, ignoreCase = true) ||
                turn.videoLabels.any { it.contains(term, ignoreCase = true) } ||
                turn.tools.any { humanizeToolName(it).contains(term, ignoreCase = true) }
        }
    }
}

internal fun historyExcerpt(text: String, terms: List<String>, length: Int = 92): String {
    val hit = terms.map { text.indexOf(it, ignoreCase = true) }.filter { it >= 0 }.minOrNull() ?: 0
    var start = (hit - 16).coerceAtLeast(0)
    if (text.getOrNull(start)?.isLowSurrogate() == true) start--
    var end = (start + length).coerceAtMost(text.length)
    if (text.getOrNull(end)?.isLowSurrogate() == true) end--
    return (if (start > 0) "…" else "") + text.substring(start, end).replace(whitespace, " ").trim() +
        (if (end < text.length) "…" else "")
}

internal fun AnnotatedString.markTerms(terms: List<String>, accent: Color): AnnotatedString {
    if (terms.isEmpty()) return this
    val out = AnnotatedString.Builder(this)
    val style = SpanStyle(color = accent, background = accent.copy(alpha = 0.15f))
    for (term in terms) {
        if (term.isEmpty()) continue
        var pos = text.indexOf(term, ignoreCase = true)
        while (pos >= 0) {
            out.addStyle(style, pos, pos + term.length)
            pos = text.indexOf(term, pos + term.length, ignoreCase = true)
        }
    }
    return out.toAnnotatedString()
}

private val clock = DateTimeFormatter.ofPattern("HH:mm")
internal fun historyTime(ms: Long?, today: LocalDate, zone: ZoneId): String {
    if (ms == null || ms <= 0) return ""
    val time = Instant.ofEpochMilli(ms).atZone(zone)
    val date = time.toLocalDate()
    val prefix = when {
        date == today -> ""
        date == today.minusDays(1) -> "昨天 "
        date.year == today.year -> "${date.monthValue}月${date.dayOfMonth}日 "
        else -> "${date.year}年${date.monthValue}月${date.dayOfMonth}日 "
    }
    return prefix + time.format(clock)
}
