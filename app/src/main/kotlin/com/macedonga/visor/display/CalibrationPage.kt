package com.macedonga.visor.display

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/** A standalone one-bit PNG small enough for an HTML echo URL. No user-supplied image or markup. */
internal object CalibrationPage {
    private const val SIDE = 600
    private const val PREFIX = "https://httpbun.com/mix/h=Content-Type:text%2Fhtml/b64="
    private val seven = intArrayOf(0x3f, 6, 0x5b, 0x4f, 0x66, 0x6d, 0x7d, 7, 0x7f, 0x6f)

    fun url(digits: String): String {
        val png = Base64.getEncoder().encodeToString(pattern(digits))
        val html = """<!doctype html><meta name=viewport content="width=device-width,initial-scale=1"><title>Jarvis</title><style>*{margin:0;background:black}img{width:100vw;height:100vh;object-fit:contain}</style><img alt=Jarvis src="data:image/png;base64,$png">"""
        return PREFIX + Base64.getEncoder().encodeToString(html.encodeToByteArray()).replace("/", "%2F")
    }

    fun pattern(digits: String): ByteArray {
        require(digits.length == 4 && digits.all { it in '0'..'9' })
        val rows = Array(SIDE) { ByteArray(SIDE / 8) }
        fun bar(x: Int, y: Int, w: Int, h: Int) {
            for (j in y until y + h) for (i in x until x + w) {
                rows[j][i / 8] = (rows[j][i / 8].toInt() or (128 shr (i % 8))).toByte()
            }
        }
        for (d in listOf(0, 12, 24, 36)) {
            val size = SIDE - 2 * d
            bar(d, d, size, 1)
            bar(d, SIDE - d - 1, size, 1)
            bar(d, d, 1, size)
            bar(SIDE - d - 1, d, 1, size)
        }
        // A square, a plus, two strokes and three strokes identify the four corners.
        bar(64, 64, 36, 36)
        bar(502, 75, 40, 12)
        bar(516, 61, 12, 40)
        repeat(2) { bar(64 + it * 22, 500, 12, 40) }
        repeat(3) { bar(484 + it * 22, 500, 12, 40) }
        for (width in 1..3) {
            val x = width * 144
            repeat(12) {
                bar(x, 80 + it * 2 * width, 64, width)
                bar(x + it * 2 * width, 452, width, 64)
            }
        }
        digits.forEachIndexed { i, digit ->
            val x = 76 + i * 120
            val bits = seven[digit - '0']
            fun segment(id: Int, dx: Int, y: Int, w: Int, h: Int) {
                if (bits and (1 shl id) != 0) bar(x + dx, y, w, h)
            }
            segment(0, 0, 210, 88, 16)
            segment(1, 72, 210, 16, 98)
            segment(2, 72, 292, 16, 98)
            segment(3, 0, 374, 88, 16)
            segment(4, 0, 292, 16, 98)
            segment(5, 0, 210, 16, 98)
            segment(6, 0, 292, 88, 16)
        }
        val compressed = ByteArrayOutputStream()
        val deflater = Deflater(9)
        try {
            DeflaterOutputStream(compressed, deflater).use { stream ->
                rows.forEachIndexed { y, row ->
                    stream.write(2) // PNG Up filter
                    val above = rows.getOrNull(y - 1)
                    stream.write(ByteArray(row.size) { i -> (row[i] - (above?.get(i) ?: 0)).toByte() })
                }
            }
        } finally {
            deflater.end()
        }
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeLong(0x89504E470D0A1A0AuL.toLong())
            fun chunk(name: String, payload: ByteArray) {
                val bytes = name.encodeToByteArray() + payload
                data.writeInt(payload.size)
                data.write(bytes)
                data.writeInt(CRC32().apply { update(bytes) }.value.toInt())
            }
            val header = java.nio.ByteBuffer.allocate(13).putInt(SIDE).putInt(SIDE).put(1).array()
            chunk("IHDR", header)
            chunk("IDAT", compressed.toByteArray())
            chunk("IEND", ByteArray(0))
        }
        return out.toByteArray()
    }
}
