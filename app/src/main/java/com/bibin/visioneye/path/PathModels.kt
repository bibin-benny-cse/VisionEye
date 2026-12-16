package com.bibin.visioneye.path

import com.bibin.visioneye.ai.DetectorStatusCode

/**
 * Configuration for Walkable Path Assistance semantic segmentation (`PATH_ASSISTANCE`).
 *
 * Defaults match the verified Apache-2.0 pretrained DeepLabV3 MobileNetV2 ADE20K model
 * (`sayakpaul/deeplabv3-mobilenetv2-ade20k/1/default/lite/2`):
 * - Input: `[1, 513, 513, 3]` FLOAT32 RGB normalized as `(pixel / 127.5f) - 1.0f` (`mean=0.5, std=0.5`)
 * - Output: `[1, 513, 513, 151]` FLOAT32 logits
 * - Embedded 0-based ADE20K class IDs: `4 = floor;flooring`, `7 = road;route`, `12 = sidewalk;pavement`
 */
data class PathConfig(
    val modelPath: String = "models/deeplabv3_ade20k.tflite",
    val labelPath: String = "models/ade20k_labels.txt",
    val numThreads: Int = 4,
    val floorClassId: Int = 4,
    val roadClassId: Int = 7,
    val sidewalkClassId: Int = 12,
    val channelMeanR: Float = 0.5f,
    val channelMeanG: Float = 0.5f,
    val channelMeanB: Float = 0.5f,
    val channelStdR: Float = 0.5f,
    val channelStdG: Float = 0.5f,
    val channelStdB: Float = 0.5f,
    val targetInferenceIntervalMs: Long = 600L,
    val roiTopFraction: Float = 0.50f,
    val leftBoundary: Float = 0.3333f,
    val rightBoundary: Float = 0.6667f,
    val minConfirmedFloorRatio: Float = 0.22f,
    val uncertainFloorMargin: Float = 0.06f,
    val minConfirmedSidewalkRatio: Float = 0.22f,
    val uncertainSidewalkMargin: Float = 0.06f,
    val minConfirmedRoadRatio: Float = 0.28f,
    val uncertainRoadMargin: Float = 0.06f,
    val sidewalkCenterDominanceTolerance: Float = 0.05f,
    val stabilityFramesRequired: Int = 2,
    val announcementCooldownMs: Long = 4500L,
    val overlayGridSize: Int = 96
) {
    companion object {
        /**
         * Preserved outdoor-only Cityscapes BiSeNetV2 fallback configuration (`0 = road`, `1 = sidewalk`).
         */
        fun bisenetv2Fallback(): PathConfig = PathConfig(
            modelPath = "models/bisenetv2_cityscapes.tflite",
            labelPath = "models/cityscapes_labels.txt",
            floorClassId = -1,
            roadClassId = 0,
            sidewalkClassId = 1,
            targetInferenceIntervalMs = 500L
        )
    }
}

/**
 * Classified walkable surface observation in the lower camera view.
 */
enum class PathSurfaceType(
    val spokenPhrase: String?,
    val displayLabel: String
) {
    FLOOR_AHEAD("Floor ahead.", "Floor ahead"),
    FLOOR_LEFT("Floor on the left.", "Floor on the left"),
    FLOOR_RIGHT("Floor on the right.", "Floor on the right"),
    SIDEWALK_AHEAD("Sidewalk ahead.", "Sidewalk ahead"),
    SIDEWALK_LEFT("Sidewalk on the left.", "Sidewalk on the left"),
    SIDEWALK_RIGHT("Sidewalk on the right.", "Sidewalk on the right"),
    ROAD_AHEAD("Road ahead.", "Road ahead"),
    NO_PATH("Path not identified.", "Path not identified"),
    UNCERTAIN(null, "Surface uncertain")
}

/**
 * Pixel proportions inside one lower-image horizontal sector.
 */
data class PathRegionStats(
    val floorRatio: Float = 0f,
    val sidewalkRatio: Float = 0f,
    val roadRatio: Float = 0f,
    val sampleCount: Int = 0
) {
    val walkableRatio: Float get() = floorRatio + sidewalkRatio
}

/**
 * Compact segmentation mask in upright normalized image orientation for overlay rendering.
 *
 * Class values inside [classes]:
 * - `2`: indoor floor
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
        const val CLASS_FLOOR: Byte = 2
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
    val leftFloorRatio: Float = 0f,
    val centerFloorRatio: Float = 0f,
    val rightFloorRatio: Float = 0f,
    val leftSidewalkRatio: Float = 0f,
    val centerSidewalkRatio: Float = 0f,
    val rightSidewalkRatio: Float = 0f,
    val centerRoadRatio: Float = 0f,
    val mask: PathSegmentationMask? = null,
    val inferenceTimeMs: Long = 0L
)
