package com.bibin.visioneye.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

// =============================================================================
// Phase 1.1B Accessible High-Contrast Design Tokens
// =============================================================================

val PaletteObsidianBackground = Color(0xFF090D12)
val PaletteSlateSurface = Color(0xFF1C2530)
val PaletteSlateElevated = Color(0xFF24303E)
val PalettePureWhite = Color(0xFFFFFFFF)
val PaletteSupportingSlate = Color(0xFFBBC5D0)
val PaletteAmberPrimary = Color(0xFFFFD54F)
val PaletteEmergencyButtonBg = Color(0xFF991B1B)
val PaletteEmergencyAccent = Color(0xFFEF4444)
val PaletteEmergencySurfaceDark = Color(0xFF261215)
val PaletteSuccessGreen = Color(0xFF4ADE80)
val PaletteSuccessSurfaceDark = Color(0xFF11291B)
val PaletteBorderSlate = Color(0xFF64748B)
val PaletteDividerSlate = Color(0xFF334155)

// Prepared Light High-Contrast Palette Tokens
val PaletteLightBackground = Color(0xFFFFFFFF)
val PaletteLightSurface = Color(0xFFF1F5F9)
val PaletteLightElevated = Color(0xFFE2E8F0)
val PaletteLightPrimaryText = Color(0xFF090D12)
val PaletteLightSupportingText = Color(0xFF334155)
val PaletteLightPrimaryAction = Color(0xFFFFD54F)
val PaletteLightEmergencySurface = Color(0xFFFEE2E2)
val PaletteLightEmergencyAccent = Color(0xFF991B1B)
val PaletteLightSuccessSurface = Color(0xFFDCFCE7)
val PaletteLightSuccessAccent = Color(0xFF166534)
val PaletteLightBorder = Color(0xFF475569)
val PaletteLightDivider = Color(0xFFCBD5E1)

/**
 * Theme-aware high-contrast color palette contract prepared for dark (default)
 * and future light high-contrast theme modes.
 */
@Immutable
data class VisionEyeColors(
    val isDark: Boolean,
    val background: Color,
    val surface: Color,
    val surfaceElevated: Color,
    val primaryText: Color,
    val supportingText: Color,
    val primaryAction: Color,
    val onPrimaryAction: Color,
    val emergencyContainer: Color,
    val onEmergencyContainer: Color,
    val emergencyAccent: Color,
    val emergencySurface: Color,
    val onEmergencyAccent: Color,
    val onEmergencySurfaceText: Color,
    val successAccent: Color,
    val successSurface: Color,
    val onSuccessAccent: Color,
    val border: Color,
    val activeBorder: Color,
    val divider: Color,
    val infoAccent: Color
)

val VisionEyeDarkColors = VisionEyeColors(
    isDark = true,
    background = PaletteObsidianBackground,
    surface = PaletteSlateSurface,
    surfaceElevated = PaletteSlateElevated,
    primaryText = PalettePureWhite,
    supportingText = PaletteSupportingSlate,
    primaryAction = PaletteAmberPrimary,
    onPrimaryAction = PaletteObsidianBackground,
    emergencyContainer = PaletteEmergencyButtonBg,
    onEmergencyContainer = PalettePureWhite,
    emergencyAccent = PaletteEmergencyAccent,
    emergencySurface = PaletteEmergencySurfaceDark,
    onEmergencyAccent = PaletteObsidianBackground,
    onEmergencySurfaceText = PalettePureWhite,
    successAccent = PaletteSuccessGreen,
    successSurface = PaletteSuccessSurfaceDark,
    onSuccessAccent = PaletteObsidianBackground,
    border = PaletteBorderSlate,
    activeBorder = PaletteAmberPrimary,
    divider = PaletteDividerSlate,
    infoAccent = PaletteAmberPrimary
)

val VisionEyeLightColors = VisionEyeColors(
    isDark = false,
    background = PaletteLightBackground,
    surface = PaletteLightSurface,
    surfaceElevated = PaletteLightElevated,
    primaryText = PaletteLightPrimaryText,
    supportingText = PaletteLightSupportingText,
    primaryAction = PaletteLightPrimaryAction,
    onPrimaryAction = PaletteLightPrimaryText,
    emergencyContainer = PaletteLightEmergencyAccent,
    onEmergencyContainer = PalettePureWhite,
    emergencyAccent = PaletteLightEmergencyAccent,
    emergencySurface = PaletteLightEmergencySurface,
    onEmergencyAccent = PalettePureWhite,
    onEmergencySurfaceText = PaletteLightPrimaryText,
    successAccent = PaletteLightSuccessAccent,
    successSurface = PaletteLightSuccessSurface,
    onSuccessAccent = PalettePureWhite,
    border = PaletteLightBorder,
    activeBorder = PaletteLightPrimaryText,
    divider = PaletteLightDivider,
    infoAccent = PaletteLightPrimaryText
)

/**
 * WCAG 2.1 relative luminance and contrast calculation utilities.
 */
object WcagContrast {
    fun relativeLuminance(color: Color): Double {
        fun linearize(channel: Float): Double {
            val c = channel.toDouble()
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)
    }

    fun contrastRatio(foreground: Color, background: Color): Double {
        val l1 = relativeLuminance(foreground)
        val l2 = relativeLuminance(background)
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }
}

// =============================================================================
// Legacy Color Aliases (Preserved for Slice B & C migration)
// =============================================================================

val HighContrastBlack = PaletteObsidianBackground
val HighContrastSurface = PaletteSlateSurface
val HighContrastCard = PaletteSlateSurface
val HighContrastBorder = PaletteBorderSlate

val HighContrastYellow = PaletteAmberPrimary
val HighContrastCyan = Color(0xFF00E5FF)
val HighContrastWhite = PalettePureWhite
val HighContrastTextMuted = PaletteSupportingSlate

val EmergencyRed = PaletteEmergencyAccent
val EmergencyRedLight = PaletteEmergencyAccent

val NavigateBlue = PaletteAmberPrimary
val ReadGreen = PaletteSuccessGreen
val CurrencyGold = PaletteAmberPrimary
val PeoplePurple = PaletteAmberPrimary
val NavigationTeal = PaletteAmberPrimary
