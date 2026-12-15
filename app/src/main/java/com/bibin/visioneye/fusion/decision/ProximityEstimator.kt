package com.bibin.visioneye.fusion.decision

import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.HorizontalPosition
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure, deterministic estimator for camera-relative spatial zones, center overlap,
 * coarse relative proximity, and spatial uncertainty.
 *
 * Computes relative visual heuristics directly from normalized upright bounding-box
 * geometry produced by YOLOv8n without claiming metric distances or collision probabilities.
 */
object ProximityEstimator {

    /**
     * Computes horizontal intersection fraction of [box] with `[leftBoundary, rightBoundary]`.
     *
     * Formula:
     * - `intersectionWidth = max(0, min(x2, R) - max(x1, L))`
     * - `centerOverlapFraction = intersectionWidth / (x2 - x1)`
     */
    fun computeCenterOverlapFraction(
        box: BoundingBox,
        leftBoundary: Float = 0.33f,
        rightBoundary: Float = 0.67f
    ): Float {
        if (!box.left.isFinite() || !box.right.isFinite()) return 0f
        val boxWidth = box.right - box.left
        if (boxWidth <= 0f) return 0f
        val intersectionWidth = max(0f, min(box.right, rightBoundary) - max(box.left, leftBoundary))
        return (intersectionWidth / boxWidth).coerceIn(0f, 1f)
    }

    /**
     * Resolves camera-relative [HorizontalPosition] applying boundary hysteresis around
     * [leftBoundary] and [rightBoundary] to prevent oscillation from minor box jitter.
     */
    fun resolveDirectionWithHysteresis(
        normalizedX: Float,
        currentDirection: HorizontalPosition,
        leftBoundary: Float,
        rightBoundary: Float,
        hysteresis: Float
    ): HorizontalPosition {
        if (!normalizedX.isFinite()) return currentDirection
        val leftExit = (leftBoundary + hysteresis).coerceAtMost(rightBoundary)
        val rightEnter = rightBoundary
        val rightExit = (rightBoundary - hysteresis).coerceAtLeast(leftBoundary)
        val leftEnter = (leftBoundary - hysteresis).coerceAtLeast(0f)

        return when (currentDirection) {
            HorizontalPosition.LEFT -> when {
                normalizedX >= rightEnter -> HorizontalPosition.RIGHT
                normalizedX >= leftExit -> HorizontalPosition.CENTER
                else -> HorizontalPosition.LEFT
            }
            HorizontalPosition.CENTER -> when {
                normalizedX < leftEnter -> HorizontalPosition.LEFT
                normalizedX >= (rightBoundary + hysteresis).coerceAtMost(1f) -> HorizontalPosition.RIGHT
                else -> HorizontalPosition.CENTER
            }
            HorizontalPosition.RIGHT -> when {
                normalizedX < leftEnter -> HorizontalPosition.LEFT
                normalizedX < rightExit -> HorizontalPosition.CENTER
                else -> HorizontalPosition.RIGHT
            }
        }
    }

    /**
     * Checks whether [box] touches or is clipped by the camera frame boundary within [margin].
     */
    fun isEdgeTruncated(box: BoundingBox, margin: Float = 0.02f): Boolean {
        return box.left <= margin ||
            box.right >= (1f - margin) ||
            box.top <= margin ||
            box.bottom >= (1f - margin)
    }

    /**
     * Computes an effective visual size score combining smoothed height and apparent area
     * for large horizontally oriented objects (e.g., broadside vehicles or tables).
     */
    fun computeEffectiveSizeScore(
        box: BoundingBox,
        smoothedHeight: Float,
        wideBoxAreaThreshold: Float = 0.20f
    ): Float {
        if (!smoothedHeight.isFinite() || smoothedHeight <= 0f) return 0f
        val area = box.area
        return if (box.width > smoothedHeight && area >= wideBoxAreaThreshold) {
            max(smoothedHeight, sqrt(area))
        } else {
            smoothedHeight
        }
    }

    /**
     * Applies conservative proximity flooring only when a large object is vertically clipped
     * at the camera frame edges (without assuming small lower-image objects are near).
     */
    fun applyTruncationFloor(
        level: ProximityLevel,
        box: BoundingBox,
        areaThreshold: Float = 0.20f,
        margin: Float = 0.02f
    ): ProximityLevel {
        val area = box.area
        if (area < areaThreshold) return level
        val clippedTopAndBottom = box.top <= margin && box.bottom >= (1f - margin)
        val clippedVerticalEdge = box.top <= margin || box.bottom >= (1f - margin)
        return when {
            clippedTopAndBottom -> ProximityLevel.NEAR
            clippedVerticalEdge && level == ProximityLevel.FAR -> ProximityLevel.MEDIUM
            else -> level
        }
    }

