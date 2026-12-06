package com.bibin.visioneye.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.dp

/**
 * Spacing and touch-target design tokens enforced across all VisionEye UI components.
 */
object VisionEyeTokens {
    val MinTouchTarget = 48.dp
    val SecondaryTouchTarget = 56.dp
    val PrimaryTouchTarget = 72.dp
    val EmergencyTouchTarget = 76.dp
    val ScreenHorizontalPadding = 16.dp
    val ScreenVerticalPadding = 12.dp
    val SectionSpacing = 20.dp
    val ItemSpacing = 12.dp
    val CardPaddingHorizontal = 16.dp
    val CardPaddingVertical = 14.dp
    val CardCornerRadius = 14.dp
    val BorderWidthStandard = 1.5.dp
    val BorderWidthEmphasis = 2.5.dp
}

val LocalVisionEyeColors = staticCompositionLocalOf { VisionEyeDarkColors }

private fun VisionEyeColors.toMaterialColorScheme() = if (isDark) {
    darkColorScheme(
        primary = primaryAction,
        onPrimary = onPrimaryAction,
        secondary = successAccent,
        onSecondary = onSuccessAccent,
        background = background,
        onBackground = primaryText,
        surface = surface,
        onSurface = primaryText,
        surfaceVariant = surfaceElevated,
        onSurfaceVariant = supportingText,
        outline = border,
        error = emergencyAccent,
        onError = onEmergencyAccent
    )
} else {
    lightColorScheme(
        primary = primaryAction,
        onPrimary = onPrimaryAction,
        secondary = successAccent,
        onSecondary = onSuccessAccent,
        background = background,
        onBackground = primaryText,
        surface = surface,
        onSurface = primaryText,
        surfaceVariant = surfaceElevated,
        onSurfaceVariant = supportingText,
        outline = border,
        error = emergencyAccent,
        onError = onEmergencyAccent
    )
}

object VisionEyeTheme {
    val colors: VisionEyeColors
        @Composable
        @ReadOnlyComposable
        get() = LocalVisionEyeColors.current
}

/**
 * Root theme providing WCAG-validated dark (default) and prepared light high-contrast schemes.
 */
@Composable
fun VisionEyeTheme(
    useHighContrastLight: Boolean = false,
    content: @Composable () -> Unit
) {
    val palette = if (useHighContrastLight) VisionEyeLightColors else VisionEyeDarkColors
    CompositionLocalProvider(LocalVisionEyeColors provides palette) {
        MaterialTheme(
            colorScheme = palette.toMaterialColorScheme(),
            typography = Typography,
            content = content
        )
    }
}
