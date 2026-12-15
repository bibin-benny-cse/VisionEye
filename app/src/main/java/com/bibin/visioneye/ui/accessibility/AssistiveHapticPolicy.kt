package com.bibin.visioneye.ui.accessibility

import android.os.Build
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Restrained haptic events reserved strictly for significant accessibility state transitions.
 * Never triggered per analyzed frame, per detected object, or for proximity changes.
 */
enum class HapticEventType(val label: String) {
    VOICE_ACTIVATION("Voice listening started"),
    COMMAND_ACCEPTED("Voice command completed"),
    ASSISTANCE_FAILURE("Camera or model unavailable"),
    ASSISTANCE_STOPPED("Visual assistance stopped")
}

/**
 * Observable accessibility & feedback state surfaced to diagnostics without claiming physical motor output.
 */
data class AccessibilityDiagnosticsState(
    val keepScreenOnActive: Boolean = false,
    val hapticPreferenceEnabled: Boolean = true,
    val systemHapticAvailable: Boolean = true,
    val latestHapticEvent: HapticEventType? = null,
    val accessibilityErrorState: String? = null
)

/**
 * Pure Kotlin policy gating haptic cues to meaningful transitions with cooldown and duplicate-error suppression.
 */
class AssistiveHapticTracker(
    private val minIntervalMs: Long = 350L,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private var lastHapticTimestampMs: Long = Long.MIN_VALUE
    private var lastFailureSignature: String? = null
    var latestHapticEvent: HapticEventType? = null
        private set

    fun shouldTriggerVoiceActivation(
        hapticPreferenceEnabled: Boolean,
        systemHapticAvailable: Boolean
    ): Boolean = tryRecordTransition(
        eventType = HapticEventType.VOICE_ACTIVATION,
        hapticPreferenceEnabled = hapticPreferenceEnabled,
        systemHapticAvailable = systemHapticAvailable
    )

    fun shouldTriggerCommandAccepted(
        hapticPreferenceEnabled: Boolean,
        systemHapticAvailable: Boolean
    ): Boolean = tryRecordTransition(
        eventType = HapticEventType.COMMAND_ACCEPTED,
        hapticPreferenceEnabled = hapticPreferenceEnabled,
        systemHapticAvailable = systemHapticAvailable
    )

    fun shouldTriggerFailure(
        failureSignature: String,
        hapticPreferenceEnabled: Boolean,
        systemHapticAvailable: Boolean
    ): Boolean {
        if (failureSignature == lastFailureSignature) {
            return false
        }
        val triggered = tryRecordTransition(
            eventType = HapticEventType.ASSISTANCE_FAILURE,
            hapticPreferenceEnabled = hapticPreferenceEnabled,
            systemHapticAvailable = systemHapticAvailable
        )
        if (triggered) {
            lastFailureSignature = failureSignature
        }
        return triggered
    }

    fun clearFailureSignature() {
        lastFailureSignature = null
    }

    fun shouldTriggerAssistanceStopped(
        hapticPreferenceEnabled: Boolean,
        systemHapticAvailable: Boolean
    ): Boolean = tryRecordTransition(
        eventType = HapticEventType.ASSISTANCE_STOPPED,
        hapticPreferenceEnabled = hapticPreferenceEnabled,
        systemHapticAvailable = systemHapticAvailable
    )

    private fun tryRecordTransition(
        eventType: HapticEventType,
        hapticPreferenceEnabled: Boolean,
        systemHapticAvailable: Boolean
    ): Boolean {
        if (!hapticPreferenceEnabled || !systemHapticAvailable) {
            return false
        }
        val now = clockMs()
        if (lastHapticTimestampMs != Long.MIN_VALUE && (now - lastHapticTimestampMs) < minIntervalMs) {
            return false
        }
        lastHapticTimestampMs = now
        latestHapticEvent = eventType
        return true
    }
}

/**
 * Invokes native Android view haptic feedback while strictly respecting system haptic settings (flags = 0).
 */
object NativeHapticFeedbackHelper {
    fun isSystemHapticEnabled(view: View): Boolean {
        if (!view.isHapticFeedbackEnabled) return false
        return try {
            Settings.System.getInt(
                view.context.contentResolver,
                Settings.System.HAPTIC_FEEDBACK_ENABLED,
                1
            ) == 1
        } catch (_: Throwable) {
            view.isHapticFeedbackEnabled
        }
    }

    fun perform(view: View, eventType: HapticEventType): Boolean {
        val constant = when (eventType) {
            HapticEventType.VOICE_ACTIVATION -> HapticFeedbackConstants.CONTEXT_CLICK
            HapticEventType.COMMAND_ACCEPTED -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    HapticFeedbackConstants.CONFIRM
                } else {
                    HapticFeedbackConstants.CONTEXT_CLICK
                }
            }
            HapticEventType.ASSISTANCE_FAILURE -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    HapticFeedbackConstants.REJECT
                } else {
                    HapticFeedbackConstants.LONG_PRESS
                }
            }
            HapticEventType.ASSISTANCE_STOPPED -> HapticFeedbackConstants.CONTEXT_CLICK
        }
        return try {
            // Pass flags = 0 (never FLAG_IGNORE_GLOBAL_SETTING) so user & system preferences are honored
            view.performHapticFeedback(constant, 0)
        } catch (_: Throwable) {
            false
        }
    }
}