    /**
     * Evaluates qualitative uncertainty for monocular spatial and proximity classification.
     */
    fun assessUncertainty(
        confidence: Float,
        isTruncated: Boolean,
        observationCount: Int,
        minimumStableObservations: Int,
        missedFrames: Int,
        isZoneTransitioning: Boolean
    ): SpatialUncertainty {
        return when {
            (isTruncated && confidence < 0.55f) ||
                missedFrames > 0 ||
                (observationCount < minimumStableObservations && isTruncated) -> SpatialUncertainty.HIGH
            isTruncated ||
                confidence < 0.55f ||
                isZoneTransitioning ||
                observationCount < minimumStableObservations -> SpatialUncertainty.MEDIUM
            else -> SpatialUncertainty.LOW
        }
    }

    /**
     * Estimates raw instantaneous [ProximityLevel] for a given [detection] using [thresholds].
     *
     * Primary measurement: normalized bounding-box height (`detection.boundingBox.height`).
     * Secondary measurement: normalized bounding-box area is inspected only as a sanity signal
     * and for wide-box area weighting when filling a substantial portion of the frame.
     *
     * @param detection Candidate YOLO detection with normalized bounding-box coordinates.
     * @param thresholds Class-specific or fallback [ProximityThresholds].
     * @return [ProximityLevel.NEAR], [ProximityLevel.MEDIUM], or [ProximityLevel.FAR].
     */
    fun estimate(detection: Detection, thresholds: ProximityThresholds): ProximityLevel {
        val box = detection.boundingBox
        val width = box.width
        val height = box.height

        // Sanity signal: invalid or degenerate boxes classify safely as FAR
        if (!box.isValid || width <= 0f || height <= 0f) {
            return ProximityLevel.FAR
        }
        val area = width * height
        if (area <= 0f) {
            return ProximityLevel.FAR
        }

        val effectiveScore = computeEffectiveSizeScore(box, height)
        val baseLevel = estimateFromHeight(effectiveScore, thresholds)
        return applyTruncationFloor(baseLevel, box)
    }

    /**
     * Estimates raw instantaneous [ProximityLevel] given a normalized [heightScore] and [thresholds].
     *
     * @param heightScore Normalized height in the range [0.0, 1.0].
     * @param thresholds Class-specific or fallback [ProximityThresholds].
     */
    fun estimateFromHeight(heightScore: Float, thresholds: ProximityThresholds): ProximityLevel {
        if (heightScore <= 0f) return ProximityLevel.FAR

        return when {
            heightScore >= thresholds.nearHeight -> ProximityLevel.NEAR
            heightScore >= thresholds.mediumHeight -> ProximityLevel.MEDIUM
            else -> ProximityLevel.FAR
        }
    }

    /**
     * Determines the target [ProximityLevel] applying dual-threshold hysteresis margin.
     *
     * Moving closer:
     * - FAR -> MEDIUM when `smoothedHeight >= mediumThreshold`
     * - MEDIUM -> NEAR when `smoothedHeight >= nearThreshold`
     *
     * Moving farther:
     * - NEAR -> MEDIUM only below `nearThreshold - hysteresis`
     * - MEDIUM -> FAR only below `mediumThreshold - hysteresis`
     *
     * @param smoothedHeight Exponentially smoothed normalized height.
     * @param currentProximity Active proximity state.
     * @param thresholds Class-specific [ProximityThresholds].
     * @param hysteresis Configurable hysteresis margin to prevent boundary chattering.
     */
    fun resolveWithHysteresis(
        smoothedHeight: Float,
        currentProximity: ProximityLevel,
        thresholds: ProximityThresholds,
        hysteresis: Float
    ): ProximityLevel {
        if (smoothedHeight <= 0f) return ProximityLevel.FAR

        return when (currentProximity) {
            ProximityLevel.NEAR -> {
                when {
                    smoothedHeight >= (thresholds.nearHeight - hysteresis) -> ProximityLevel.NEAR
                    smoothedHeight >= (thresholds.mediumHeight - hysteresis) -> ProximityLevel.MEDIUM
                    else -> ProximityLevel.FAR
                }
            }
            ProximityLevel.MEDIUM -> {
                when {
                    smoothedHeight >= thresholds.nearHeight -> ProximityLevel.NEAR
                    smoothedHeight >= (thresholds.mediumHeight - hysteresis) -> ProximityLevel.MEDIUM
                    else -> ProximityLevel.FAR
                }
            }
            ProximityLevel.FAR -> {
                when {
                    smoothedHeight >= thresholds.nearHeight -> ProximityLevel.NEAR
                    smoothedHeight >= thresholds.mediumHeight -> ProximityLevel.MEDIUM
                    else -> ProximityLevel.FAR
                }
            }
        }
    }
}
