package com.parallelarc.jarvis.stage

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.parallelarc.jarvis.settings.BAR
import com.parallelarc.jarvis.settings.TopBar

/** A scrolling guided page. Each step keeps its controls until the next one fades in. */
@Composable
fun <S> StoryPage(
    title: String,
    step: S,
    key: (S) -> Any? = { it },
    content: @Composable ColumnScope.(S) -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        AnimatedContent(
            targetState = step,
            contentKey = key,
            // Nothing slides, and the size stays put.
            transitionSpec = { (fadeIn(tween(380, delayMillis = 90)) togetherWith fadeOut(tween(260))) using null },
            label = "step",
        ) { shown ->
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(top = top + BAR + 24.dp, bottom = bottom + 20.dp).padding(horizontal = 24.dp),
            ) { content(shown) }
        }
        TopBar(title)
    }
}
