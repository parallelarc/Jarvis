package com.parallelarc.jarvis.jarvis

import androidx.annotation.StringRes
import com.parallelarc.jarvis.AppLanguage
import com.parallelarc.jarvis.appString
import com.parallelarc.jarvis.R
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class HistoryKind(@StringRes val title: Int) {
    ALL(R.string.chat_all), VOICE(R.string.chat_voice), IMAGE(R.string.chat_images), VIDEO(R.string.chat_videos), ACTION(R.string.chat_actions);

    fun accepts(turn: JarvisChatTurn): Boolean = when (this) {
        ALL -> true
        VOICE -> turn.audioName.isNotBlank()
        IMAGE -> turn.images.isNotEmpty()
        VIDEO -> turn.videos.isNotEmpty()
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
            turn.displayQuestion.contains(term, ignoreCase = true) || turn.answer.contains(term, ignoreCase = true) ||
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

internal fun historyTime(ms: Long?, today: LocalDate, zone: ZoneId): String {
    if (ms == null || ms <= 0) return ""
    val time = Instant.ofEpochMilli(ms).atZone(zone)
    val date = time.toLocalDate()
    val locale = AppLanguage.locale.value
    val clock = DateTimeFormatter.ofPattern("HH:mm", locale)
    val prefix = when {
        date == today -> ""
        date == today.minusDays(1) -> appString(R.string.gallery_yesterday) + " "
        date.year == today.year -> date.format(DateTimeFormatter.ofPattern(appString(R.string.chat_month_day), locale)) + " "
        else -> date.format(DateTimeFormatter.ofPattern(appString(R.string.chat_year_date), locale)) + " "
    }
    return prefix + time.format(clock)
}
