package com.parallelarc.jarvis.stage

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import com.parallelarc.jarvis.core.design.Jarvis
import kotlin.math.abs
import kotlinx.coroutines.launch

/** A sideways drag turns the pair and it springs back. */
@Composable
private fun Modifier.turnsThePair(yaw: Animatable<Float, *>, onDetent: () -> Unit): Modifier {
    val scope = rememberCoroutineScope()
    val detent = rememberUpdatedState(onDetent)
    return pointerInput(yaw) {
        var lastDetent = 0
        val back = spring<Float>(dampingRatio = 0.62f, stiffness = Spring.StiffnessLow)
        fun settle() {
            scope.launch { yaw.animateTo(0f, back) }
        }
        detectHorizontalDragGestures(
            onDragStart = {
                lastDetent = (yaw.value / DETENT_DEGREES).toInt()
            },
            onDragEnd = { settle() },
            onDragCancel = { settle() },
        ) { change, dx ->
            change.consume()
            // It resists more the further it turns.
            val angle = yaw.value
            val next = (angle + dx * DEGREES_PER_PX * (1f - (abs(angle) / MAX_YAW).coerceIn(0f, 0.9f))).coerceIn(-MAX_YAW, MAX_YAW)
            scope.launch { yaw.snapTo(next) }
            val d = (next / DETENT_DEGREES).toInt()
            if (d != lastDetent) {
                lastDetent = d
                detent.value()
            }
        }
    }
}

/** The stage folds with the profile list. Only this screen owns the tilt listener and the render loop. */
@Composable
internal fun ProfileStage(
    mood: Mood,
    closed: Boolean,
    picture: ImageBitmap?,
    height: Dp,
    foldedShift: Float,
    fold: () -> Float,
    onDetent: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val stage = LocalStage.current
    val yaw = remember { Animatable(0f) }
    AnimateLight(stage.light, lookOf(mood, Jarvis.colors))
    Box(modifier.clipToBounds().turnsThePair(yaw, onDetent)) {
        Box(
            Modifier
                .fillMaxWidth()
                .wrapContentHeight(Alignment.Top, unbounded = true)
                .height(height)
                .graphicsLayer {
                    val progress = fold()
                    scaleX = 1f - (1f - FOLDED_SCALE) * progress
                    scaleY = scaleX
                    translationY = progress * foldedShift
                },
        ) {
            LightPool(stage.light, Offset(0.5f, POOL_Y), Size(0.21f, 0.058f), Size(0.17f, 0.02f), Modifier.fillMaxSize())
            if (picture != null) {
                PairPicture(picture, Modifier.fillMaxSize())
            } else {
                Hinge(closed, stage.pose, arrival = stage.intro::awaitLetGo)
                GlassesStage(liveliness(mood), yaw, Modifier.fillMaxSize())
            }
        }
    }
}

/** Meta's picture of the pair, front on where the model would stand. */
@Composable
private fun PairPicture(picture: ImageBitmap, modifier: Modifier) {
    Box(modifier) {
        Image(
            picture, null,
            Modifier
                .align(BiasAlignment(0f, PICTURE_Y))
                .fillMaxWidth(PICTURE_WIDTH)
                // Its own shape, so it fills the width rather than drawing at its pixel size.
                .aspectRatio(picture.width.toFloat() / picture.height),
            contentScale = ContentScale.Fit,
        )
    }
}

/** The app's one settling curve: screens, pages and pills. */
internal val SETTLE_EASE = CubicBezierEasing(0.2f, 0f, 0f, 1f)
private const val FOLDED_SCALE = 0.75f
private const val PICTURE_WIDTH = 0.56f
private const val PICTURE_Y = 0.1f
private const val DEGREES_PER_PX = 0.32f
private const val MAX_YAW = 160f
private const val DETENT_DEGREES = 30f
