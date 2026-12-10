package com.bibin.visioneye.camera.source

import com.bibin.visioneye.camera.uvc.UvcResolution

/**
 * Explicit camera-consuming roles supported by the centralized camera coordinator.
 *
 * Replaces mode-specific camera ownership flags with a single authoritative consumer model.
 */
enum class ActiveCameraConsumer(
    val displayLabel: String,
    val supportsDirectUvc: Boolean
) {
    NONE("None", supportsDirectUvc = false),
    OBSTACLE_DETECTION("Obstacle Detection", supportsDirectUvc = true),
    READ_TEXT("Read Text", supportsDirectUvc = false),
    CURRENCY_RECOGNITION("Currency Recognition", supportsDirectUvc = false),
    PEOPLE_RECOGNITION("Recognize People", supportsDirectUvc = false),
    FACE_ENROLLMENT("Face Enrollment", supportsDirectUvc = false),
    DEVELOPER_DIAGNOSTICS("Camera Test", supportsDirectUvc = true);

    val requiresCamera: Boolean
        get() = this != NONE
}

/**
 * Internal mode-appropriate UVC resolution policy.
 *
 * Ordinary assistance screens never expose resolution selectors. Uses dynamically discovered
 * webcam sizes once available and falls back deterministically without requesting unsupported modes.
 */
object UvcAutomaticResolutionPolicy {

    /**
     * Provisional engineering target resolution per [ActiveCameraConsumer].
     * Validated benchmark tuning will be established in M1.3.
     */
    fun targetResolutionFor(consumer: ActiveCameraConsumer): UvcResolution = when (consumer) {
        ActiveCameraConsumer.OBSTACLE_DETECTION -> UvcResolution(640, 480)
        ActiveCameraConsumer.READ_TEXT -> UvcResolution(1280, 720)
        ActiveCameraConsumer.CURRENCY_RECOGNITION -> UvcResolution(1280, 720)
        ActiveCameraConsumer.PEOPLE_RECOGNITION -> UvcResolution(640, 480)
        ActiveCameraConsumer.FACE_ENROLLMENT -> UvcResolution(1280, 720)
        ActiveCameraConsumer.DEVELOPER_DIAGNOSTICS,
        ActiveCameraConsumer.NONE -> UvcResolution.DEFAULT_CONSERVATIVE
    }

    /**
     * Selects a concrete UVC resolution for [consumer] using [supportedResolutions] when known,
     * never picking an unsupported size when capabilities have been discovered.
     */
    fun resolveForConsumer(
        consumer: ActiveCameraConsumer,
        supportedResolutions: List<UvcResolution>,
        diagnosticOverride: UvcResolution? = null
    ): UvcResolution {
        val target = if (consumer == ActiveCameraConsumer.DEVELOPER_DIAGNOSTICS && diagnosticOverride != null) {
            diagnosticOverride
        } else {
            targetResolutionFor(consumer)
        }

        val normalized = supportedResolutions
            .asSequence()
            .filter { it.width > 0 && it.height > 0 }
            .distinctBy { it.width to it.height }
            .sortedBy { it.width.toLong() * it.height.toLong() }
            .toList()

        if (normalized.isEmpty()) {
            // Capabilities unknown prior to first open: start conservatively at 640x480 unless diagnostic explicitly requests otherwise
            return if (consumer == ActiveCameraConsumer.DEVELOPER_DIAGNOSTICS && diagnosticOverride != null) {
                diagnosticOverride
            } else {
                UvcResolution.DEFAULT_CONSERVATIVE
            }
        }

        // Exact match if supported
        normalized.firstOrNull { it.width == target.width && it.height == target.height }?.let { return it }

        // Highest supported resolution not exceeding target pixel budget
        val targetPixels = target.width.toLong() * target.height.toLong()
        normalized.lastOrNull { it.width.toLong() * it.height.toLong() <= targetPixels }?.let { return it }

        // Otherwise 640x480 if available, or lowest supported resolution
        return normalized.firstOrNull {
            it.width == UvcResolution.DEFAULT_CONSERVATIVE.width &&
                it.height == UvcResolution.DEFAULT_CONSERVATIVE.height
        } ?: normalized.first()
    }
}
