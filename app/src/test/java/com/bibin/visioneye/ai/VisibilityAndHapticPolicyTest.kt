package com.bibin.visioneye.ai

import com.bibin.visioneye.ui.accessibility.AssistiveHapticTracker
import com.bibin.visioneye.ui.accessibility.HapticEventType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic unit tests for OD-4B pure-Kotlin visibility assessment and restrained haptic policy.
 */
class VisibilityAndHapticPolicyTest {

    @Test
    fun visibilityAssessor_usesHysteresisPersistenceAndCooldown() {
        val config = VisibilityConfig(
            lowLuminanceEnterThreshold = 38f,
            lowLuminanceExitThreshold = 52f,
            lowContrastStdDevThreshold = 14f,
            enterPersistenceFrames = 3,
            exitPersistenceFrames = 2,
            warningCooldownMs = 10_000L
        )
        val assessor = VisibilityAssessor(config)

        // Single transient dark frame must not trigger limited warning
        val f1 = assessor.assessStats(meanLuma = 20f, stdDev = 8f, sampleCount = 256, timestampMs = 1000L)
        assertFalse(f1.shouldSpeakLimitedWarning)
        assertEquals(VisibilityStatus.UNKNOWN, f1.diagnostics.status)

        // Persist across enterPersistenceFrames (3 frames)
        val f2 = assessor.assessStats(meanLuma = 20f, stdDev = 8f, sampleCount = 256, timestampMs = 1200L)
        assertFalse(f2.shouldSpeakLimitedWarning)

        val f3 = assessor.assessStats(meanLuma = 22f, stdDev = 9f, sampleCount = 256, timestampMs = 1400L)
        assertTrue(f3.shouldSpeakLimitedWarning)
        assertEquals(VisibilityStatus.LIMITED, f3.diagnostics.status)
        assertEquals(VisibilityAssessor.LIMITED_VISIBILITY_WARNING, f3.warningMessage)

        // Subsequent dark frames stay LIMITED without spamming speech
        val f4 = assessor.assessStats(meanLuma = 18f, stdDev = 7f, sampleCount = 256, timestampMs = 2000L)
        assertFalse(f4.shouldSpeakLimitedWarning)
        assertEquals(VisibilityStatus.LIMITED, f4.diagnostics.status)

        // Intermediate brightness within hysteresis band (45f in [38..52]) keeps LIMITED
        val f5 = assessor.assessStats(meanLuma = 45f, stdDev = 20f, sampleCount = 256, timestampMs = 2200L)
        assertEquals(VisibilityStatus.LIMITED, f5.diagnostics.status)

        // Exit hysteresis requires exitPersistenceFrames (2 bright frames >= 52f)
        val b1 = assessor.assessStats(meanLuma = 85f, stdDev = 25f, sampleCount = 256, timestampMs = 3000L)
        assertEquals(VisibilityStatus.LIMITED, b1.diagnostics.status)
        val b2 = assessor.assessStats(meanLuma = 90f, stdDev = 25f, sampleCount = 256, timestampMs = 3200L)
        assertEquals(VisibilityStatus.ADEQUATE, b2.diagnostics.status)
        assertFalse(b2.diagnostics.warningActive)

        // Darkening again before warningCooldownMs updates state silently without warning flood
        assessor.assessStats(meanLuma = 15f, stdDev = 5f, sampleCount = 256, timestampMs = 4000L)
        assessor.assessStats(meanLuma = 15f, stdDev = 5f, sampleCount = 256, timestampMs = 4200L)
        val cooled = assessor.assessStats(meanLuma = 15f, stdDev = 5f, sampleCount = 256, timestampMs = 4400L)
        assertEquals(VisibilityStatus.LIMITED, cooled.diagnostics.status)
        assertFalse("Cooldown blocks repeated spoken lighting warning", cooled.shouldSpeakLimitedWarning)
    }

    @Test
    fun visibilityAssessor_resetClearsWarningAndState() {
        val assessor = VisibilityAssessor(VisibilityConfig(enterPersistenceFrames = 1))
        assessor.assessStats(meanLuma = 10f, stdDev = 4f, sampleCount = 64, timestampMs = 1000L)
        assessor.reset()
        val postReset = assessor.assessStats(meanLuma = 120f, stdDev = 30f, sampleCount = 64, timestampMs = 2000L)
        assertEquals(VisibilityStatus.UNKNOWN, postReset.diagnostics.status)
        assertFalse(postReset.diagnostics.warningActive)
    }

    @Test
    fun hapticTracker_respectsPreferencesSystemStateCooldownAndErrorDedup() {
        var nowMs = 1000L
        val tracker = AssistiveHapticTracker(minIntervalMs = 350L, clockMs = { nowMs })

        // Disabled user preference or system haptic blocks feedback
        assertFalse(tracker.shouldTriggerVoiceActivation(hapticPreferenceEnabled = false, systemHapticAvailable = true))
        assertFalse(tracker.shouldTriggerVoiceActivation(hapticPreferenceEnabled = true, systemHapticAvailable = false))
        assertNull(tracker.latestHapticEvent)

        // Valid activation triggers once
        assertTrue(tracker.shouldTriggerVoiceActivation(hapticPreferenceEnabled = true, systemHapticAvailable = true))
        assertEquals(HapticEventType.VOICE_ACTIVATION, tracker.latestHapticEvent)

        // Refractory cooldown prevents rapid chaining bursts
        nowMs += 100L
        assertFalse(tracker.shouldTriggerCommandAccepted(hapticPreferenceEnabled = true, systemHapticAvailable = true))

        // Past cooldown succeeds
        nowMs += 400L
        assertTrue(tracker.shouldTriggerCommandAccepted(hapticPreferenceEnabled = true, systemHapticAvailable = true))
        assertEquals(HapticEventType.COMMAND_ACCEPTED, tracker.latestHapticEvent)

        // Same persistent failure triggers once, then suppresses repeats until cleared
        nowMs += 500L
        assertTrue(tracker.shouldTriggerFailure("CAMERA:err", hapticPreferenceEnabled = true, systemHapticAvailable = true))
        nowMs += 1000L
        assertFalse(tracker.shouldTriggerFailure("CAMERA:err", hapticPreferenceEnabled = true, systemHapticAvailable = true))

        tracker.clearFailureSignature()
        nowMs += 500L
        assertTrue(tracker.shouldTriggerFailure("CAMERA:err", hapticPreferenceEnabled = true, systemHapticAvailable = true))
    }
}
