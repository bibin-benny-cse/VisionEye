package com.bibin.visioneye.path

import com.bibin.visioneye.ai.DetectorStatusCode

/**
 * Configuration for Walkable Path Assistance semantic segmentation (`PATH_ASSISTANCE`).
 *
 * Defaults match the pretrained Cityscapes BiSeNetV2 TFLite model from
 * `PINTO0309/PINTO_model_zoo` (`057_BiSeNetV2`, sourced from
 * `MaybeShewill-CV/bisenetv2-tensorflow`: RGB `[-1.0, 1.0]` normalization via
 * `(pixel / 255.0 - 0.5) / 0.5`, `trainId 0 = road`, `trainId 1 = sidewalk`).
 */
data class PathConfig(
    val modelPath: String = "models/bisenetv2_cityscapes.tflite",
    val labelPath: String = "models/cityscapes_labels.txt",
    val numThreads: Int = 4,
    val roadClassId: Int = 0,
    val sidewalkClassId: Int = 1,
    val channelMeanR: Float = 0.5f,
    val channelMeanG: Float = 0.5f,
    val channelMeanB: Float = 0.5f,
    val channelStdR: Float = 0.5f,
    val channelStdG: Float = 0.5f,
    val channelStdB: Float = 0.5f,
    val targetInferenceIntervalMs: Long = 500L,
    val roiTopFraction: Float = 0.50f,
    val leftBoundary: Float = 0.3333f,
    val rightBoundary: Float = 0.6667f,
    val minConfirmedSidewalkRatio: Float = 0.22f,
    val uncertainSidewalkMargin: Float = 0.06f,
    val minConfirmedRoadRatio: Float = 0.28f,
    val uncertainRoadMargin: Float = 0.06f,
    val sidewalkCenterDominanceTolerance: Float = 0.05f,
    val stabilityFramesRequired: Int = 2,
    val announcementCooldownMs: Long = 4500L,
    val overlayGridSize: Int = 96
)

/**
 * Classified walkable surface observation in the lower camera view.
 */
enum class PathSurfaceType(
    val spokenPhrase: String?,
    val displayLabel: String
) {
    SIDEWALK_AHEAD("Sidewalk ahead.", "Sidewalk ahead"),
    SIDEWALK_LEFT("Sidewalk on the left.", "Sidewalk on the left"),
    SIDEWALK_RIGHT("Sidewalk on the right.", "Sidewalk on the right"),
    ROAD_AHEAD("Road ahead.", "Road ahead"),
    NO_SIDEWALK("No sidewalk detected.", "No sidewalk detected"),
    UNCERTAIN(null, "Surface uncertain")
}

/**
 * Pixel proportions inside one lower-image horizontal sector.
 */
data class PathRegionStats(
    val sidewalkRatio: Float = 0f,
    val roadRatio: Float = 0f,
    val sampleCount: Int = 0
)

/**
 * Compact segmentation mask in upright normalized image orientation for overlay rendering.
 *
 * Class values inside [classes]:
 * - `1`: sidewalk
 * - `0`: road
 * - `-1`: other / background
 */
data class PathSegmentationMask(
    val width: Int,
    val height: Int,
    val classes: ByteArray
) {
    companion object {
        const val CLASS_OTHER: Byte = -1
        const val CLASS_ROAD: Byte = 0
        const val CLASS_SIDEWALK: Byte = 1
    }
}

/**
 * Result produced by [PathSurfaceSegmenter.segment] for a single camera frame.
 */
data class PathSegmentationOutput(
    val left: PathRegionStats,
    val center: PathRegionStats,
    val right: PathRegionStats,
    val mask: PathSegmentationMask?,
    val inferenceTimeMs: Long
)

/**
 * Observable UI and voice-status state for `VisionMode.PATH_ASSISTANCE`.
 */
data class PathAssistanceState(
    val isReady: Boolean = false,
    val isInitializing: Boolean = false,
    val statusCode: DetectorStatusCode = DetectorStatusCode.INITIALIZING,
    val statusMessage: String = "INITIALIZING",
    val diagnosticDetails: String? = null,
    val surfaceType: PathSurfaceType = PathSurfaceType.UNCERTAIN,
    val surfaceDescription: String = "Starting walkable path assistance",
    val lastSpokenAnnouncement: String? = null,
    val lastSpokenTimestampMs: Long = 0L,
    val lastValidFrameTimestampMs: Long = 0L,
    val isFrameStale: Boolean = false,
    val leftSidewalkRatio: Float = 0f,
    val centerSidewalkRatio: Float = 0f,
    val rightSidewalkRatio: Float = 0f,
    val centerRoadRatio: Float = 0f,
    val mask: PathSegmentationMask? = null,
    val inferenceTimeMs: Long = 0L
)
