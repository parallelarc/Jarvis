package com.macedonga.visor.display

import java.net.URI
import java.util.Base64
import javax.imageio.ImageIO
import org.junit.Assert.*
import org.junit.Test

class CalibrationPageTest {
    @Test fun onlySyntheticDigitsCanEnterThePage() {
        for (input in listOf("", "123", "01234", "１２３４", "000\n", "<script>", "file:///photo")) {
            assertThrows(IllegalArgumentException::class.java) { CalibrationPage.url(input) }
        }
    }

    @Test fun shortcutContainsOneIntactMonochromeImageAndNoTextAnswer() {
        val uri = URI(CalibrationPage.url("0719"))
        assertEquals("https", uri.scheme)
        assertEquals("httpbun.com", uri.host)
        assertNull(uri.query)
        assertNull(uri.fragment)
        assertTrue(uri.path.startsWith("/mix/h=Content-Type:text/html/b64="))
        val page = Base64.getDecoder().decode(uri.path.substringAfter("b64=")).decodeToString()
        assertTrue(page.contains("<title>Jarvis</title>"))
        val data = page.substringAfter("data:image/png;base64,").substringBefore('"')
        val html = page.replace(data, "")
        assertFalse(html.contains("0719"))
        assertFalse(html.contains("<script"))
        assertFalse(html.contains("://"))
        val png = Base64.getDecoder().decode(data)
        assertArrayEquals(CalibrationPage.pattern("0719"), png)
        val image = ImageIO.read(png.inputStream())
        assertEquals(600, image.width)
        assertEquals(600, image.height)
        assertEquals(1, image.colorModel.pixelSize)
        fun white(x: Int, y: Int) = image.getRGB(x, y) == -1
        assertTrue(white(64, 64) && white(99, 99) && white(80, 80))
        assertFalse(white(100, 100))
        assertTrue(white(520, 65) && white(504, 79))
        assertFalse(white(504, 65))
        assertTrue(white(64, 502) && white(90, 502) && !white(110, 502))
        assertTrue(white(487, 502) && white(510, 502) && white(532, 502))
        for (x in listOf(0, 12, 24, 36)) assertTrue(white(x, 300) && white(599 - x, 300))
        for (w in 1..3) {
            assertTrue(white(144 * w, 79 + w))
            assertFalse(white(144 * w, 80 + w))
        }
    }

    @Test fun everyDigitRendersItsOwnSegmentsWithinTheShortcutBudget() {
        val expected = listOf("abcdef", "bc", "abdeg", "abcdg", "bcfg", "acdfg", "acdefg", "abc", "abcdefg", "abcdfg")
        val centers = listOf(44 to 218, 80 to 250, 80 to 350, 44 to 382, 8 to 350, 8 to 250, 44 to 300)
        for (i in 0..9) {
            val value = (0..3).joinToString("") { ((i + it) % 10).toString() }
            assertTrue(CalibrationPage.url(value).length < 2048)
            val image = ImageIO.read(CalibrationPage.pattern(value).inputStream())
            value.forEachIndexed { index, c ->
                val segments = centers.mapIndexedNotNull { bit, (x, y) ->
                    ('a' + bit).takeIf { image.getRGB(76 + index * 120 + x, y) == -1 }
                }.joinToString("")
                assertEquals(expected[c.digitToInt()], segments)
            }
        }
    }
}
