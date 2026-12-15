package com.bibin.visioneye.fusion.decision

import com.bibin.visioneye.ai.HorizontalPosition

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
 * Semantic obstacle classification derived from COCO classes actually supported by `yolov8n.tflite`.
 *
 * Provides contextual evidence alongside spatial assessment—never a standalone collision verdict.
 */
enum class ObstacleSemanticCategory(val tierRank: Int, val displayName: String) {
    PEOPLE(5, "People"),
    VEHICLES(4, "Vehicles"),
    PHYSICAL_OBSTRUCTIONS(3, "Physical obstructions"),
    ANIMALS(3, "Animals"),
    FURNITURE_AND_FIXTURES(2, "Furniture & fixtures"),
    GENERAL_OBJECTS(1, "General objects")
}

/**
 * Lifecycle & selection state of a tracked obstacle candidate during a single decision cycle.
 */
enum class CandidateRelevanceState {
    /** Relevant candidate selected for presentation/speech eligibility checks. */
    ELIGIBLE,
    /** Relevant obstacle retained visually on HUD while speech is suppressed by cooldown or unchanged state. */
    SUPPRESSED_COOLDOWN,
    /** Relevant obstacle ranked below [DecisionConfig.maxSelectedAlerts]. */
    SUPPRESSED_CAPACITY,
    /** Small/general object filtered out due to low spatial/contextual obstacle relevance. */
    SUPPRESSED_IRRELEVANT,
    /** Track still awaiting [DecisionConfig.minimumStableObservations] confirmation. */
    SUPPRESSED_TRANSIENT,
    /** Temporarily missing or expired track; never eligible for alerts. */
    SUPPRESSED_STALE
}

/**
 * Immutable contextual alert candidate produced by the [DecisionEngine].
 *
 * Represents an object detection that has been prioritized and formatted
 * for user presentation.
 *
 * @property className Human-readable class or object name (e.g. "chair", "dining table", "person").
 * @property confidence Detection confidence score [0.0, 1.0].
 * @property position Spatial horizontal direction ([HorizontalPosition.LEFT], [CENTER], [RIGHT]).
 * @property priority Relative presentation priority tier.
 * @property priorityRank Granular numerical priority score used for deterministic arbitration.
 * @property message Concise descriptive message (e.g. "chair on your right", "person ahead").
 * @property timestampMs Epoch timestamp when the alert candidate was evaluated.
 * @property alertType Structured alert categorization ([NavigationAlertType.OBJECT_LEFT], etc.).
 * @property reason Human-readable explanation of why this alert was generated.
 * @property observationCount Number of consecutive frames this object was stably observed.
 * @property canonicalClassName Canonical COCO label resolved by [DecisionConfig].
 * @property semanticCategory Contextual obstacle category for semantic relevance arbitration.
 * @property relevanceState Candidate eligibility or suppression disposition in this cycle.
 * @property rankingPosition 1-based rank among ranked relevant obstacles (0 if unranked).
 * @property selectionReason Short explanation of selection or suppression outcome.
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
    val spatialAssessment: SpatialAssessment? = null,
    val canonicalClassName: String = className.trim().lowercase(),
    val semanticCategory: ObstacleSemanticCategory = ObstacleSemanticCategory.GENERAL_OBJECTS,
    val relevanceState: CandidateRelevanceState = CandidateRelevanceState.ELIGIBLE,
    val rankingPosition: Int = 0,
    val selectionReason: String = reason,
    val spokenMessage: String = message,
    val groupedTrackIds: List<Int> = trackId?.let { listOf(it) } ?: emptyList(),
    val escalationReason: String? = null
) {
    /**
     * Unique semantic key used for cooldown duplicate suppression.
     * Combines object class name, horizontal position, and proximity level (e.g. "chair_LEFT_NEAR").
     */
    val deduplicationKey: String
        get() = "${className}_${position.name}_${proximity.name}"

    /**
     * Human-readable alias for [className] representing the detected object.
     */
    val objectName: String
        get() = className

    val centerOverlapFraction: Float
        get() = spatialAssessment?.centerOverlapFraction ?: 0f

    val apparentArea: Float
        get() = spatialAssessment?.apparentArea ?: 0f

    val bottomEdge: Float
        get() = spatialAssessment?.bottomEdge ?: 0f

    val uncertainty: SpatialUncertainty
        get() = spatialAssessment?.uncertainty ?: SpatialUncertainty.LOW
}

/**
 * Dedicated utility for generating concise, position-aware contextual alert messages.
 *
 * Position & Proximity Mapping:
 * - NEAR:   "<object> close ahead", "<object> close on your left", "<object> close on your right"
 * - MEDIUM: "<object> ahead", "<object> on your left", "<object> on your right"
 * - FAR:    "<object> ahead", "<object> on your left", "<object> on your right"
 *
 * Safety Boundary:
 * This generator produces purely descriptive spatial announcements and strictly
 * avoids collision words ("danger", "collision", "stop") and exact metric distance assumptions.
 */
object AlertMessageFormatter {

