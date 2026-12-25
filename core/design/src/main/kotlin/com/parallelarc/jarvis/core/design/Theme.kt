package com.parallelarc.jarvis.core.design

import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.text.TextStyle

/** The one theme. */
@Composable
fun JarvisTheme(
    colors: JarvisColors = JarvisColors(),
    typography: JarvisTypography = JarvisTypography(),
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalJarvisColors provides colors,
        LocalJarvisTypography provides typography,
    ) {
        MaterialTheme(
            colorScheme = colors.toMaterialScheme(),
            typography = typography.toMaterialTypography(),
        ) {
            // No Surface at the root: without this, ripples take Material's black.
            CompositionLocalProvider(LocalContentColor provides colors.textPrimary, content = content)
        }
    }
}

/** Read the tokens as `Jarvis.colors`, `Jarvis.type` and so on. */
object Jarvis {
    val colors: JarvisColors
        @Composable @ReadOnlyComposable get() = LocalJarvisColors.current

    val type: JarvisTypography
        @Composable @ReadOnlyComposable get() = LocalJarvisTypography.current
}

/** Feeds Jarvis's Obsidian & Electric Cyan tokens to M3 components. */
private fun JarvisColors.toMaterialScheme() = darkColorScheme(
    primary = accent,
    onPrimary = canvas,
    primaryContainer = accentDim,
    onPrimaryContainer = textPrimary,
    inversePrimary = canvas,
    secondary = control,
    onSecondary = textPrimary,
    secondaryContainer = raised,
    onSecondaryContainer = accent,
    tertiary = lightNeutral,
    onTertiary = canvas,
    tertiaryContainer = control,
    onTertiaryContainer = textPrimary,
    background = canvas,
    onBackground = textPrimary,
    surface = surface,
    onSurface = textPrimary,
    surfaceVariant = raised,
    onSurfaceVariant = textSecondary,
    surfaceTint = surface,
    inverseSurface = textPrimary,
    inverseOnSurface = canvas,
    error = signal,
    onError = canvas,
    errorContainer = control,
    onErrorContainer = signal,
    outline = textTertiary,
    outlineVariant = hairline,
    surfaceBright = control,
    surfaceDim = canvas,
    surfaceContainerLowest = canvas,
    surfaceContainerLow = surface,
    surfaceContainer = surface,
    surfaceContainerHigh = raised,
    surfaceContainerHighest = control,
)

private fun JarvisTypography.toMaterialTypography(): Typography {
    val base = Typography()
    return base.copy(
        displayLarge = display.mergedOnto(base.displayLarge),
        displayMedium = display.mergedOnto(base.displayMedium),
        displaySmall = title.mergedOnto(base.displaySmall),
        headlineLarge = title.mergedOnto(base.headlineLarge),
        headlineMedium = title.mergedOnto(base.headlineMedium),
        headlineSmall = heading.mergedOnto(base.headlineSmall),
        titleLarge = title.mergedOnto(base.titleLarge),
        titleMedium = heading.mergedOnto(base.titleMedium),
        titleSmall = heading.mergedOnto(base.titleSmall),
        bodyLarge = body.mergedOnto(base.bodyLarge),
        bodyMedium = body.mergedOnto(base.bodyMedium),
        bodySmall = label.mergedOnto(base.bodySmall),
        labelLarge = label.mergedOnto(base.labelLarge),
        labelMedium = label.mergedOnto(base.labelMedium),
        labelSmall = label.mergedOnto(base.labelSmall),
    )
}

/** Keeps the M3 role's own size and spacing where Jarvis does not override it. */
private fun TextStyle.mergedOnto(role: TextStyle): TextStyle = role.merge(this)
