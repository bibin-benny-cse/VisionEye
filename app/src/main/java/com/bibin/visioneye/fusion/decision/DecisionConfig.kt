package com.bibin.visioneye.fusion.decision

import com.bibin.visioneye.ai.HorizontalPosition

/**
 * Centralized configuration for the rule-based [DecisionEngine].
 *
 * Provides a single source of truth for confidence filtering, temporal cooldown
 * suppression, observation persistence, maximum simultaneous alert capacity,
 * camera-relative spatial zone boundaries, and class priority ordering.
 *
 * @property alertConfidenceThreshold Minimum detection confidence for an alert candidate (default: 0.40f).
 * @property cooldownPeriodMs Milliseconds to suppress duplicate alerts for the same class & position (default: 2500ms).
 * @property minimumStableObservations Number of consecutive frames an object must persist before alerting (default: 2).
 * @property maxSelectedAlerts Maximum number of alert candidates selected per analysis cycle (default: 2).
 * @property leftZoneBoundary Upper normalized X threshold for the LEFT camera-relative sector (default: 0.33f).
 * @property rightZoneBoundary Lower normalized X threshold for the RIGHT camera-relative sector (default: 0.67f).
 * @property directionHysteresisMargin Horizontal hysteresis band around zone boundaries to resist jitter (default: 0.03f).
 * @property directionPersistenceObservations Consecutive observations required to confirm a direction zone switch (default: 2).
 * @property wideBoxAreaThreshold Minimum normalized box area before wide-object area weighting applies (default: 0.20f).
 * @property edgeTruncationMargin Normalized frame-border margin used to detect clipped/truncated boxes (default: 0.02f).
 * @property relevantCenterOverlapThreshold Minimum horizontal center-zone overlap fraction for off-center objects to gain central relevance (default: 0.15f).
 * @property minGeneralObjectConfidence Minimum confidence required for non-central general objects before alerting (default: 0.50f).
 * @property trackingMaxDisplacement Maximum normalized bounding-box center distance to associate consecutive detections (default: 0.25f).
 * @property trackingMinIoU Minimum Intersection-over-Union allowing association even when a large box shifts slightly beyond center threshold (default: 0.15f).
 * @property trackingMinScaleRatio Minimum smaller-to-larger bounding-box area ratio for same-track association (default: 0.25f).
 * @property maxActiveTracks Maximum number of concurrent active/missing tracks retained in memory (default: 32).
 * @property boxSmoothingAlpha EMA factor for bounding-box coordinate smoothing in (0, 1] (default: 0.45f).
 * @property confidenceSmoothingAlpha EMA factor for tracked confidence smoothing in (0, 1] (default: 0.40f).
 * @property objectDisappearanceTimeoutMs Inactivity duration in ms after which a tracked object is considered lost (default: 1000ms).
 * @property priorityOrder Ordered list of classes from highest to lowest presentation priority.
 * @property defaultPriority Priority tier assigned to common objects not explicitly prioritized.
 */
