package com.bibin.visioneye.ui

import androidx.compose.ui.unit.dp
import com.bibin.visioneye.core.mode.DefaultModeManager
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.ui.screens.HomeFeatureCatalog
import com.bibin.visioneye.ui.theme.PaletteObsidianBackground
import com.bibin.visioneye.ui.theme.PalettePureWhite
import com.bibin.visioneye.ui.theme.VisionEyeDarkColors
import com.bibin.visioneye.ui.theme.VisionEyeLightColors
import com.bibin.visioneye.ui.theme.VisionEyeTokens
import com.bibin.visioneye.ui.theme.WcagContrast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM verification of VisionEye's Phase 1.1B-1 accessible design system tokens,
 * WCAG 2.1 color contrast ratios, touch-target constants, and home feature mapping.
 */
class DesignSystemContrastTest {

    @Test
    fun darkPaletteTextCombinationsMeetWcagContrastThresholds() {
        val c = VisionEyeDarkColors

        // Primary & supporting text on background and surfaces
        assertTrue(WcagContrast.contrastRatio(c.primaryText, c.background) >= 15.0)
        assertTrue(WcagContrast.contrastRatio(c.primaryText, c.surface) >= 12.0)
        assertTrue(WcagContrast.contrastRatio(c.primaryText, c.surfaceElevated) >= 10.0)
        assertTrue(WcagContrast.contrastRatio(c.supportingText, c.background) >= 7.0)
        assertTrue(WcagContrast.contrastRatio(c.supportingText, c.surface) >= 7.0)

        // Yellow primary action button uses dark text (#0B0F14 on #FFD54F)
        assertTrue(WcagContrast.contrastRatio(c.onPrimaryAction, c.primaryAction) >= 12.0)
        assertTrue(WcagContrast.contrastRatio(c.primaryAction, c.background) >= 10.0)
        assertTrue(WcagContrast.contrastRatio(c.primaryAction, c.surface) >= 8.0)

        // Emergency button background (#991B1B) with white foreground meets AAA (> 7.0:1);
        // bright #EF4444 accent is restricted to dark-surface accents/borders and dark-text badges.
        assertTrue(WcagContrast.contrastRatio(c.onEmergencyContainer, c.emergencyContainer) >= 7.0)
        assertTrue(WcagContrast.contrastRatio(PalettePureWhite, c.emergencyAccent) < 4.5)
        assertTrue(WcagContrast.contrastRatio(c.onEmergencyAccent, c.emergencyAccent) >= 4.5)
        assertTrue(WcagContrast.contrastRatio(c.onEmergencySurfaceText, c.emergencySurface) >= 12.0)
        assertTrue(WcagContrast.contrastRatio(c.emergencyAccent, c.emergencySurface) >= 4.5)

        // Success accent uses dark foreground, never white foreground
        assertTrue(WcagContrast.contrastRatio(c.onSuccessAccent, c.successAccent) >= 7.0)
        assertTrue(WcagContrast.contrastRatio(c.successAccent, c.background) >= 7.0)
        assertTrue(WcagContrast.contrastRatio(c.successAccent, c.surface) >= 7.0)

        // Non-text UI borders meet >= 3.0:1 against background and surface
        assertTrue(WcagContrast.contrastRatio(c.border, c.background) >= 3.0)
        assertTrue(WcagContrast.contrastRatio(c.border, c.surface) >= 3.0)
        assertEquals(PaletteObsidianBackground, c.onPrimaryAction)
    }

    @Test
    fun preparedLightPaletteTextCombinationsMeetWcagContrastThresholds() {
        val c = VisionEyeLightColors

        assertTrue(WcagContrast.contrastRatio(c.primaryText, c.background) >= 15.0)
        assertTrue(WcagContrast.contrastRatio(c.primaryText, c.surface) >= 12.0)
        assertTrue(WcagContrast.contrastRatio(c.supportingText, c.background) >= 7.0)
        assertTrue(WcagContrast.contrastRatio(c.supportingText, c.surface) >= 7.0)
        assertTrue(WcagContrast.contrastRatio(c.onPrimaryAction, c.primaryAction) >= 12.0)
        assertTrue(WcagContrast.contrastRatio(c.onEmergencyContainer, c.emergencyContainer) >= 7.0)
        assertTrue(WcagContrast.contrastRatio(c.onEmergencyAccent, c.emergencyAccent) >= 4.5)
        assertTrue(WcagContrast.contrastRatio(c.onEmergencySurfaceText, c.emergencySurface) >= 10.0)
        assertTrue(WcagContrast.contrastRatio(c.onSuccessAccent, c.successAccent) >= 4.5)
        assertTrue(WcagContrast.contrastRatio(c.border, c.surface) >= 4.5)
    }

    @Test
    fun touchTargetsRespectAccessibilityMinimums() {
        assertTrue(VisionEyeTokens.MinTouchTarget >= 48.dp)
        assertTrue(VisionEyeTokens.SecondaryTouchTarget >= 48.dp)
        assertTrue(VisionEyeTokens.PrimaryTouchTarget >= 64.dp)
        assertTrue(VisionEyeTokens.EmergencyTouchTarget >= 64.dp)
    }

    @Test
    fun homeFeatureCatalogMapsAllModesAndPreservesNavigateVsNavigationDistinction() {
        val allHomeSpecs = HomeFeatureCatalog.assistanceModes + HomeFeatureCatalog.emergencyFeature
        assertEquals(VisionMode.entries.size, allHomeSpecs.size)
        assertEquals(VisionMode.entries.toSet(), allHomeSpecs.map { it.mode }.toSet())

        val obstacle = HomeFeatureCatalog.assistanceModes.first { it.mode == VisionMode.NAVIGATE }
        val gps = HomeFeatureCatalog.assistanceModes.first { it.mode == VisionMode.NAVIGATION }
        assertEquals("Obstacle Detection", obstacle.title)
        assertEquals("GPS Navigation", gps.title)
        assertNotEquals(obstacle.title, gps.title)
        assertTrue(obstacle.mode.requiresCamera)
        assertTrue(gps.mode.requiresLocation)
        assertTrue(!gps.mode.requiresCamera)

        allHomeSpecs.forEach { spec ->
            assertTrue(spec.title.isNotBlank())
            assertTrue(spec.description.isNotBlank())
            assertTrue(spec.accessibilityLabel.isNotBlank())
        }
    }

    @Test
    fun modeManagerDefaultAndEmergencyNavigationPreserveExistingBehavior() {
        val manager = DefaultModeManager()
        assertEquals(VisionMode.NAVIGATE, manager.getMode())
        assertTrue(manager.setMode(VisionMode.SOS))
        assertEquals(VisionMode.SOS, manager.getMode())
        assertTrue(manager.setMode(VisionMode.NAVIGATION))
        assertEquals(VisionMode.NAVIGATION, manager.getMode())
    }
}
