package com.bibin.visioneye.fusion.decision

import com.bibin.visioneye.ai.HorizontalPosition

/**
 * Coarse relative proximity tiers for navigational obstacle awareness.
 *
 * Designed for relative voice feedback ("close ahead" vs "ahead") and does NOT
 * represent precise metric distance measurements.
 */
enum class ProximityLevel(val spokenText: String, val rank: Int) {
    NEAR("close", 3),
    MEDIUM("medium", 2),
    FAR("far", 1)
}

/**
 * Qualitative uncertainty indicator for monocular spatial & proximity heuristics.
 */
enum class SpatialUncertainty {
    LOW,
    MEDIUM,
    HIGH
}

/**
 * Per-track spatial assessment in normalized upright source-image coordinates.
 *
 * Directions represent camera-relative view zones rather than guaranteed walking heading.
 */
data class SpatialAssessment(
    val trackId: Int? = null,
    val rawDirection: HorizontalPosition,
    val stabilizedDirection: HorizontalPosition,
    val apparentArea: Float,
    val centerOverlapFraction: Float,
    val bottomEdge: Float,
    val proximity: ProximityLevel,
    val uncertainty: SpatialUncertainty = SpatialUncertainty.LOW,
    val isTruncated: Boolean = false,
    val lastObservationAgeMs: Long = 0L
) {
    val centerOverlapPercent: Int
        get() = (centerOverlapFraction * 100f).toInt().coerceIn(0, 100)
}

/**
 * Immutable class-specific height thresholds for coarse proximity estimation.
 *
 * @property nearHeight Normalized bounding-box height threshold above which an object is considered NEAR.
 * @property mediumHeight Normalized bounding-box height threshold above which an object is considered MEDIUM (below is FAR).
 */
data class ProximityThresholds(
    val nearHeight: Float,
    val mediumHeight: Float
) {
    init {
        require(nearHeight > mediumHeight) {
            "nearHeight ($nearHeight) must be greater than mediumHeight ($mediumHeight)"
        }
        require(mediumHeight >= 0f && nearHeight <= 1.0f) {
            "Thresholds must be within normalized [0.0, 1.0] range"
        }
    }
}
