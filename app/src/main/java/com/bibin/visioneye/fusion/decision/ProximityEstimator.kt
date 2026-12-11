package com.bibin.visioneye.fusion.decision

import com.bibin.visioneye.ai.Detection
import kotlin.math.sqrt

/**
 * Multi-cue heuristic proximity assessment result.
 *
 * Explicitly encodes confidence reliability ([ProximityReliability]) and uncertainty
 * ([ProximityLevel.UNKNOWN]) for partially visible, extreme-aspect, or degenerate boxes.
 */
data class ProximityAssessment(
    val level: ProximityLevel,
    val compositeSignal: Float,
    val reliability: ProximityReliability,
    val isPartiallyVisible: Boolean,
    val reason: String
)

/**
 * Pure, deterministic estimator for coarse relative proximity.
 *
 * Computes relative proximity tiers ([ProximityLevel.UNKNOWN], [ProximityLevel.NEAR],
 * [ProximityLevel.MEDIUM], [ProximityLevel.FAR]) from normalized bounding-box height,
 * area (`sqrt(width * height)`), and lower-edge ground position (`bottom`).
 *
 * Limitations: Heuristic pixel geometry only; does NOT produce calibrated metric distances,
 * and can be fooled by truncated partial views, unusual object scale, or pitched cameras.
 */
object ProximityEstimator {

    /**
     * Multi-feature heuristic assessment used by the M1.2A obstacle intelligence pipeline.
     */
    fun assess(
        detection: Detection,
        thresholds: ProximityThresholds,
        spatial: SpatialAssessment = SpatialAssessor.assess(detection.boundingBox)
    ): ProximityAssessment {
        val box = detection.boundingBox
        val width = spatial.width
        val height = spatial.height
        val area = spatial.area

        if (SpatialAssessor.isDegenerate(box)) {
            return ProximityAssessment(
                level = ProximityLevel.UNKNOWN,
                compositeSignal = 0f,
                reliability = ProximityReliability.LOW,
                isPartiallyVisible = spatial.isPartiallyVisible,
                reason = "Degenerate bounding box"
            )
        }

        val extremeSliver = SpatialAssessor.aspectRatio(box) > 7.5f && area < 0.06f
        val lowConfOversizedBackdrop = area >= 0.88f && detection.confidence < 0.55f
        val ambiguousEdgeClip = spatial.clippedEdgeCount >= 2 &&
            (detection.confidence < 0.50f || area < 0.04f)

        if (extremeSliver || lowConfOversizedBackdrop || ambiguousEdgeClip) {
            return ProximityAssessment(
                level = ProximityLevel.UNKNOWN,
                compositeSignal = 0f,
                reliability = ProximityReliability.LOW,
                isPartiallyVisible = true,
                reason = when {
                    extremeSliver -> "Extreme aspect sliver box"
                    lowConfOversizedBackdrop -> "Low-confidence oversized frame box"
                    else -> "Severely clipped peripheral box"
                }
            )
        }

        // Composite geometric cue blending vertical span (height), overall normalized footprint
        // (sqrt(area) scaled for typical 0.65 box aspect), and lower-image elevation cue (bottom).
        val areaEquivalent = (sqrt(area) * 1.15f).coerceIn(0f, 1f)
        val bottomCue = if (spatial.bottom >= 0.72f) {
            ((spatial.bottom - 0.50f) * 0.45f).coerceIn(0f, 0.22f)
        } else {
            0f
        }
        val compositeSignal = ((0.65f * height) + (0.35f * areaEquivalent) + bottomCue).coerceIn(0f, 1f)

        // When height alone was artificially tiny/huge vs footprint:
        // e.g. wide car/bed (`height = 0.28, width = 0.65 -> area = 0.182, bottom = 0.85`):
        // areaEquivalent = 0.49, composite rises cleanly into MEDIUM/NEAR instead of underestimating!
        val effectiveSignal = if (spatial.isPartiallyVisible && spatial.clippedEdgeCount >= 2 && compositeSignal > thresholds.nearHeight) {
            // Partially cropped object touching multiple edges can inflate or shrink apparent height;
            // still classify conservatively and mark LOW reliability so alerts stay cautious.
            compositeSignal * 0.90f
        } else {
            compositeSignal
        }

        val rawLevel = estimateFromHeight(effectiveSignal, thresholds)
        val reliability = when {
            detection.confidence < 0.50f -> ProximityReliability.LOW
            spatial.clippedEdgeCount >= 2 -> ProximityReliability.LOW
            spatial.isPartiallyVisible || detection.confidence < 0.65f -> ProximityReliability.MEDIUM
            else -> ProximityReliability.HIGH
        }

        return ProximityAssessment(
            level = rawLevel,
            compositeSignal = effectiveSignal,
            reliability = reliability,
            isPartiallyVisible = spatial.isPartiallyVisible,
            reason = "composite=$effectiveSignal (h=$height, area=$area, bottom=${spatial.bottom})"
        )
    }

    /**
     * Estimates raw instantaneous [ProximityLevel] for a given [detection] using [thresholds].
     * Preserved for direct unit tests comparing normalized box height against [thresholds].
     */
    fun estimate(detection: Detection, thresholds: ProximityThresholds): ProximityLevel {
        val box = detection.boundingBox
        val width = box.width
        val height = box.height

        if (width <= 0f || height <= 0f || (width * height) <= 0f) {
            return ProximityLevel.FAR
        }
        return estimateFromHeight(height, thresholds)
    }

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
     */
    fun resolveWithHysteresis(
        smoothedHeight: Float,
        currentProximity: ProximityLevel,
        thresholds: ProximityThresholds,
        hysteresis: Float
    ): ProximityLevel {
        if (smoothedHeight <= 0f) {
            return if (currentProximity == ProximityLevel.UNKNOWN) ProximityLevel.UNKNOWN else ProximityLevel.FAR
        }

        return when (currentProximity) {
            ProximityLevel.UNKNOWN -> estimateFromHeight(smoothedHeight, thresholds)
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
