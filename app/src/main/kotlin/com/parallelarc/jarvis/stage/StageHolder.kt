package com.parallelarc.jarvis.stage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf

/** Shared UI state only. The native renderer lives in the profile screen. */
class StageHolder(markAtLaunch: Boolean) {
    val intro = MarkIntro(armed = markAtLaunch)
    val light = LightFrame()
    val pose by lazy { GlassesPose() }
    var mood = Mood.ABSENT
}

val LocalStage = staticCompositionLocalOf<StageHolder> { error("no stage above this screen") }

@Composable
fun rememberStageHolder(markAtLaunch: Boolean): StageHolder = remember { StageHolder(markAtLaunch) }
