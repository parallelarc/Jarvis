@file:OptIn(KitInternal::class)

package com.parallelarc.jarvis.dat

import com.macedonga.visor.kit.KitException
import com.macedonga.visor.kit.protocol.ErrorCode
import com.macedonga.visor.kit.protocol.KitInternal
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.core.identity.token.TokenError
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow

/** Only expose actionable categories. Store errors can include URLs or account details. */
private enum class SetupIssue(val text: Int) {
    LOGIN(R.string.toolkit_login_required),
    NETWORK(R.string.toolkit_check_network),
    UNAVAILABLE(R.string.toolkit_unavailable),
    FAILED(R.string.toolkit_retry),
}

internal suspend fun <T> runToolkitSetup(
    progress: MutableStateFlow<ToolkitProgress>,
    description: (Int) -> String,
    setup: suspend () -> T,
): T {
    try {
        return setup().also { progress.value = ToolkitProgress.Ready }
    } catch (e: CancellationException) {
        progress.value = ToolkitProgress.Idle
        throw e
    } catch (e: Exception) {
        if (e is KitException && e.reason in setOf("setup_declined", "setup_timeout")) {
            progress.value = ToolkitProgress.Idle
            throw e
        }
        val step = (progress.value as? ToolkitProgress.Running)?.step
        val issue = when (e) {
            is TokenError -> if (e.unreachable) SetupIssue.NETWORK else SetupIssue.LOGIN
            is IOException -> if (step == ToolkitStep.APP) SetupIssue.NETWORK else SetupIssue.FAILED
            is KitException -> if (e.reason == "no_toolkit_app") SetupIssue.UNAVAILABLE else SetupIssue.FAILED
            else -> SetupIssue.FAILED
        }
        val message = description(issue.text)
        val reason = "setup_" + issue.name.lowercase()
        progress.value = ToolkitProgress.Failed(step, message, reason)
        throw KitException(ErrorCode.FAILED, message, reason = reason)
    }
}