data class DecisionConfig(
    val alertConfidenceThreshold: Float = 0.40f,
    val cooldownPeriodMs: Long = 2500L,
    val minimumStableObservations: Int = 2,
    val maxSelectedAlerts: Int = 2,
    val leftZoneBoundary: Float = 0.33f,
    val rightZoneBoundary: Float = 0.67f,
    val trackingMaxDisplacement: Float = 0.25f,
    val trackingMinIoU: Float = 0.15f,
    val trackingMinScaleRatio: Float = 0.25f,
    val maxActiveTracks: Int = 32,
    val boxSmoothingAlpha: Float = 0.45f,
    val confidenceSmoothingAlpha: Float = 0.40f,
    val objectDisappearanceTimeoutMs: Long = 1000L,
    val priorityOrder: List<String> = DEFAULT_PRIORITY_ORDER,
    val defaultPriority: AlertPriority = AlertPriority.LOW,
    val classProximityThresholds: Map<String, ProximityThresholds> = DEFAULT_CLASS_PROXIMITY_THRESHOLDS,
    val defaultProximityThresholds: ProximityThresholds = DEFAULT_FALLBACK_THRESHOLDS,
    val proximitySmoothingAlpha: Float = 0.35f,
    val proximityHysteresisMargin: Float = 0.04f,
    val proximityPersistenceObservations: Int = 2,
    val directionHysteresisMargin: Float = 0.03f,
    val directionPersistenceObservations: Int = 2,
    val wideBoxAreaThreshold: Float = 0.20f,
    val edgeTruncationMargin: Float = 0.02f,
    val relevantCenterOverlapThreshold: Float = 0.15f,
    val minGeneralObjectConfidence: Float = 0.50f,
    val semanticCategories: Map<String, ObstacleSemanticCategory> = DEFAULT_SEMANTIC_CATEGORIES
) {
    init {
        require(leftZoneBoundary.isFinite() && rightZoneBoundary.isFinite()) {
            "Zone boundaries must be finite"
        }
        require(leftZoneBoundary > 0f && leftZoneBoundary < rightZoneBoundary && rightZoneBoundary < 1f) {
            "Zone boundaries must satisfy 0.0 < leftZoneBoundary ($leftZoneBoundary) < rightZoneBoundary ($rightZoneBoundary) < 1.0"
        }
        require(directionHysteresisMargin.isFinite() && directionHysteresisMargin >= 0f) {
            "directionHysteresisMargin must be non-negative"
        }
        require(directionPersistenceObservations >= 1) {
            "directionPersistenceObservations must be >= 1"
        }
        require(relevantCenterOverlapThreshold.isFinite() && relevantCenterOverlapThreshold in 0f..1f) {
            "relevantCenterOverlapThreshold must be in [0.0, 1.0]"
        }
        require(minGeneralObjectConfidence.isFinite() && minGeneralObjectConfidence in 0f..1f) {
            "minGeneralObjectConfidence must be in [0.0, 1.0]"
        }
    }

    /**
     * Normalizes class labels to canonical COCO identifiers while preserving display formatting separately.
     */
    fun canonicalClassName(className: String): String = normalizeClassName(className)

    /**
     * Returns whether [className] resolves to one of the 80 COCO classes supported by `yolov8n.tflite`.
     */
    fun isSupportedCocoClass(className: String): Boolean {
        return SUPPORTED_COCO_LABELS.contains(normalizeClassName(className))
    }

    /**
     * Resolves the contextual [ObstacleSemanticCategory] for [className].
     * Unmapped or unknown labels safely default to [ObstacleSemanticCategory.GENERAL_OBJECTS].
     */
    fun getSemanticCategory(className: String): ObstacleSemanticCategory {
        val canonical = normalizeClassName(className)
        return semanticCategories[canonical] ?: ObstacleSemanticCategory.GENERAL_OBJECTS
    }

    /**
     * Classifies a normalized horizontal coordinate [0.0, 1.0] into a camera-relative sector
     * using this configuration's [leftZoneBoundary] and [rightZoneBoundary].
     */
    fun classifyDirection(normalizedX: Float): HorizontalPosition {
        return HorizontalPosition.fromNormalizedX(
            normalizedX = normalizedX,
            leftBoundary = leftZoneBoundary,
            rightBoundary = rightZoneBoundary
        )
    }

    /**
     * Computes a granular integer priority score for a class name based on semantic relevance
     * and [priorityOrder]. Higher score = higher precedence during alert tie-breaking.
     */
    fun getPriorityRank(className: String): Int {
        val canonical = normalizeClassName(className)
        val index = priorityOrder.indexOfFirst { it.equals(canonical, ignoreCase = true) }
        val orderBonus = if (index != -1) {
            (priorityOrder.size - index)
        } else {
            0
        }
        val baseTierRank = getPriorityForClass(canonical).rank
        return (baseTierRank * 100) + orderBonus
    }

    /**
     * Resolves the baseline [AlertPriority] tier for a class name.
     * Custom [priorityOrder] lists retain list-position fallback compatibility.
     */
    fun getPriorityForClass(className: String): AlertPriority {
        val canonical = normalizeClassName(className)
        if (priorityOrder !== DEFAULT_PRIORITY_ORDER) {
            val customIndex = priorityOrder.indexOfFirst { it.equals(canonical, ignoreCase = true) }
            if (customIndex != -1) {
                val customRank = (priorityOrder.size - customIndex) * 10
                return when {
                    customRank >= 100 -> AlertPriority.URGENT
                    customRank >= 60 -> AlertPriority.HIGH
                    customRank >= 30 -> AlertPriority.MEDIUM
                    else -> defaultPriority
                }
            }
            return defaultPriority
        }

        val category = getSemanticCategory(canonical)
        return when (category) {
            ObstacleSemanticCategory.PEOPLE -> AlertPriority.URGENT
            ObstacleSemanticCategory.VEHICLES -> when (canonical) {
                "airplane", "boat" -> AlertPriority.MEDIUM
                else -> AlertPriority.HIGH
            }
            ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS -> AlertPriority.MEDIUM
            ObstacleSemanticCategory.ANIMALS -> when (canonical) {
                "bird" -> defaultPriority
                else -> AlertPriority.MEDIUM
            }
            ObstacleSemanticCategory.FURNITURE_AND_FIXTURES -> AlertPriority.MEDIUM
            ObstacleSemanticCategory.GENERAL_OBJECTS -> defaultPriority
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

        /**
         * Exact 80 COCO class names matching `app/src/main/assets/models/coco_labels.txt`.
         */
        val SUPPORTED_COCO_LABELS: Set<String> = setOf(
            "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
            "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat",
            "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack",
            "umbrella", "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball",
            "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket",
            "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
            "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake",
            "chair", "couch", "potted plant", "bed", "dining table", "toilet", "tv", "laptop",
            "mouse", "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink",
            "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush"
        )

        /**
         * Centralized contextual relevance categories across all 80 COCO labels.
         * Never injects unsupported hazard classes (door, stairs, pothole, drop-off).
         */
        val DEFAULT_SEMANTIC_CATEGORIES: Map<String, ObstacleSemanticCategory> = mapOf(
            // People
            "person" to ObstacleSemanticCategory.PEOPLE,

            // Vehicles
            "car" to ObstacleSemanticCategory.VEHICLES,
            "bus" to ObstacleSemanticCategory.VEHICLES,
            "truck" to ObstacleSemanticCategory.VEHICLES,
            "train" to ObstacleSemanticCategory.VEHICLES,
            "motorcycle" to ObstacleSemanticCategory.VEHICLES,
            "bicycle" to ObstacleSemanticCategory.VEHICLES,
            "boat" to ObstacleSemanticCategory.VEHICLES,
            "airplane" to ObstacleSemanticCategory.VEHICLES,

            // Animals
            "dog" to ObstacleSemanticCategory.ANIMALS,
            "cat" to ObstacleSemanticCategory.ANIMALS,
            "horse" to ObstacleSemanticCategory.ANIMALS,
            "sheep" to ObstacleSemanticCategory.ANIMALS,
            "cow" to ObstacleSemanticCategory.ANIMALS,
            "elephant" to ObstacleSemanticCategory.ANIMALS,
            "bear" to ObstacleSemanticCategory.ANIMALS,
            "zebra" to ObstacleSemanticCategory.ANIMALS,
            "giraffe" to ObstacleSemanticCategory.ANIMALS,
            "bird" to ObstacleSemanticCategory.ANIMALS,

            // Potential physical obstructions in walkways / ground level
            "bench" to ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS,
            "fire hydrant" to ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS,
            "stop sign" to ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS,
            "parking meter" to ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS,
            "potted plant" to ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS,
            "suitcase" to ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS,
            "backpack" to ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS,
            "handbag" to ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS,
            "umbrella" to ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS,
            "skis" to ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS,
            "snowboard" to ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS,
            "skateboard" to ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS,
            "surfboard" to ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS,

            // Furniture & large fixtures
            "dining table" to ObstacleSemanticCategory.FURNITURE_AND_FIXTURES,
            "chair" to ObstacleSemanticCategory.FURNITURE_AND_FIXTURES,
            "couch" to ObstacleSemanticCategory.FURNITURE_AND_FIXTURES,
            "bed" to ObstacleSemanticCategory.FURNITURE_AND_FIXTURES,
            "refrigerator" to ObstacleSemanticCategory.FURNITURE_AND_FIXTURES,
            "toilet" to ObstacleSemanticCategory.FURNITURE_AND_FIXTURES,
            "sink" to ObstacleSemanticCategory.FURNITURE_AND_FIXTURES,
            "oven" to ObstacleSemanticCategory.FURNITURE_AND_FIXTURES,
            "microwave" to ObstacleSemanticCategory.FURNITURE_AND_FIXTURES,
            "tv" to ObstacleSemanticCategory.FURNITURE_AND_FIXTURES,

            // General / small / overhead objects (complete explicit COCO coverage)
            "traffic light" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "tie" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "frisbee" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "sports ball" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "kite" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "baseball bat" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "baseball glove" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "tennis racket" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "bottle" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "wine glass" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "cup" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "fork" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "knife" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "spoon" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "bowl" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "banana" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "apple" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "sandwich" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "orange" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "broccoli" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "carrot" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "hot dog" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "pizza" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "donut" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "cake" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "laptop" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "mouse" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "remote" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "keyboard" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "cell phone" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "toaster" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "book" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "clock" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "vase" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "scissors" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "teddy bear" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "hair drier" to ObstacleSemanticCategory.GENERAL_OBJECTS,
            "toothbrush" to ObstacleSemanticCategory.GENERAL_OBJECTS
        )

        val DEFAULT_CLASS_PROXIMITY_THRESHOLDS: Map<String, ProximityThresholds> = mapOf(
            // Tall tier (people, upright signs/appliances, tall animals)
            "person" to DEFAULT_TALL_THRESHOLDS,
            "refrigerator" to DEFAULT_TALL_THRESHOLDS,
            "stop sign" to DEFAULT_TALL_THRESHOLDS,
            "parking meter" to DEFAULT_TALL_THRESHOLDS,
            "horse" to DEFAULT_TALL_THRESHOLDS,
            "giraffe" to DEFAULT_TALL_THRESHOLDS,
            "elephant" to DEFAULT_TALL_THRESHOLDS,

            // Medium / Furniture / Vehicle / Ground obstruction tier
            "car" to DEFAULT_MEDIUM_THRESHOLDS,
            "bus" to DEFAULT_MEDIUM_THRESHOLDS,
            "truck" to DEFAULT_MEDIUM_THRESHOLDS,
            "train" to DEFAULT_MEDIUM_THRESHOLDS,
            "bicycle" to DEFAULT_MEDIUM_THRESHOLDS,
            "motorcycle" to DEFAULT_MEDIUM_THRESHOLDS,
            "bench" to DEFAULT_MEDIUM_THRESHOLDS,
            "fire hydrant" to DEFAULT_MEDIUM_THRESHOLDS,
            "potted plant" to DEFAULT_MEDIUM_THRESHOLDS,
            "chair" to DEFAULT_MEDIUM_THRESHOLDS,
            "couch" to DEFAULT_MEDIUM_THRESHOLDS,
            "dining table" to DEFAULT_MEDIUM_THRESHOLDS,
            "bed" to DEFAULT_MEDIUM_THRESHOLDS,
            "toilet" to DEFAULT_MEDIUM_THRESHOLDS,
            "sink" to DEFAULT_MEDIUM_THRESHOLDS,
            "oven" to DEFAULT_MEDIUM_THRESHOLDS,
            "tv" to DEFAULT_MEDIUM_THRESHOLDS,
            "cow" to DEFAULT_MEDIUM_THRESHOLDS,
            "bear" to DEFAULT_MEDIUM_THRESHOLDS,
            "sheep" to DEFAULT_MEDIUM_THRESHOLDS,
            "zebra" to DEFAULT_MEDIUM_THRESHOLDS,

            // Small / Portable obstacle tier
            "dog" to DEFAULT_SMALL_THRESHOLDS,
            "cat" to DEFAULT_SMALL_THRESHOLDS,
            "suitcase" to DEFAULT_SMALL_THRESHOLDS,
            "backpack" to DEFAULT_SMALL_THRESHOLDS,
            "handbag" to DEFAULT_SMALL_THRESHOLDS,
            "umbrella" to DEFAULT_SMALL_THRESHOLDS,
            "skateboard" to DEFAULT_SMALL_THRESHOLDS,
            "bottle" to DEFAULT_SMALL_THRESHOLDS,
            "book" to DEFAULT_SMALL_THRESHOLDS,
            "cup" to DEFAULT_SMALL_THRESHOLDS
        )

        /**
         * Deduplicated canonical COCO priority order without unsupported non-model hazards
         * (e.g. door/stairs) or duplicate alias entries.
         */
        val DEFAULT_PRIORITY_ORDER: List<String> = listOf(
            "person",
            "car", "bus", "truck", "train",
            "motorcycle", "bicycle",
            "bench", "fire hydrant", "stop sign", "parking meter",
            "dog",
            "potted plant", "suitcase", "backpack", "handbag",
            "dining table", "chair", "couch", "bed", "refrigerator",
            "toilet", "sink", "oven",
            "cat", "horse", "cow", "sheep",
            "umbrella", "skateboard",
            "book", "bottle", "cup"
        )

        private fun normalizeClassName(name: String): String {
            val lower = name.trim().lowercase()
            return when (lower) {
                "table" -> "dining table"
                "bag" -> "backpack"
                else -> lower
            }
        }
    }
}
