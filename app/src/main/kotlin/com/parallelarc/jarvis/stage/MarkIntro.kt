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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.parallelarc.jarvis.core.design.Jarvis
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Jarvis Arc-HUD launch mark: lights the HUD ring & 'J' prism in electric cyan, then lifts into the 3D glasses stage. */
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
    val dark = Jarvis.colors.raised
    val cyan = Jarvis.colors.accent
    val deepBlue = Jarvis.colors.lightCold
    Canvas(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } } },
    ) {
        val going = SETTLE_EASE.transform(intro.gone.value)
        drawRect(canvas, alpha = 1f - intro.gone.value)
        val centre = Offset(size.width / 2f, lerp(size.height / 2f, stage.onWindow(0.5f, 0.5f, size.width).y, going))
        // 108-unit adaptive grid scaled to 288 dp at launch
        val unit = SPLASH_GRID_DP.toPx() / 108f * (1f - 0.18f * going)
        fun gx(x: Float) = centre.x + (x - 54f) * unit
        fun gy(y: Float) = centre.y + (y - 54f) * unit

        val ringRect = Rect(gx(26f), gy(26f), gx(82f), gy(82f))
        val ringStroke = Stroke(width = 2.4f * unit, cap = StrokeCap.Round)
        val ringPath = Path().apply {
            addArc(ringRect, -90f, 70f)
            addArc(ringRect, 18f, 72f)
            addArc(ringRect, 134f, 66f)
        }
        val jPath = Path().apply {
            moveTo(gx(45f), gy(35f))
            lineTo(gx(66f), gy(35f))
            lineTo(gx(66f), gy(41f))
            lineTo(gx(61f), gy(41f))
            lineTo(gx(61f), gy(60f))
            cubicTo(gx(61f), gy(68.8f), gx(54.8f), gy(74.5f), gx(46.2f), gy(74.5f))
            cubicTo(gx(40.4f), gy(74.5f), gx(36.2f), gy(71.6f), gx(34.2f), gy(66.8f))
            lineTo(gx(39.8f), gy(63.8f))
            cubicTo(gx(41.1f), gy(66.8f), gx(43.3f), gy(68.3f), gx(46.3f), gy(68.3f))
            cubicTo(gx(51.2f), gy(68.3f), gx(54.4f), gy(65.2f), gx(54.4f), gy(59.8f))
            lineTo(gx(54.4f), gy(41f))
            lineTo(gx(45f), gy(41f))
            close()
            addOval(Rect(gx(36.7f), gy(44.7f), gx(44.3f), gy(52.3f)))
        }

        val alpha = 1f - going
        drawPath(ringPath, dark, alpha = alpha, style = ringStroke)
        drawPath(jPath, dark, alpha = alpha)

        val top = gy(24f)
        val tip = gy(84f)
        clipRect(bottom = top + (tip - top) * intro.lit.value) {
            drawPath(ringPath, cyan.copy(alpha = 0.55f * alpha), style = ringStroke)
            drawPath(
                jPath,
                Brush.verticalGradient(listOf(Color(0xFFF5FCFF), cyan, deepBlue), startY = gy(34f), endY = gy(76f)),
                alpha = alpha,
            )
        }
    }
}

private val SPLASH_GRID_DP = 288.dp
private val BEAM = CubicBezierEasing(0.42f, 0f, 0.22f, 1f)
private const val DARK_MS = 80L
private const val LIGHT_MS = 760
private const val HOLD_MS = 180L
private const val LET_GO_MS = 540
