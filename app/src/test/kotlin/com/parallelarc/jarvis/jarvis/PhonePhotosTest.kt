package com.parallelarc.jarvis.jarvis

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhonePhotosTest {
    private fun photo(id: Long, time: Long, shot: Boolean = false) = PhonePhoto("external_primary", id, 3, time, shot)

    @Test fun timeWindowScreenshotsAndOffsetPrecedeLimit() {
        val input = sequenceOf(photo(9, 30), photo(1, 10, true), photo(4, 40, true), photo(2, 20, true), photo(3, 20, true))
        val query = JSONObject().put("fromMs", 10).put("untilMs", 40).put("screenshotsOnly", true)
            .put("offset", 1).put("limit", 1)
        assertEquals(listOf(2L, 1L), phonePhotoPage(input, query).map { it.id })
    }

    @Test fun boundedPageIncludesOnlyOneLookahead() {
        val rows = (1L..50L).asSequence().map { photo(it, it) }
        assertEquals(21, phonePhotoPage(rows, JSONObject().put("limit", 1000)).size)
        assertEquals(50L, phonePhotoPage(rows, JSONObject()).first().id)
        assertTrue(phonePhotoPage(rows, JSONObject().put("offset", 60)).isEmpty())
    }

    @Test fun listOmitsNamesPathsAndBytesAndIdChangesOnEdit() {
        val row = photo(2, 10)
        assertEquals(setOf("photoId", "takenAt", "screenshot"), row.metadata().keys().asSequence().toSet())
        assertFalse(row.key == row.copy(generation = 9).key)
        assertFalse(row.key == row.copy(volume = "1234-abcd").key)
    }

    @Test fun screenshotsAndTimeFallback() {
        assertTrue(isScreenshot("Screenshots", "abc.png"))
        assertTrue(isScreenshot(null, "Screenshot_2026.png"))
        assertTrue(isScreenshot("屏幕截图", null))
        assertFalse(isScreenshot("Camera", "IMG.jpg"))
        assertEquals(25_000L, phonePhotoTime(0, 25))
        assertEquals(12L, phonePhotoTime(12, 25))
    }
}
