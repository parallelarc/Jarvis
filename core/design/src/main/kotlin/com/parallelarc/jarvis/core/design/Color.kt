package com.parallelarc.jarvis.core.design

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** Jarvis Obsidian & Electric Cyan palette; [accent] highlights active HUD/AI controls, [signal] marks live recording/alerts. */
@Immutable
data class JarvisColors(
    val canvas: Color = Color(0xFF04060A),
    val surface: Color = Color(0xFF0D121A),
    val raised: Color = Color(0xFF141C27),
    val control: Color = Color(0xFF1F2B3A),
    val hairline: Color = Color(0x2264D2FF),
    val accent: Color = Color(0xFF29D8FF),
    val accentDim: Color = Color(0x2629D8FF),
    val textPrimary: Color = Color(0xFFF3F8FF),
    val textSecondary: Color = Color(0xFF8FA3BA),
    val textTertiary: Color = Color(0xFF64778F),
    val signal: Color = Color(0xFFFF5F40),
    // 3D glasses stage lighting: Jarvis arc-cyan key light, ice-white fill, and deep cobalt rim.
    val lightWarm: Color = Color(0xFF38E2FF),
    val lightNeutral: Color = Color(0xFFD8F4FF),
    val lightCold: Color = Color(0xFF5B8CFF),
)

val LocalJarvisColors = staticCompositionLocalOf { JarvisColors() }
