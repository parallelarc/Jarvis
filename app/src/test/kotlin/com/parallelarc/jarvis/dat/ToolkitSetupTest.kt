@file:OptIn(KitInternal::class)

package com.parallelarc.jarvis.dat

import com.macedonga.visor.kit.KitException
import com.macedonga.visor.kit.protocol.ErrorCode
import com.macedonga.visor.kit.protocol.KitInternal
import com.parallelarc.jarvis.core.identity.token.TokenError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ToolkitSetupTest {
    private val progress = MutableStateFlow<ToolkitProgress>(ToolkitProgress.Running(ToolkitStep.APP))

    private suspend fun failure(error: Exception) = runCatching {
        runToolkitSetup(progress, { "local message" }) { throw error }
    }.exceptionOrNull()

    @Test fun setupFailuresCanBeRetriedWithoutLeakingStoreErrors() = runBlocking {
        assertEquals("setup_login", (failure(TokenError("private")) as KitException).reason)
        assertEquals(ToolkitProgress.Failed(ToolkitStep.APP, "local message", "setup_login"), progress.value)
        assertEquals("setup_network", (failure(TokenError("private", unreachable = true)) as KitException).reason)
        assertEquals("setup_failed", (failure(IllegalStateException("private")) as KitException).reason)
        runToolkitSetup(progress, { "" }) { Unit }
        assertEquals(ToolkitProgress.Ready, progress.value)
    }

    @Test fun dismissalAndConfirmationTimeoutDoNotLeaveSetupRunning() = runBlocking {
        for (error in listOf(CancellationException(),
            KitException(ErrorCode.REFUSED, "", reason = "setup_declined"),
            KitException(ErrorCode.REFUSED, "", reason = "setup_timeout"),
        )) {
            progress.value = ToolkitProgress.Asking("app")
            assertEquals(error, failure(error))
            assertEquals(ToolkitProgress.Idle, progress.value)
        }
    }
}
