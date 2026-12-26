package com.parallelarc.jarvis.jarvis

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
