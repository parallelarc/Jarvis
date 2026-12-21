@file:OptIn(KitInternal::class)

package com.macedonga.visor.display

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.TextPaint
import android.text.TextUtils
import android.util.Base64
import com.macedonga.visor.R
import com.macedonga.visor.dat.DatLayout
import com.macedonga.visor.kit.protocol.KitInternal
import com.macedonga.visor.kit.protocol.Layout
import com.macedonga.visor.kit.protocol.LayoutAlign
import com.macedonga.visor.kit.protocol.LayoutStyle
import java.io.ByteArrayOutputStream
import java.text.BreakIterator
import java.util.Locale
import kotlin.random.Random

internal enum class Pattern(val label: Int, val hint: Int) {
    READ(R.string.hd_read, R.string.hd_read_hint),
    NATIVE(R.string.hd_type, R.string.hd_type_hint),
    PNG(R.string.hd_png, R.string.hd_image_hint),
    SCALED(R.string.hd_scaled, R.string.hd_image_hint),
    LIST(R.string.hd_list, R.string.hd_list_hint),
}

internal fun nextDigits(previous: String, random: Random = Random.Default): String {
    val value = random.nextInt(10_000).toString().padStart(4, '0')
    return if (value == previous) ((value.toInt() + 1) % 10_000).toString().padStart(4, '0') else value
}

internal data class DisplayLine(val title: String, val detail: String, val selected: Boolean = false)

/** Only the visible rows. Identifiers stay with the controller and never enter the layout. */
internal data class DisplayPage(
    val heading: String,
    val lines: List<DisplayLine>,
    val focus: Int,
    val inset: Int = 36,
) {
    init {
        require(lines.size in 1..3 && focus in lines.indices && inset in 0..60)
    }

    fun titleAt(i: Int) = (if (focus == i) "> " else "   ") + (if (lines[i].selected) "✓ " else "") + lines[i].title
}

/** Three lines per title page. Keep a combining mark or surrogate pair with its base character. */
internal fun titlePages(title: String): List<String> {
    val text = title.replace(Regex("[\\p{Cc}\\p{Zl}\\p{Zp}]"), " ")
    if (text.isBlank()) return listOf("—")
    val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(text) }
    val letters = buildList {
        var start = boundaries.first()
        while (true) {
            val end = boundaries.next()
            if (end == BreakIterator.DONE) break
            add(text.substring(start, end))
            start = end
        }
    }
    return letters.chunked(11).map { it.joinToString("") }.chunked(3).map { it.joinToString("\n") }
}

internal data class SampleList(
    val focus: Int = 0,
    val selected: Int = 0,
    val raster: Boolean = false,
    val inset: Int = 36,
    val titlePage: Int? = null,
) {
    val titles get() = titlePages(samples[focus].title)
    fun script() = titlePage?.let { titles[it] } ?: displayScript(Pattern.LIST, "", page)
    val first get() = focus / 3 * 3
    val page get() = DisplayPage("选择会话    ${first / 3 + 1} / 2", samples.drop(first).take(3).mapIndexed { i, line ->
        line.copy(selected = first + i == selected)
    }, focus - first, inset)

    fun move(by: Int) = copy(focus = (focus + by).coerceIn(samples.indices), titlePage = null)
    fun flip() = copy(focus = (focus + 3) % samples.size, titlePage = null)

    private companion object {
        val samples = listOf(
            DisplayLine("语音测试", "Jarvis · 2 分钟前"),
            DisplayLine("阅读计划", "个人 · 1 小时前"),
            DisplayLine("修复 Android 构建与中文布局超长标题", "示例 · 忙碌"),
            DisplayLine("语音测试", "Watch · 8 分钟前"),
            DisplayLine("日目与未末 0O 1l", "学习 · 昨天"),
            DisplayLine("Codex 会话选择", "Jarvis · 昨天"),
        )
    }
}

internal data class DisplayFrame(val layout: Layout, val image: String? = null)

private const val GLYPHS = "日目 未末 晴睛 0O 1l"
private const val SIDE = 600 // DAT layout units. Physical coverage is determined by the wearer.

