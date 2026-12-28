package com.parallelarc.jarvis.connection

/** Fixed geometric patterns only. Distances are measured inward from each canvas edge. */
internal object LensCalibration {
    private const val SIDE = 600
    private const val CYAN = "#45e6ff"
    private const val GOLD = "#ffd170"
    val lines = "一二三四五六七".toList().joinToString("\n") { "左${it}明月松间照，清泉石上流右${it}" }

    fun render(pattern: String, margins: String?): String? {
        if (pattern !in setOf("ruler", "fine", "frame")) return null
        val values = (margins ?: "0,0,0,0").split(',').map { it.toIntOrNull() ?: return null }
        if (values.size != 4 || values.any { it !in 0..200 }) return null
        val (left, top, right, bottom) = values
        val w = SIDE - left - right
        val h = SIDE - top - bottom
        val cx = left + w / 2
        val cy = top + h / 2
        return buildString {
            append("""<svg xmlns="http://www.w3.org/2000/svg" width="600" height="600" viewBox="0 0 600 600">""")
            append("""<rect width="600" height="600" fill="black"/>""")
            append("""<g font-family="sans-serif" font-weight="bold" text-anchor="middle">""")
            fun label(x: Int, y: Int, s: String, size: Int, color: String = "white") {
                append("""<text x="$x" y="${y + size * 35 / 100}" font-size="$size" fill="$color">$s</text>""")
            }
            fun box(x: Int, y: Int, width: Int, height: Int, color: String) {
                append("""<rect x="${x+1}" y="${y+1}" width="${width-2}" height="${height-2}" fill="none" stroke="$color" stroke-width="2"/>""")
            }
            fun mark(x: Int, y: Int, number: Int) {
                box(x, y, 28, 28, if (number % 2 == 0) CYAN else GOLD)
                label(x+14, y+14, number.toString(), 21)
            }
            when (pattern) {
                "ruler" -> {
                    for (i in 0..6) {
                        val near = i*32
                        val far = SIDE - 28 - near
                        for (x in listOf(near, far)) {
                            mark(x, 286, i)
                            mark(286, x, i)
                            mark(x, near, i)
                            mark(x, far, i)
                        }
                    }
                    label(300, 300, "600 × 600", 26)
                }
                "fine" -> {
                    for (i in 0..7) {
                        // Stagger the markers laterally to resolve a single coarse interval.
                        val offset = 160 + 36*i
                        val inset = i*4
                        mark(offset, top + inset, i)
                        mark(offset, SIDE - bottom - inset - 28, i)
                        mark(left + inset, offset, i)
                        mark(SIDE - right - inset - 28, offset, i)
                    }
                    label(300, 300, "4 px", 26)
                }
                "frame" -> {
                    box(left, top, w, h, CYAN)
                    label(left+19, top+19, "1", 26, GOLD)
                    label(left+w-19, top+19, "2", 26, GOLD)
                    label(left+w-19, top+h-19, "3", 26, GOLD)
                    label(left+19, top+h-19, "4", 26, GOLD)
                    label(cx, top+20, "Jarvis", 26)
                    label(cx, cy, "$w × $h", 30)
                    label(cx, top+h-20, "1 / 2", 26)
                }
            }
            append("</g></svg>")
        }
    }
}
