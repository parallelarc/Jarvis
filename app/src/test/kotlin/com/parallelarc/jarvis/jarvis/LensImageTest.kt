@file:OptIn(KitInternal::class)

package com.parallelarc.jarvis.jarvis

import com.macedonga.visor.kit.KitException
import com.macedonga.visor.kit.protocol.ErrorCode
import com.macedonga.visor.kit.protocol.KitInternal
import com.parallelarc.jarvis.core.identity.token.TokenError
import com.parallelarc.jarvis.dat.ToolkitProgress
import com.parallelarc.jarvis.dat.ToolkitStep
import com.parallelarc.jarvis.dat.runToolkitSetup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LensImageTest {
    private val progress = MutableStateFlow<ToolkitProgress>(ToolkitProgress.Running(ToolkitStep.APP))

    private fun failure(error: Exception): JSONObject = runBlocking {
        val replies = mutableListOf<JSONObject>()
        imageRequest({ replies += it }) {
            runToolkitSetup(progress, { "local message" }) { throw error }
        }
        replies.single()
    }

    @Test fun setupFailuresCanBeRetriedWithoutLeakingStoreErrors() = runBlocking {
        val result = failure(TokenError("private"))
        assertFalse(result.getBoolean("submitted"))
        assertTrue(result.isNull("displayed"))
        assertEquals("DISPLAY_LOGIN_REQUIRED", result.getString("error"))
        assertEquals(ToolkitProgress.Failed(ToolkitStep.APP, "local message", "setup_login"), progress.value)
        assertEquals("DISPLAY_SETUP_NETWORK", failure(TokenError("private", unreachable = true)).getString("error"))
        assertEquals("DISPLAY_SETUP_FAILED", failure(IllegalStateException("private")).getString("error"))
        runToolkitSetup(progress, { "" }) { Unit }
        assertEquals(ToolkitProgress.Ready, progress.value)
    }

    @Test fun dismissalAndConfirmationTimeoutDoNotLeaveSetupRunning() {
        progress.value = ToolkitProgress.Asking("app")
        assertEquals("IMAGE_CANCELLED", failure(CancellationException()).getString("error"))
        assertEquals(ToolkitProgress.Idle, progress.value)
        for ((reason, code) in listOf("setup_declined" to "DISPLAY_SETUP_DECLINED", "setup_timeout" to "DISPLAY_CONFIRMATION_TIMEOUT")) {
            progress.value = ToolkitProgress.Asking("app")
            assertEquals(code, failure(KitException(ErrorCode.REFUSED, "", reason = reason)).getString("error"))
            assertEquals(ToolkitProgress.Idle, progress.value)
        }
    }

    @Test fun dismissalAfterSubmissionDoesNotOverwriteOrDuplicateReceipt() = runBlocking {
        val replies = mutableListOf<JSONObject>()
        imageRequest({ replies += it }) { submitted ->
            submitted()
            throw CancellationException()
        }
        assertTrue(replies.single().getBoolean("submitted"))
        assertTrue(replies.single().isNull("displayed"))
    }
}