internal fun testFrame(mode: Pattern, digits: String, sample: SampleList): DisplayFrame = when (mode) {
    Pattern.READ -> DisplayFrame(Layout {
        padding = 56
        gap = 28
        align = LayoutAlign.CENTER
        height = SIDE
        text("贾维斯") { style = LayoutStyle.HEADING; align = LayoutAlign.CENTER }
        text(digits) { style = LayoutStyle.HEADING; align = LayoutAlign.CENTER }
    })
    Pattern.NATIVE -> DisplayFrame(Layout {
        padding = 36
        gap = 22
        text("贾维斯  $digits") { style = LayoutStyle.HEADING }
        text(GLYPHS) { style = LayoutStyle.HEADING }
        text("28  $GLYPHS") { style = LayoutStyle.BODY }
        text("24  $GLYPHS") { style = LayoutStyle.TITLE }
        text("22  $GLYPHS") { style = LayoutStyle.META }
    })
    Pattern.PNG, Pattern.SCALED -> bitmapFrame(if (mode == Pattern.PNG) 1 else 2) { drawCard(digits) }
    Pattern.LIST -> listFrame(sample.page, sample.raster)
}

internal fun listFrame(page: DisplayPage, raster: Boolean) = if (raster) {
    bitmapFrame(1) { drawPage(page) }
} else {
    DisplayFrame(Layout {
        padding = page.inset
        gap = 20
        text(page.heading) { style = LayoutStyle.HEADING; maxLines = 1 }
        page.lines.forEachIndexed { i, line ->
            column {
                gap = 4
                text(page.titleAt(i)) { style = if (i == page.focus) LayoutStyle.HEADING else LayoutStyle.BODY; maxLines = 2 }
                text(line.detail) { style = LayoutStyle.META; maxLines = 1 }
            }
        }
    })
}

private fun bitmapFrame(scale: Int, draw: Canvas.() -> Unit): DisplayFrame {
    val input = SIDE * scale
    val bitmap = Bitmap.createBitmap(input, input, Bitmap.Config.ARGB_8888)
    val png = ByteArrayOutputStream()
    try {
        bitmap.setHasAlpha(false)
        Canvas(bitmap).apply {
            drawColor(Color.BLACK)
            scale(scale.toFloat(), scale.toFloat())
            draw()
        }
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, png))
    } finally {
        bitmap.recycle()
    }
    // Use the production fitter. The second pass during DAT encoding is a no-op at or below its limit.
    val uri = DatLayout.fitted("data:image/png;base64," + Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP))
    val sent = Base64.decode(uri.substringAfter(','), Base64.DEFAULT)
    val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(sent, 0, sent.size, info)
    check(info.outWidth in 1..SIDE && info.outHeight in 1..SIDE)
    val description = "$input×$input PNG (${png.size()} B) → ${info.outWidth}×${info.outHeight} " +
        "${info.outMimeType.substringAfter('/').uppercase()} (${sent.size} B)"
    return DisplayFrame(Layout { padding = 0; image(uri) { height = SIDE } }, description)
}

private fun Canvas.drawCard(digits: String) {
    val ink = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    fun label(value: String, x: Int, y: Int, size: Int) {
        ink.textSize = size.toFloat()
        drawText(value, x.toFloat(), y.toFloat(), ink)
    }
    val pen = Paint().apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 1f }
    for (margin in listOf(0, 12, 24, 36)) {
        val edge = margin + 0.5f
        drawRect(edge, edge, SIDE - edge, SIDE - edge, pen)
    }
    label("A", 44, 70, 26)
    label("B", 536, 70, 26)
    label("C", 44, 551, 26)
    label("D", 536, 551, 26)
    label("贾维斯  $digits", 145, 86, 40)
    for ((i, size) in listOf(40, 28, 24, 22).withIndex()) label("$size  $GLYPHS", 60, 142 + i * 42, size)
    drawLine(272f, 300.5f, 328f, 300.5f, pen)
    drawLine(300.5f, 272f, 300.5f, 328f, pen)
    for (width in 1..3) {
        val x = 72 + (width - 1) * 162
        label("$width px", x, 375, 22)
        for (j in 0..11) {
            val offset = j * width * 2f
            drawRect(x + offset, 396f, x + offset + width, 442f, ink)
            drawRect(x.toFloat(), 454f + offset, x + 80f, 454f + offset + width, ink)
        }
    }
    label("0    12    24    36", 196, 550, 22)
}

private fun Canvas.drawPage(page: DisplayPage) {
    val ink = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    val x = page.inset.toFloat()
    fun line(value: String, y: Float, size: Float) {
        ink.textSize = size
        val visible = TextUtils.ellipsize(value, ink, SIDE - 2 * x, TextUtils.TruncateAt.END)
        drawText(visible.toString(), x, y, ink)
    }
    line(page.heading, x + 46, 40f)
    page.lines.forEachIndexed { i, row ->
        val y = x + 128 + i * 136
        line(page.titleAt(i), y, if (i == page.focus) 40f else 30f)
        line(row.detail, y + 42, 24f)
    }
}