    /**
     * Formats an alert utterance for an object at a given [position] and coarse [proximity].
     *
     * Exact patterns:
     * - NEAR:   "<object>, close, ahead" / "<object>, close, on your left" / "<object>, close, on your right"
     * - MEDIUM: "<object>, medium, ahead" / "<object>, medium, on your left" / "<object>, medium, on your right"
     * - FAR:    "<object>, far, ahead" / "<object>, far, on your left" / "<object>, far, on your right"
     */
    fun format(
        className: String,
        position: HorizontalPosition,
        proximity: ProximityLevel = ProximityLevel.MEDIUM
    ): String {
        val label = className.trim()
        val proximityWord = proximity.spokenText
        val positionWord = when (position) {
            HorizontalPosition.LEFT -> "on your left"
            HorizontalPosition.CENTER -> "ahead"
            HorizontalPosition.RIGHT -> "on your right"
        }
        return "$label, $proximityWord, $positionWord"
    }

    /**
     * Formats an alert string, omitting proximity wording when spatial uncertainty is high.
     */
    fun formatWithUncertainty(
        className: String,
        position: HorizontalPosition,
        proximity: ProximityLevel = ProximityLevel.MEDIUM,
        uncertainty: SpatialUncertainty = SpatialUncertainty.LOW
    ): String {
        if (uncertainty == SpatialUncertainty.HIGH) {
            val label = className.trim()
            val positionWord = when (position) {
                HorizontalPosition.LEFT -> "on your left"
                HorizontalPosition.CENTER -> "ahead"
                HorizontalPosition.RIGHT -> "on your right"
            }
            return "$label, $positionWord"
        }
        return format(className, position, proximity)
    }

    /**
     * Formats an alert utterance with capitalized first character for display banners.
     */
    fun formatCapitalized(
        className: String,
        position: HorizontalPosition,
        proximity: ProximityLevel = ProximityLevel.MEDIUM
    ): String {
        val base = format(className, position, proximity)
        return base.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    }

    /**
     * Formats a concise, natural deterministic speech phrase for TTS playback
     * using camera-relative directions ("ahead", "on the left", "on the right").
     * Avoids metric distance, percentages, and unsupported safety/collision assertions.
     */
    fun formatSpoken(
        className: String,
        position: HorizontalPosition,
        proximity: ProximityLevel = ProximityLevel.MEDIUM,
        uncertainty: SpatialUncertainty = SpatialUncertainty.LOW
    ): String {
        val cleanLabel = className.trim().lowercase()
        val directionPhrase = spokenDirectionPhrase(position)

        if (cleanLabel.isEmpty()) {
            return if (uncertainty != SpatialUncertainty.HIGH && proximity == ProximityLevel.NEAR) {
                "Obstacle close $directionPhrase."
            } else {
                "Obstacle $directionPhrase."
            }
        }

        val sentence = when {
            uncertainty == SpatialUncertainty.HIGH ->
                "${capitalizeFirst(cleanLabel)} $directionPhrase"
            proximity == ProximityLevel.NEAR ->
                "${capitalizeFirst(cleanLabel)} close $directionPhrase"
            proximity == ProximityLevel.MEDIUM ->
                "${capitalizeFirst(cleanLabel)} $directionPhrase"
            else ->
                "${capitalizeFirst(cleanLabel)} far $directionPhrase"
        }
        return "$sentence."
    }

    /**
     * Formats a concise grouped speech phrase for multiple confirmed distinct tracks
     * sharing the same class, direction, and proximity (e.g., "Two people ahead.").
     */
    fun formatGroupedSameClass(
        className: String,
        count: Int,
        position: HorizontalPosition,
        proximity: ProximityLevel = ProximityLevel.MEDIUM,
        uncertainty: SpatialUncertainty = SpatialUncertainty.LOW
    ): String {
        if (count <= 1) {
            return formatSpoken(className, position, proximity, uncertainty)
        }
        val cleanLabel = className.trim().lowercase().ifEmpty { "obstacle" }
        val plural = pluralizeLabel(cleanLabel)
        val countWord = when (count) {
            2 -> "two"
            3 -> "three"
            else -> count.toString()
        }
        val directionPhrase = spokenDirectionPhrase(position)
        val core = when {
            uncertainty == SpatialUncertainty.HIGH ->
                "${capitalizeFirst(countWord)} $plural $directionPhrase"
            proximity == ProximityLevel.NEAR ->
                "${capitalizeFirst(countWord)} $plural close $directionPhrase"
            proximity == ProximityLevel.MEDIUM ->
                "${capitalizeFirst(countWord)} $plural $directionPhrase"
            else ->
                "${capitalizeFirst(countWord)} $plural far $directionPhrase"
        }
        return "$core."
    }

    /**
     * Combines up to 2 concise obstacle clauses into one short spoken sentence pair
     * (e.g., "Person ahead. Chair on the left.").
     */
    fun formatMultiClause(clauses: List<String>): String {
        return clauses
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(2)
            .map { clause -> if (clause.endsWith(".")) clause else "$clause." }
            .joinToString(" ")
    }

    fun pluralizeLabel(label: String): String {
        val clean = label.trim().lowercase()
        return when (clean) {
            "person" -> "people"
            "bus" -> "buses"
            "bench" -> "benches"
            "couch" -> "couches"
            "toothbrush" -> "toothbrushes"
            "mouse" -> "mice"
            "knife" -> "knives"
            "sandwich" -> "sandwiches"
            "sheep", "skis", "scissors" -> clean
            else -> if (clean.endsWith("s")) "${clean}es" else "${clean}s"
        }
    }

    private fun spokenDirectionPhrase(position: HorizontalPosition): String = when (position) {
        HorizontalPosition.LEFT -> "on the left"
        HorizontalPosition.CENTER -> "ahead"
        HorizontalPosition.RIGHT -> "on the right"
    }

    private fun capitalizeFirst(text: String): String =
        text.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
}
