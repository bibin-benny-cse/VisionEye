package com.bibin.visioneye.fusion.decision

import com.bibin.visioneye.ai.HorizontalPosition

/**
 * Cautious internal observation of an object's smoothed bounding-box scale trend
 * over monotonic elapsed time. Never asserted to the user as verified physical velocity.
 */
enum class ApparentScaleTrend {
    INSUFFICIENT_EVIDENCE,
    INCREASING,
    STABLE,
    DECREASING
}

/**
 * Structured navigational alert types categorized by horizontal spatial orientation.
 */
enum class NavigationAlertType {
    OBJECT_LEFT,
    OBJECT_CENTER,
    OBJECT_RIGHT;

    companion object {
        fun fromPosition(position: HorizontalPosition): NavigationAlertType = when (position) {
            HorizontalPosition.LEFT -> OBJECT_LEFT
            HorizontalPosition.CENTER -> OBJECT_CENTER
            HorizontalPosition.RIGHT -> OBJECT_RIGHT
        }
    }
}

/**
 * Immutable contextual alert candidate produced by the [DecisionEngine].
 */
data class AlertCandidate(
    val className: String,
    val confidence: Float,
    val position: HorizontalPosition,
    val priority: AlertPriority,
    val priorityRank: Int = priority.rank,
    val message: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val alertType: NavigationAlertType = NavigationAlertType.fromPosition(position),
    val reason: String = "Stable detection in ${position.name} sector",
    val observationCount: Int = 1,
    val trackId: Int? = null,
    val proximity: ProximityLevel = ProximityLevel.MEDIUM,
    val hazardLevel: HazardLevel = HazardLevel.fromAlertPriority(priority),
    val hazardScore: Float = 0f,
    val centralRegionOverlap: Float = 0f,
    val proximityReliability: ProximityReliability = ProximityReliability.MEDIUM,
    val scaleTrend: ApparentScaleTrend = ApparentScaleTrend.INSUFFICIENT_EVIDENCE,
    val isEscalation: Boolean = false
) {
    /**
     * Semantic deduplication key used by speech arbitration & cooldown suppression.
     * Scopes to trackId when available so same-class objects or re-appeared objects remain distinct.
     */
    val deduplicationKey: String
        get() = "${trackId ?: className}_${className.lowercase()}_${position.name}_${proximity.name}_${hazardLevel.name}"

    val objectName: String
        get() = className
}

/**
 * Dedicated utility for generating concise, contextual obstacle warnings.
 *
 * Safety Boundary:
 * Produces short descriptive alerts grounded in available visual evidence and strictly
 * avoids unsupported claims ("path clear", "safe", calibrated metric distances, or "collision"/"stop").
 */
object AlertMessageFormatter {

    /**
     * Formats a natural contextual alert utterance:
     * - URGENT & CENTER: `"Caution, <object> ahead."`
     * - NEAR (any sector): `"<Object> nearby <direction>."`
     * - MEDIUM / FAR / UNKNOWN: `"<Object> <direction>."`
     */
    fun format(
        className: String,
        position: HorizontalPosition,
        proximity: ProximityLevel = ProximityLevel.MEDIUM,
        hazardLevel: HazardLevel = HazardLevel.MODERATE
    ): String {
        val raw = className.trim().ifEmpty { "object" }
        val capitalized = raw.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        val lower = raw.lowercase()
        val direction = when (position) {
            HorizontalPosition.LEFT -> "on your left"
            HorizontalPosition.CENTER -> "ahead"
            HorizontalPosition.RIGHT -> "on your right"
        }

        return when {
            hazardLevel == HazardLevel.URGENT && position == HorizontalPosition.CENTER ->
                "Caution, $lower ahead."
            proximity == ProximityLevel.NEAR ->
                "$capitalized nearby $direction."
            else ->
                "$capitalized $direction."
        }
    }

    /**
     * Formats an alert utterance with capitalized first character for display banners.
     */
    fun formatCapitalized(
        className: String,
        position: HorizontalPosition,
        proximity: ProximityLevel = ProximityLevel.MEDIUM,
        hazardLevel: HazardLevel = HazardLevel.MODERATE
    ): String = format(className, position, proximity, hazardLevel)
        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
}
