package com.parallelarc.jarvis.jarvis

import androidx.compose.ui.res.stringResource
import com.parallelarc.jarvis.R
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.ui.JarvisIcons
import kotlin.math.abs

@Composable
internal fun AgentPanel(panel: AgentBlock.Panel, terms: List<String>) {
    val c = Jarvis.colors
    val shape = RoundedCornerShape(20.dp)
    val data = panel.series
    val timeline = panel.kind == "日程"
    val rows = panel.rows
    val hit = rows.indexOfFirst { row ->
        terms.any { row.label.contains(it, true) || row.value.contains(it, true) }
    }
    var expanded by rememberSaveable(panel.title, hit) { mutableStateOf(hit >= 0) }
    fun mark(s: String) = AnnotatedString(s).markTerms(terms, c.accent)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(c.surface).border(.5.dp, c.hairline, shape)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(mark(panel.kindLabel?.let { stringResource(it) } ?: panel.kind), style = Jarvis.type.label, color = c.accent,
                modifier = Modifier.background(c.accentDim, RoundedCornerShape(8.dp)).padding(horizontal = 9.dp, vertical = 5.dp))
            Text(mark(panel.title), Modifier.weight(1f), style = Jarvis.type.body, color = c.textPrimary)
        }
        if (data != null) {
            var selected by rememberSaveable(panel.title, hit) { mutableIntStateOf(hit) }
            val index = selected.takeIf { it in rows.indices } ?: rows.lastIndex
            val item = rows[index]
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(mark(item.value), style = Jarvis.type.title, color = c.textPrimary)
                    Text(mark(item.label), style = Jarvis.type.label, color = c.accent)
                }
                IconButton(enabled = index > 0, onClick = { selected = index - 1 }) {
                    Icon(JarvisIcons.ChevronLeft, stringResource(R.string.chat_chart_previous), tint = if (index > 0) c.textPrimary else c.textTertiary)
                }
                IconButton(enabled = index < rows.lastIndex, onClick = { selected = index + 1 }) {
                    Icon(JarvisIcons.Chevron, stringResource(R.string.chat_chart_next), tint = if (index < rows.lastIndex) c.textPrimary else c.textTertiary)
                }
            }
            SeriesPlot(data, index, stringResource(R.string.chat_chart_item, item.label, item.value, index + 1, rows.size)) { selected = it }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (data.bars && rows.size <= 5 && rows.all { it.label.length <= 4 }) {
                    rows.forEach {
                        Text(mark(it.label), Modifier.weight(1f), style = Jarvis.type.label,
                            color = if (it == item) c.accent else c.textSecondary, textAlign = TextAlign.Center)
                    }
                } else {
                    Text(mark(rows.first().label), Modifier.weight(1f), style = Jarvis.type.label, color = c.textSecondary)
                    Text(mark(rows.last().label), Modifier.weight(1f), style = Jarvis.type.label, color = c.textSecondary, textAlign = TextAlign.End)
                }
            }
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (expanded) stringResource(R.string.chat_chart_hide) else stringResource(R.string.chat_chart_show, rows.size), Modifier.weight(1f),
                    color = c.accent, style = Jarvis.type.label)
                Icon(JarvisIcons.ChevronDown, null, Modifier.size(18.dp).rotate(if (expanded) 180f else 0f), tint = c.accent)
            }
        }
        if (data == null || expanded) {
            rows.forEachIndexed { index, field ->
                if (index > 0 || data != null) Box(Modifier.fillMaxWidth().height(.5.dp).background(c.hairline))
                val featured = !timeline && index == 0 && data == null && field.value.length <= 16
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(mark(field.label), Modifier.weight(.38f), style = if (timeline) Jarvis.type.body else Jarvis.type.label,
                        color = if (timeline) c.accent else c.textSecondary)
                    Text(mark(field.value), Modifier.weight(.62f),
                        style = if (featured) Jarvis.type.readoutSmall else Jarvis.type.body,
                        color = c.textPrimary, textAlign = if (timeline) TextAlign.Start else TextAlign.End)
                }
            }
        }
    }
}

@Composable
private fun SeriesPlot(series: Series, index: Int, description: String, select: (Int) -> Unit) {
    val c = Jarvis.colors
    val values = series.values
    val bars = series.bars
    Canvas(Modifier.fillMaxWidth().height(136.dp).padding(horizontal = 6.dp, vertical = 9.dp)
        .semantics { contentDescription = description }
        .pointerInput(series) {
            detectTapGestures { select(chartSelection(it.x, size.width.toFloat(), values.size, bars)) }
        }
        .pointerInput(series) {
            detectHorizontalDragGestures { change, _ ->
                change.consume()
                select(chartSelection(change.position.x, size.width.toFloat(), values.size, bars))
            }
        }) {
        val step = size.width / if (bars) values.size else values.lastIndex
        fun x(i: Int) = (i + if (bars) .5f else 0f) * step
        fun y(v: Double) = size.height * (1 - series.fraction(v))
        fun point(i: Int) = Offset(x(i), y(values[i]))
        for (i in 0..2) {
            val height = size.height * i / 2
            drawLine(c.hairline, Offset(0f, height), Offset(size.width, height), 1.dp.toPx())
        }
        if (bars) {
            val baseline = y(0.0)
            val width = minOf(step * .62f, 36.dp.toPx())
            drawLine(c.textTertiary, Offset(0f, baseline), Offset(size.width, baseline), 1.dp.toPx())
            values.forEachIndexed { i, value ->
                val end = y(value)
                drawRect(if (index == i) c.accent else c.accent.copy(alpha = .45f),
                    Offset(x(i) - width / 2, minOf(end, baseline)), Size(width, abs(baseline - end)))
            }
        } else {
            val area = Path().apply {
                moveTo(0f, size.height)
                values.forEachIndexed { i, value -> lineTo(x(i), y(value)) }
                lineTo(size.width, size.height)
                close()
            }
            drawPath(area, Brush.verticalGradient(listOf(c.accent.copy(alpha = .23f), c.accent.copy(alpha = 0f))))
            for (i in 1..values.lastIndex) drawLine(c.accent, point(i - 1), point(i), 2.dp.toPx(), StrokeCap.Round)
            drawLine(c.accent.copy(alpha = .6f), Offset(x(index), 0f), Offset(x(index), size.height), 1.dp.toPx())
        }
        drawCircle(c.surface, 6.dp.toPx(), point(index))
        drawCircle(c.accent, 4.dp.toPx(), point(index))
    }
}
