package com.parallelarc.jarvis.connection

import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.xml.sax.InputSource

class LensCalibrationTest {
    private fun pattern(name: String, margins: String? = null) =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(
            InputSource(StringReader(requireNotNull(LensCalibration.render(name, margins)))),
        )

    @Test fun markersUseCanvasCoordinatesAndSupportAsymmetricInsets() {
        val ruler = pattern("ruler")
        assertEquals("0 0 600 600", ruler.documentElement.getAttribute("viewBox"))
        val labels = ruler.getElementsByTagName("text")
        for (i in 0..6) {
            assertEquals(8, (0 until labels.length).count { labels.item(it).textContent == i.toString() })
        }
        val fine = pattern("fine", "32,64,0,0").getElementsByTagName("rect")
        assertEquals("65", fine.item(1).attributes.getNamedItem("y").nodeValue)
        assertEquals("69", fine.item(5).attributes.getNamedItem("y").nodeValue)
        val frame = pattern("frame", "12,16,24,32")
        assertEquals("564 × 552", frame.getElementsByTagName("text").item(5).textContent)
    }

    @Test fun onlyAcceptsKnownPatternsAndFourBoundedValues() {
        assertNull(LensCalibration.render("other", null))
        for (s in listOf("0,0,0", "0,0,0,0,0", "0,-1,1,1", "0,0,201,0", "0,0,0,<")) {
            assertNull(LensCalibration.render("frame", s))
        }
    }
}
