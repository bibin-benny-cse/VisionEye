package com.bibin.visioneye.fusion.decision

/**
 * Centralized configuration for the rule-based [DecisionEngine] and M1.2A hazard pipeline.
 *
 * All thresholds are heuristic image-space settings (normalized `[0, 1]` coordinates and
 * monotonic millisecond intervals) tuned conservatively for indoor/outdoor assistive prototyping.
 */
data class DecisionConfig(
    val alertConfidenceThreshold: Float = 0.40f,
    val cooldownPeriodMs: Long = 2500L,
    val minimumStableObservations: Int = 2,
    val maxSelectedAlerts: Int = 2,
    val leftZoneBoundary: Float = 0.33f,
    val rightZoneBoundary: Float = 0.67f,
    val trackingMaxDisplacement: Float = 0.25f,
    val objectDisappearanceTimeoutMs: Long = 1000L,
    val priorityOrder: List<String> = DEFAULT_PRIORITY_ORDER,
    val defaultPriority: AlertPriority = AlertPriority.LOW,
    val classProximityThresholds: Map<String, ProximityThresholds> = DEFAULT_CLASS_PROXIMITY_THRESHOLDS,
    val defaultProximityThresholds: ProximityThresholds = DEFAULT_FALLBACK_THRESHOLDS,
    val proximitySmoothingAlpha: Float = 0.35f,
    val proximityHysteresisMargin: Float = 0.04f,
    val proximityPersistenceObservations: Int = 2,
    // --- M1.2A Spatial ROI, Tracking, Trend & Escalation Parameters ---
    val spatialRoiConfig: SpatialRoiConfig = SpatialRoiConfig(
        leftBoundary = leftZoneBoundary,
        rightBoundary = rightZoneBoundary
    ),
    val trackingMinIoU: Float = 0.15f,
    val trackingMinScaleRatio: Float = 0.35f,
    val directionPersistenceObservations: Int = 2,
    val minTrendObservations: Int = 3,
    val minTrendDurationMs: Long = 400L,
    val trendRelativeChangeThreshold: Float = 0.18f,
    val urgentFastTrackConfidence: Float = 0.72f,
    val minEscalationIntervalMs: Long = 500L,
    val hazardEscalationHysteresisMargin: Float = 4.0f,
    val maxWarningRetries: Int = 2,
    val warningRetryBackoffMs: Long = 1200L
) {
    /**
     * Resolves canonical class-specific potential hazard severity in `[2f, 12f]`.
     * Bounded deliberately so proximity & central-region occupancy cannot be overwhelmed
     * by class name alone.
     */
    fun getObjectSeverityWeight(className: String): Float {
        return when (normalizeClassName(className)) {
            "car", "bus", "truck", "motorcycle", "bicycle" -> 12f
            "person", "door", "stairs" -> 9f
            "chair", "table", "couch", "bed", "bench", "refrigerator", "fire hydrant", "stop sign", "dog" -> 6f
            "bag", "suitcase" -> 4f
            else -> 2f
        }
    }

    /**
     * Small household objects eligible for peripheral-clutter filtering when far and outside
     * the forward movement ROI. Still promoted cleanly if nearby or obstructing the center.
     */
    fun isLowClutterClass(className: String): Boolean {
        return when (normalizeClassName(className)) {
            "cup", "book", "bottle", "bowl", "fork", "knife", "spoon",
            "cell phone", "remote", "mouse", "keyboard", "toothbrush", "clock" -> true
            else -> false
        }
    }
    /**
     * Computes a granular integer priority score for a class name based on [priorityOrder].
     * Higher score = higher precedence during alert selection.
     */
    fun getPriorityRank(className: String): Int {
        val canonical = normalizeClassName(className)
        val index = priorityOrder.indexOfFirst { it.equals(canonical, ignoreCase = true) }
        return if (index != -1) {
            // Highest priority class (index 0) gets highest numerical rank
            (priorityOrder.size - index) * 10
        } else {
            defaultPriority.rank
        }
    }

    /**
     * Resolves the [AlertPriority] tier for a class name.
     */
    fun getPriorityForClass(className: String): AlertPriority {
        val rank = getPriorityRank(className)
        return when {
            rank >= 100 -> AlertPriority.URGENT
            rank >= 60 -> AlertPriority.HIGH
            rank >= 30 -> AlertPriority.MEDIUM
            else -> defaultPriority
        }
    }

    /**
     * Resolves the [ProximityThresholds] for a given class name.
     */
    fun getProximityThresholds(className: String): ProximityThresholds {
        val canonical = normalizeClassName(className)
        return classProximityThresholds[canonical] ?: defaultProximityThresholds
    }

    companion object {
        /**
         * Initial engineering threshold tiers for coarse proximity estimation.
         * Note: These represent coarse relative visual angles, NOT exact metric distances.
         */
        val DEFAULT_TALL_THRESHOLDS = ProximityThresholds(nearHeight = 0.60f, mediumHeight = 0.30f)
        val DEFAULT_MEDIUM_THRESHOLDS = ProximityThresholds(nearHeight = 0.55f, mediumHeight = 0.25f)
        val DEFAULT_SMALL_THRESHOLDS = ProximityThresholds(nearHeight = 0.38f, mediumHeight = 0.15f)
        val DEFAULT_FALLBACK_THRESHOLDS = ProximityThresholds(nearHeight = 0.55f, mediumHeight = 0.25f)

        val DEFAULT_CLASS_PROXIMITY_THRESHOLDS: Map<String, ProximityThresholds> = mapOf(
            // Tall tier: person, door, refrigerator, stairs
            "person" to DEFAULT_TALL_THRESHOLDS,
            "door" to DEFAULT_TALL_THRESHOLDS,
            "refrigerator" to DEFAULT_TALL_THRESHOLDS,
            "stairs" to DEFAULT_TALL_THRESHOLDS,

            // Medium / Furniture / Vehicle tier
            "chair" to DEFAULT_MEDIUM_THRESHOLDS,
            "table" to DEFAULT_MEDIUM_THRESHOLDS,
            "bed" to DEFAULT_MEDIUM_THRESHOLDS,
            "car" to DEFAULT_MEDIUM_THRESHOLDS,
            "bus" to DEFAULT_MEDIUM_THRESHOLDS,
            "truck" to DEFAULT_MEDIUM_THRESHOLDS,
            "bicycle" to DEFAULT_MEDIUM_THRESHOLDS,
            "motorcycle" to DEFAULT_MEDIUM_THRESHOLDS,

            // Small / Low obstacle tier
            "bag" to DEFAULT_SMALL_THRESHOLDS,
            "book" to DEFAULT_SMALL_THRESHOLDS,
            "cup" to DEFAULT_SMALL_THRESHOLDS
        )

        /**
         * Canonical priority ordering for navigation assistance:
         * person -> door -> stairs -> vehicles -> bicycle -> motorcycle -> chair -> table -> bed -> refrigerator -> bag -> book -> cup -> others.
         */
        val DEFAULT_PRIORITY_ORDER: List<String> = listOf(
            "person",
            "door",
            "stairs",
            "car", "bus", "truck",
            "bicycle",
            "motorcycle",
            "table", "dining table",
            "chair",
            "bed",
            "refrigerator",
            "bag", "backpack", "handbag", "suitcase",
            "book",
            "cup"
        )

        fun normalizeClassName(name: String): String {
            val lower = name.trim().lowercase()
            return when (lower) {
                "dining table" -> "table"
                "backpack", "handbag", "suitcase" -> "bag"
                else -> lower
            }
        }
    }
}
