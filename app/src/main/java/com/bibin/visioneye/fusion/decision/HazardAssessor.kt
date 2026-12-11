package com.bibin.visioneye.fusion.decision

import com.bibin.visioneye.ai.HorizontalPosition
import kotlin.math.min

/**
 * Optional future perception signals prepared for upcoming depth-estimation (M1.3+)
 * and ground/path-segmentation integrations without forcing new models in M1.2A.
 *
 * When null (default in M1.2A), hazard evaluation runs entirely from YOLO detections.
 */
data class PerceptionContext(
    val externalDepthScore: Float? = null,
    val walkableRegionConfidence: Float? = null,
    val cameraMotionStable: Boolean = true
)

/**
 * Result of separating general YOLO object recognition from actual obstacle relevance.
 */
data class ObstacleRelevance(
    val isRelevant: Boolean,
    val relevanceScore: Float,
    val exclusionReason: String? = null
)

/**
 * Transparent rule-based hazard evaluation combining proximity, central ROI occupancy,
 * direction, temporal persistence, reliability, trend, and bounded class severity.
 */
data class HazardAssessment(
    val hazardLevel: HazardLevel,
    val hazardScore: Float,
    val breakdown: String
)

/**
 * Deterministic rule-based assessor for obstacle relevance and hazard prioritization.
 */
object HazardAssessor {

    fun assessRelevance(
        className: String,
        confidence: Float,
        spatial: SpatialAssessment,
        proximity: ProximityAssessment,
        config: DecisionConfig
    ): ObstacleRelevance {
        if (SpatialAssessor.isDegenerate(
                com.bibin.visioneye.ai.BoundingBox(
                    left = spatial.centerX - spatial.width * 0.5f,
                    top = spatial.centerY - spatial.height * 0.5f,
                    right = spatial.centerX + spatial.width * 0.5f,
                    bottom = spatial.centerY + spatial.height * 0.5f
                )
            )
        ) {
            return ObstacleRelevance(
                isRelevant = false,
                relevanceScore = 0f,
                exclusionReason = "degenerate_box"
            )
        }

        // Low-priority small objects far at the edges with low central intrusion are clutter,
        // NOT permanently suppressed if nearby or squarely inside the forward region.
        val isLowClutter = config.isLowClutterClass(className)
        if (isLowClutter &&
            proximity.level != ProximityLevel.NEAR &&
            spatial.centralRegionOverlap < 0.20f &&
            spatial.area < 0.030f
        ) {
            return ObstacleRelevance(
                isRelevant = false,
                relevanceScore = 0.15f,
                exclusionReason = "peripheral_low_clutter"
            )
        }

        // Ignore tiny far peripheral detections unless they carry higher intrinsic hazard (e.g. bike/vehicle/person).
        val severity = config.getObjectSeverityWeight(className)
        if (spatial.isPeripheralEdge &&
            spatial.area < 0.012f &&
            proximity.level == ProximityLevel.FAR &&
            severity < 9f
        ) {
            return ObstacleRelevance(
                isRelevant = false,
                relevanceScore = 0.18f,
                exclusionReason = "tiny_peripheral_background"
            )
        }

        val proxComponent = when (proximity.level) {
            ProximityLevel.NEAR -> 0.45f
            ProximityLevel.MEDIUM -> 0.28f
            ProximityLevel.FAR -> 0.12f
            ProximityLevel.UNKNOWN -> 0.14f
        }
        val spatialComponent = (spatial.centralRegionOverlap * 0.35f) +
            if (spatial.direction == HorizontalPosition.CENTER) 0.10f else 0.04f
        val confComponent = (confidence.coerceIn(0f, 1f) * 0.10f)
        val relevanceScore = (proxComponent + spatialComponent + confComponent).coerceIn(0f, 1f)

        return ObstacleRelevance(
            isRelevant = true,
            relevanceScore = relevanceScore
        )
    }

    fun assessHazard(
        className: String,
        confidence: Float,
        spatial: SpatialAssessment,
        proximity: ProximityLevel,
        reliability: ProximityReliability,
        observationCount: Int,
        scaleTrend: ApparentScaleTrend,
        config: DecisionConfig,
        perceptionContext: PerceptionContext = PerceptionContext()
    ): HazardAssessment {
        // 1. Proximity (0..40)
        val proxScore = when (proximity) {
            ProximityLevel.NEAR -> 40f
            ProximityLevel.MEDIUM -> 24f
            ProximityLevel.FAR -> 8f
            ProximityLevel.UNKNOWN -> if (spatial.centralRegionOverlap >= 0.45f) 14f else 6f
        }

        // 2. Central ROI occupancy & direction (0..30)
        val directionBonus = when {
            spatial.direction == HorizontalPosition.CENTER -> 6f
            !spatial.isPeripheralEdge -> 3f
            else -> 0f
        }
        val spatialScore = (spatial.centralRegionOverlap * 24f) + directionBonus

        // 3. Object-specific severity (bounded 2..12 so proximity + path occupancy lead)
        val classSeverityScore = config.getObjectSeverityWeight(className)

        // 4. Reliability & persistence (+0..12 or -10 penalty when low reliability)
        val persistenceBonus = min(observationCount, 5) * 1.2f
        val confBonus = confidence.coerceIn(0f, 1f) * 6f
        val reliabilityAdjustment = if (reliability == ProximityReliability.LOW) -10f else 0f
        val reliabilityScore = confBonus + persistenceBonus + reliabilityAdjustment

        // 5. Cautious scale trend contribution (-3..+6)
        val trendScore = when {
            scaleTrend == ApparentScaleTrend.INCREASING &&
                spatial.centralRegionOverlap >= 0.25f &&
                proximity != ProximityLevel.FAR -> 6f
            scaleTrend == ApparentScaleTrend.DECREASING -> -3f
            else -> 0f
        }

        // Future optional hooks (unused when null)
        val depthAdj = perceptionContext.externalDepthScore?.let { (it.coerceIn(0f, 1f) - 0.5f) * 10f } ?: 0f
        val walkableAdj = perceptionContext.walkableRegionConfidence?.let { (it.coerceIn(0f, 1f)) * 4f } ?: 0f

        val totalScore = (proxScore + spatialScore + classSeverityScore + reliabilityScore + trendScore + depthAdj + walkableAdj)
            .coerceIn(0f, 100f)

        val isReliableForUrgent = confidence >= 0.55f &&
            reliability != ProximityReliability.LOW &&
            proximity != ProximityLevel.UNKNOWN

        val hazardLevel = when {
            isReliableForUrgent &&
                ((proximity == ProximityLevel.NEAR &&
                    (spatial.direction == HorizontalPosition.CENTER || spatial.centralRegionOverlap >= 0.25f)) ||
                    totalScore >= 78f) -> HazardLevel.URGENT
            reliability != ProximityReliability.LOW && totalScore >= 50f -> HazardLevel.HIGH
            totalScore >= 28f -> HazardLevel.MODERATE
            else -> HazardLevel.LOW
        }

        val breakdown = "prox=${proxScore.toInt()},roi=${spatialScore.toInt()},cls=${classSeverityScore.toInt()}," +
            "rel=${reliabilityScore.toInt()},trend=${trendScore.toInt()} => ${totalScore.toInt()} (${hazardLevel.name})"

        return HazardAssessment(
            hazardLevel = hazardLevel,
            hazardScore = totalScore,
            breakdown = breakdown
        )
    }
}
