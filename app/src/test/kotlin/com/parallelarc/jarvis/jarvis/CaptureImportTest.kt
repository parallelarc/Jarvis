package com.parallelarc.jarvis.jarvis

import com.parallelarc.jarvis.core.media.Asset
import com.parallelarc.jarvis.core.media.Capture
import com.parallelarc.jarvis.core.media.CaptureType
import com.parallelarc.jarvis.core.media.ImportProblem
import com.parallelarc.jarvis.core.media.Kept
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CaptureImportTest {
    private val kept = Kept("photo", "local", CaptureType.PHOTO, 1L)
    private val saved = MutableStateFlow(emptyMap<String, Kept>())
    private val active = MutableStateFlow(emptySet<String>())
    private val problem = MutableStateFlow<ImportProblem?>(null)

    @Test
    fun olderManualShutterAndKeptCopiesAreReachableBeyondFirstPage() {
        val taken = 1_800_000_000_000L
        val glasses = Capture("manual", 0, listOf(Asset("preview", 2, 4), Asset("hd", 2, 99)), taken * 1_000_000)
        val kept = (1..90).associate { i -> "saved$i" to Kept("saved$i", "local", CaptureType.PHOTO, taken + i) }
        val query = org.json.JSONObject().put("mediaType", "photo")
        fun page() = capturePage(listOf(glasses, glasses.copy(handle = "saved1", timestampNs = (taken + 1) * 1_000_000)), kept, emptySet(), null, query, 20)
        val first = page()
        assertEquals(91, first.getInt("total"))
        assertEquals(20, first.getInt("nextOffset"))
        query.put("offset", 90)
        val last = page()
        assertFalse(last.has("nextOffset"))
        val photo = last.getJSONArray("captures").getJSONObject(0)
        assertEquals("manual", photo.getString("captureId"))
        assertEquals(true, photo.getBoolean("onGlasses"))
        assertFalse(photo.getBoolean("hasHdOnPhone"))
        query.put("offset", 0).put("untilMs", taken + 1)
        assertEquals(1, page().getInt("total"))
    }

    @Test
    fun lateListingExcludesKnownStaleAndVideoCapturesAndKeepsAmbiguity() = runBlocking {
        val now = System.currentTimeMillis()
        val photo = Capture("photo", 0, listOf(Asset("preview", 2, 4), Asset("hd", 2, 99)), now * 1_000_000)
        val older = listOf(
            photo.copy(handle = "known"), photo.copy(handle = "old", timestampNs = (now - 60_000) * 1_000_000),
            photo.copy(handle = "movie", kindCode = 3074), photo.copy(handle = "unknown", timestampNs = 0),
        )
        var refreshes = 0
        val found = awaitShutterPhotos(setOf("known"), now, 1500, { refreshes++ }) {
            if (refreshes == 1) older else older + photo
        }
        assertEquals(photo, found.single())
        val pair = listOf(photo, photo.copy(handle = "another"))
        assertEquals(pair, awaitShutterPhotos(emptySet(), now, 1500, {}) { pair })
        assertEquals(emptyList<Capture>(), awaitShutterPhotos(emptySet(), now, 350, {}) { emptyList() })
    }

    @Test
    fun briefMicDrainIsAllowedButAnOngoingRecordingIsLeftAlone() = runBlocking {
        var recording = true
        assertEquals(true, awaitCameraMic { recording.also { recording = false } })
        assertFalse(awaitCameraMic { true })
    }

    @Test
    fun blockedImportNeverStartsOrWaitsAndLocalCopiesStillWork() = runBlocking {
        for (code in listOf("WIFI_OFF", "WIFI_DIRECT_PERMISSION_REQUIRED")) {
            val result = awaitCapture("photo", saved, active, problem, 45_000L, { code }) { error("import") }
            assertEquals(CaptureImport.Failed(code), result)
        }
        saved.value = mapOf("photo" to kept)
        assertEquals(CaptureImport.Ready(kept),
            awaitCapture("photo", saved, active, problem, 1000, { error("wifi") }) { error("import") })
    }

    @Test
    fun terminalProblemAfterStartFinishesWithoutWaitingForAlbumTimeout() = runBlocking {
        val result = withTimeout(1000) {
            awaitCapture("photo", saved, active, problem, 45_000L, { null }) {
                problem.value = ImportProblem(ImportProblem.Kind.WIFI_OFF, setOf("photo"))
            }
        }
        assertEquals(CaptureImport.Failed("WIFI_OFF"), result)
    }

    @Test
    fun retryIgnoresOldAndUnrelatedFailures() = runBlocking {
        problem.value = ImportProblem(ImportProblem.Kind.WIFI_OFF, setOf("photo"))
        val result = async {
            awaitCapture("photo", saved, active, problem, 1500, { null }) { active.value = setOf("photo") }
        }
        yield()
        assertFalse(result.isCompleted)
        problem.value = ImportProblem(ImportProblem.Kind.FAILED, setOf("other"))
        active.value = emptySet()
        yield()
        saved.value = mapOf("photo" to kept)
        assertEquals(CaptureImport.Ready(kept), result.await())
    }
}
