package com.parallelarc.jarvis.stage

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.core.design.Jarvis
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Lights the lens waveform, then fades into the app. */
@Stable
class MarkIntro(armed: Boolean) {
    private var armed by mutableStateOf(armed)
    internal val lit = Animatable(if (armed) 0f else 1f)
    internal val gone = Animatable(if (armed) 0f else 1f)

    val holding: Boolean get() = armed || gone.value == 0f
    val showing: Boolean get() = armed || gone.value < 1f

    fun arm() {
        armed = true
    }

    suspend fun play(onLit: () -> Unit = {}) {
        try {
            lit.snapTo(0f)
            gone.snapTo(0f)
            armed = false
            delay(DARK_MS)
            lit.animateTo(1f, tween(LIGHT_MS, easing = BEAM))
            onLit()
            delay(HOLD_MS)
            gone.animateTo(1f, tween(LET_GO_MS, easing = SETTLE_EASE))
        } finally {
            armed = false
            if (gone.value < 1f) {
                withContext(NonCancellable) {
                    lit.snapTo(1f)
                    gone.snapTo(1f)
                }
            }
        }
    }

    suspend fun awaitLetGo() {
        snapshotFlow { holding }.first { !it }
    }
}

/** Draws [stage]'s [MarkIntro] matching `splash_icon.xml` on the 108 grid (system splash renders 108 dp at 288 dp). */
@Composable
fun MarkOverlay(stage: StageHolder) {
    val intro = stage.intro
    val showing by remember { derivedStateOf { intro.showing } }
    if (!showing) return
    val canvas = Jarvis.colors.canvas
    val unlit = painterResource(R.drawable.splash_icon)
    val lit = painterResource(R.drawable.ic_launcher_foreground)
    Canvas(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } } },
    ) {
        val going = SETTLE_EASE.transform(intro.gone.value)
        drawRect(canvas, alpha = 1f - intro.gone.value)
        val side = SPLASH_GRID_DP.toPx() * (1f - 0.18f * going)
        val bounds = Size(side, side)
        val alpha = 1f - going
        translate(center.x - side / 2, center.y - side / 2) {
            with(unlit) { draw(bounds, alpha) }
            // Sweep only the visible part of the adaptive icon, from 24 to 84 on its 108-unit grid.
            clipRect(right = side, bottom = side * (24f + 60f * intro.lit.value) / 108f) {
                with(lit) { draw(bounds, alpha) }
            }
        }
    }
}

private val SPLASH_GRID_DP = 288.dp
private val BEAM = CubicBezierEasing(0.42f, 0f, 0.22f, 1f)
private const val DARK_MS = 80L
private const val LIGHT_MS = 760
private const val HOLD_MS = 180L
private const val LET_GO_MS = 540
